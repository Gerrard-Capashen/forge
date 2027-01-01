package forge.mtga.peer;

import com.google.gson.JsonObject;
import forge.mtga.draft.TableLink;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/** Rendezvous and two TLS byte streams per remote player. Forge and the lobby own admission and game state. */
final class CommanderRelay implements AutoCloseable {
    static final String EVENT = "PrivateCommanderRelay";
    static final String VERSION = "commander-relay-1";
    static final int LOBBY = 1;
    static final int GAME = 2;
    private static final int OPEN = 80, DATA = 81, CLOSE = 82;
    private static final int CHUNK = 16 * 1024;
    private static final int HEADER = 9;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String HOST_LABEL = "commander-host";
    private static final Duration ROOM_LIMIT = Duration.ofHours(3);
    private static final InetAddress LOCAL = new InetSocketAddress("127.0.0.1", 0).getAddress();

    record Invite(String code, String build, String direct) {
        String encode() { return "fc1." + code + "." + build + "." + direct; }

        static Invite parse(String text, String fingerprint) {
            if (!text.startsWith("fc1.")) {
                if (text.matches("fc[0-9]+\\..*")) throw new IllegalArgumentException("The Internet invitation uses a different ForgeCommander protocol version.");
                throw new IllegalArgumentException("Paste the complete Internet Commander invitation.");
            }
            String[] fields = text.split("\\.", -1);
            if (fields.length != 4 || !fields[1].matches("(?:[2-4]-)?[A-Za-z0-9_-]{22}") || !fields[2].matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid Internet Commander invitation.");
            if (!fields[2].equals(build(fingerprint))) throw new IllegalArgumentException(
                    "The host and guest need the same Commander protocol build, Arena build and generated card database.");
            CommanderTransport.decodeInvitation(fields[3]);
            return new Invite(fields[1], fields[2], fields[3]);
        }

        private static String build(String fingerprint) {
            String build = System.getProperty("mtga.commanderBuild", "");
            return hash(build.isEmpty() ? fingerprint : fingerprint + ":" + build);
        }
    }

    static String coordinator() {
        String value = System.getProperty("mtga.commanderRelay", System.getenv("FORGE_COMMANDER_RELAY"));
        if (value == null || value.isBlank())
            throw new IllegalArgumentException("Internet Commander needs a configured authorized coordinator.");
        URI uri;
        try { uri = URI.create(value.strip()); }
        catch (IllegalArgumentException failure) { throw new IllegalArgumentException("Invalid Commander coordinator address."); }
        boolean local = "ws".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost());
        if ((!local && !"wss".equals(uri.getScheme())) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(uri.getPath().isEmpty() || "/".equals(uri.getPath())))
            throw new IllegalArgumentException("Use a WSS coordinator address, or a loopback WS address for local tests.");
        return uri.toString();
    }

    static String roomCode() {
        byte[] secret = new byte[16];
        RANDOM.nextBytes(secret);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    static String roomCode(int humans) {
        if (humans < 2 || humans > 4) throw new IllegalArgumentException("An Internet lobby needs two to four humans.");
        return humans + "-" + roomCode();
    }

    static Invite invitation(String code, String fingerprint, String direct) {
        return new Invite(code, Invite.build(fingerprint), direct);
    }

    static TableLink.Ticket queue(String endpoint, Invite invite, boolean host, IntConsumer waiting) {
        String label = host ? HOST_LABEL : label(invite.direct());
        return TableLink.queue(endpoint, EVENT, invite.build(), VERSION, UUID.randomUUID().toString(),
                label, invite.code(), waiting::accept);
    }

    private static String label(String invite) {
        return hash(CommanderTransport.decodeInvitation(invite).credential()).substring(0, 32);
    }

    private static String hash(String value) {
        return HexFormat.of().formatHex(CommanderTransport.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    static CommanderRelay host(TableLink.Seated ticket, Map<Integer, String> invited,
                               int lobby, IntSupplier game, Instant gatheringSince) throws IOException {
        if (!ticket.host() || !HOST_LABEL.equals(ticket.names().get(0)))
            throw new IOException("The host did not receive the first relay slot. Start a new gathering.");
        if (ticket.people() != invited.size() + 1 || ticket.names().size() != ticket.people())
            throw new IOException("An invited guest missed formation or an unexpected participant joined. Start a new gathering and distribute fresh invitations.");
        Map<String, Integer> byLabel = new HashMap<>();
        invited.forEach((slot, invite) -> byLabel.put(label(invite), slot));
        Map<Integer, Integer> seats = new HashMap<>();
        for (int i = 1; i < ticket.people(); i++) {
            Integer slot = byLabel.remove(ticket.names().get(i));
            if (slot == null) throw new IOException("A formed relay slot does not match an invitation. Start a new gathering.");
            seats.put(i, slot);
        }
        return new CommanderRelay(ticket, seats, lobby, game, gatheringSince);
    }

    static CommanderRelay guest(TableLink.Seated ticket, Invite invite, Instant gatheringSince) throws IOException {
        if (ticket.slot() < 1 || ticket.slot() > 3 || ticket.people() > 4 || ticket.names().size() != ticket.people()
                || ticket.slot() >= ticket.people() || !HOST_LABEL.equals(ticket.names().get(0))
                || !label(invite.direct()).equals(ticket.names().get(ticket.slot())))
            throw new IOException("You missed room formation or received an unexpected relay slot. Ask the host for a fresh invitation.");
        return new CommanderRelay(ticket, Map.of(), 0, () -> 0, gatheringSince);
    }

    private record Key(int slot, int channel) {}

    private final TableLink.Seated ticket;
    private final Map<Integer, Integer> relaySeats;
    private final int localLobby;
    private final IntSupplier localGame;
    private final Instant expiryEstimate;
    private final Map<Key, Stream> streams = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> routes = new ConcurrentHashMap<>();
    private final LongAdder sentBytes = new LongAdder();
    private ServerSocket lobbyProxy, gameProxy;
    private TableLink link;
    private RelayListener listener;
    private volatile boolean ended;
    private volatile String endedReason;

    private CommanderRelay(TableLink.Seated ticket, Map<Integer, Integer> seats,
                           int lobby, IntSupplier game, Instant gatheringSince) throws IOException {
        this.ticket = ticket;
        this.relaySeats = Map.copyOf(seats);
        this.localLobby = lobby;
        this.localGame = game;
        // The Worker starts its clock on first room attachment, which cannot precede the gathering.
        this.expiryEstimate = gatheringSince.plus(ROOM_LIMIT);
        try {
            if (!ticket.host()) {
                connect();
                lobbyProxy = CommanderTransport.localListener().bind(0);
                gameProxy = CommanderTransport.localListener().bind(0);
                listen(lobbyProxy, LOBBY);
                listen(gameProxy, GAME);
            }
        } catch (IOException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    int lobbyPort() { return lobbyProxy.getLocalPort(); }
    int gamePort() { return gameProxy.getLocalPort(); }
    boolean ended() { return ended; }
    String endedReason() { return endedReason; }
    Instant expiryEstimate() { return expiryEstimate; }
    long sentBytes() { return sentBytes.sum(); }
    void startHost() throws IOException { connect(); }

    boolean allows(Socket socket, int lobbySlot) {
        Integer mapped = routes.get(socket.getPort());
        return mapped == null ? lobbySlot == 1 : mapped == lobbySlot;
    }

    private final class RelayListener implements TableLink.ByteListener {
        TableLink opened;
        final java.util.concurrent.CompletableFuture<Void> hostReady = new java.util.concurrent.CompletableFuture<>();

        @Override public void frame(int type, int slot, byte[] body) {
            synchronized (CommanderRelay.this) {
                if (link != opened || ended) return;
                receive(type, slot, body);
            }
        }

        @Override public void control(JsonObject message) {
            synchronized (CommanderRelay.this) {
                if (link != opened || ended) return;
                String event = message.get("t").getAsString();
                if ("host".equals(event) && !ticket.host()) {
                    hostReady.complete(null);
                } else if ("out".equals(event) && ticket.host()) {
                    int slot = message.get("slot").getAsInt();
                    for (var entry : streams.values()) if (entry.key.slot() == slot) entry.stop(false);
                } else if ("left".equals(event)) {
                    end("The host left or the coordinator room expired.");
                }
            }
        }

        @Override public void closed() {
            synchronized (CommanderRelay.this) {
                if (link != opened || ended) return;
                hostReady.completeExceptionally(new IOException("The coordinator connection closed."));
                if (ticket.host()) end("The coordinator connection closed. The hosted room ended.");
                else {
                    link = null;
                    streams.values().forEach(stream -> stream.stop(false));
                }
            }
        }
    }

    private synchronized TableLink connect() throws IOException {
        if (ended) throw new IOException(endedReason);
        if (link != null && !link.isClosed()) return link;
        streams.values().forEach(stream -> stream.stop(false));
        streams.clear();
        var receiver = new RelayListener();
        try { receiver.opened = TableLink.openBytes(ticket, receiver); }
        catch (TableLink.RoomEnded failure) { end(failure.getMessage()); throw failure; }
        listener = receiver;
        link = receiver.opened;
        link.start();
        return link;
    }

    private void listen(ServerSocket listener, int channel) {
        PrivateMatchHost.daemon("commander-relay-proxy", () -> {
            while (!listener.isClosed()) {
                try {
                    Socket socket = listener.accept();
                    try { openGuest(socket, channel); }
                    catch (IOException failure) { closeSocket(socket); }
                } catch (IOException failure) {
                    break;
                }
            }
        });
    }

    private void openGuest(Socket socket, int channel) throws IOException {
        RelayListener current;
        synchronized (this) {
            connect();
            current = listener;
        }
        try {
            current.hostReady.get(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for the host.");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("The host is not ready. Check the private room status.");
        }
        var key = new Key(ticket.slot(), channel);
        var previous = streams.get(key);
        if (previous != null) {
            // A rejected TLS attachment or quick lobby re-entry can close its local socket
            // just before this one arrives. Wait outside the relay lock for CLOSE to be sent.
            try {
                previous.retired.get(1, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for the previous relay channel.");
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
                throw new IOException("Relay channel already attached");
            }
        }
        Stream stream;
        synchronized (this) {
            if (ended || link != current.opened || link.isClosed()) throw new IOException("The relay connection closed.");
            if (streams.containsKey(key)) throw new IOException("Relay channel already attached");
            stream = new Stream(key, RANDOM.nextLong(), socket, link);
            streams.put(key, stream);
        }
        try {
            stream.send(OPEN, new byte[0], 0);
            stream.start();
        } catch (IOException failure) {
            stream.stop(false);
            throw failure;
        }
    }

    private void receive(int type, int slot, byte[] body) {
        if (body.length < HEADER || body.length > HEADER + CHUNK) return;
        if (ticket.host() ? !relaySeats.containsKey(slot) : slot != ticket.slot()) return;
        var header = ByteBuffer.wrap(body);
        int channel = header.get() & 0xff;
        long nonce = header.getLong();
        if (channel != LOBBY && channel != GAME) return;
        var key = new Key(slot, channel);
        if (type == OPEN && ticket.host() && body.length == HEADER) {
            var old = streams.get(key);
            if (old != null) return;
            Socket local = new Socket();
            try {
                int port = channel == LOBBY ? localLobby : localGame.getAsInt();
                if (port == 0) throw new IOException("Hosted channel is unavailable");
                local.bind(new InetSocketAddress(LOCAL, 0));
                routes.put(local.getLocalPort(), relaySeats.get(slot));
                local.connect(new InetSocketAddress(LOCAL, port), 500);
                var stream = new Stream(key, nonce, local, link);
                streams.put(key, stream);
                stream.start();
            } catch (IOException failure) {
                routes.remove(local.getLocalPort());
                closeSocket(local);
            }
            return;
        }
        var stream = streams.get(key);
        if (stream == null || stream.nonce != nonce) return;
        if (type == DATA && body.length > HEADER) {
            if (!stream.incoming.offer(body)) stream.stop(true);
        } else if (type == CLOSE && body.length == HEADER) {
            // Release the channel now that the peer closed it. The old socket can drain its
            // final TLS records independently, even if an ordered OPEN follows this CLOSE.
            stream.retire();
            if (!stream.incoming.offer(body)) stream.stop(false);
        }
    }

    private final class Stream {
        private final Key key;
        private final long nonce;
        private final Socket socket;
        private final TableLink connection;
        private final AtomicBoolean stopped = new AtomicBoolean();
        private final CompletableFuture<Void> retired = new CompletableFuture<>();
        private final ArrayBlockingQueue<byte[]> incoming = new ArrayBlockingQueue<>(32);
        Stream(Key key, long nonce, Socket socket, TableLink connection) {
            this.key = key;
            this.nonce = nonce;
            this.socket = socket;
            this.connection = connection;
        }

        void start() {
            PrivateMatchHost.daemon("commander-relay-out", () -> {
                try {
                    var input = socket.getInputStream();
                    byte[] buffer = new byte[CHUNK];
                    for (int size; (size = input.read(buffer)) != -1;) send(DATA, buffer, size);
                } catch (IOException ignored) {
                    // The stream's local connection closed or the relay dropped.
                } finally {
                    stop(true);
                }
            });
            PrivateMatchHost.daemon("commander-relay-in", () -> {
                try {
                    var output = socket.getOutputStream();
                    while (!stopped.get()) {
                        byte[] bytes = incoming.take();
                        if (bytes.length == HEADER) break;
                        output.write(bytes, HEADER, bytes.length - HEADER);
                    }
                } catch (IOException | InterruptedException ignored) {
                    // Closing is scoped to one guest channel.
                } finally {
                    stop(false);
                }
            });
        }

        void send(int type, byte[] payload, int size) throws IOException {
            byte[] body = ByteBuffer.allocate(HEADER + size).put((byte) key.channel()).putLong(nonce)
                    .put(payload, 0, size).array();
            connection.sendBytes(type, ticket.host() ? key.slot() : 0, body);
            sentBytes.add(body.length + 2);
        }

        void stop(boolean notify) {
            if (!stopped.compareAndSet(false, true)) return;
            if (notify && !connection.isClosed()) {
                // Do not hold the WebSocket callback or the room lock while flushing a close.
                PrivateMatchHost.daemon("commander-relay-stream-close", () -> {
                    try { send(CLOSE, new byte[0], 0); } catch (IOException ignored) { }
                    finally { retire(); }
                });
            } else retire();
            if (ticket.host()) routes.remove(socket.getLocalPort());
            closeSocket(socket);
            incoming.clear();
            incoming.offer(new byte[HEADER]);
        }

        void retire() {
            streams.remove(key, this);
            retired.complete(null);
        }
    }

    private static void closeSocket(AutoCloseable socket) {
        if (socket != null) try { socket.close(); } catch (Exception ignored) { }
    }

    private synchronized void end(String reason) {
        if (ended) return;
        endedReason = reason;
        ended = true;
        closeSocket(lobbyProxy);
        closeSocket(gameProxy);
        streams.values().forEach(stream -> stream.stop(false));
        if (link != null) link.closeBytes();
    }

    @Override public void close() { end("The private Commander room was closed."); }
}
