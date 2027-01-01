package forge.mtga.peer;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.wizards.mtga.gre.ClientToGREMessage;
import com.wizards.mtga.gre.MatchServiceToClientMessage;
import forge.mtga.forge.ForgeMatch;
import forge.mtga.forge.HostedSeat;
import forge.mtga.net.MatchSession;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** An opt-in Commander peer session with a listener scoped to its room transport. */
public final class PrivateMatchHost implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(PrivateMatchHost.class.getName());
    static final int VERSION = 1;
    static final int HEARTBEAT = 10;
    static final int READ_TIMEOUT = 15_000;
    static final byte[] EMPTY = new byte[0];
    private final ForgeMatch match;
    private final String fingerprint;
    private final int hostSeat;
    private final java.util.function.BiPredicate<Socket, Integer> routeAllowed;
    private final Map<Integer, HostedSeat> seats = new HashMap<>();
    private final Map<Integer, String> invites = new HashMap<>();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "private-match-clock");
        thread.setDaemon(true);
        return thread;
    });
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Map<Socket, LinkSession> guests = new ConcurrentHashMap<>();
    private final ServerSocket server;
    private volatile boolean closed;

    public PrivateMatchHost(ForgeMatch match, String fingerprint, int port, int hostSeat, Duration grace) throws IOException {
        this(match, fingerprint, port, hostSeat, grace, CommanderTransport.localListener());
    }

    PrivateMatchHost(ForgeMatch match, String fingerprint, int port, int hostSeat, Duration grace,
                     CommanderTransport.Listener transport) throws IOException {
        this(match, fingerprint, port, hostSeat, grace, transport, (socket, seat) -> true);
    }

    PrivateMatchHost(ForgeMatch match, String fingerprint, int port, int hostSeat, Duration grace,
                     CommanderTransport.Listener transport,
                     java.util.function.BiPredicate<Socket, Integer> routeAllowed) throws IOException {
        if (grace.isNegative() || grace.isZero()) throw new IllegalArgumentException("Positive reconnect grace required");
        var roster = match.roster();
        if (hostSeat < 1 || hostSeat > roster.size() || !roster.get(hostSeat - 1).human())
            throw new IllegalArgumentException("Host must hold a human seat");
        this.match = match;
        this.fingerprint = fingerprint;
        this.hostSeat = hostSeat;
        this.routeAllowed = routeAllowed;
        timer.setRemoveOnCancelPolicy(true);
        var random = new SecureRandom();
        for (int seat = 1; seat <= roster.size(); seat++) {
            if (!roster.get(seat - 1).human()) continue;
            byte[] credential = new byte[32];
            random.nextBytes(credential);
            invites.put(seat, HexFormat.of().formatHex(credential));
            seats.put(seat, new HostedSeat(match.humanController(seat), timer, grace, System::nanoTime));
        }
        try {
            server = transport.bind(port);
        } catch (IOException | RuntimeException failure) {
            match.stopHostedGame();
            timer.shutdownNow();
            throw failure;
        }
        daemon("private-match-accept", this::accept);
    }

    public int port() { return server.getLocalPort(); }
    public boolean isClosed() { return closed; }
    public String invite(int seat) { return invites.get(seat); }

    private void accept() {
        while (!closed) {
            try {
                Socket socket = server.accept();
                synchronized (this) {
                    if (closed || sockets.size() >= 16) {
                        socket.close();
                        continue;
                    }
                    sockets.add(socket);
                }
                daemon("private-match-peer", () -> serve(socket));
            } catch (IOException e) {
                close();
            }
        }
    }

    private void serve(Socket socket) {
        int seat = 0;
        LinkSession connection = null;
        HostedSeat target = null;
        boolean attached = false;
        try (socket) {
            PeerLink link = new PeerLink(socket);
            link.setReadTimeout(READ_TIMEOUT);
            PeerLink.Frame first = link.read();
            if (first == null || first.type() != PeerLink.HELLO || first.body().length > 4096) return;
            JsonObject hello = JsonParser.parseString(first.text()).getAsJsonObject();
            seat = hello.get("seat").getAsInt();
            String credential = hello.get("invite").getAsString();
            String expected = invites.get(seat);
            if (expected == null || !routeAllowed.test(socket, seat) || credential.length() != expected.length()
                    || hello.get("v").getAsInt() != VERSION || !fingerprint.equals(hello.get("fp").getAsString())
                    || !MessageDigest.isEqual(credential.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
                LOG.log(System.Logger.Level.INFO, "Private admission denied");
                link.sendText(PeerLink.REJECT, "Private session admission rejected");
                return;
            }
            link.send(PeerLink.HELLO_OK, EMPTY);
            PeerLink.Frame connect = link.read();
            if (connect == null || connect.type() != PeerLink.CONNECT) return;
            connection = new LinkSession(link);
            target = seats.get(seat);
            attached = target.attach(connection, ClientToGREMessage.parseFrom(connect.body()));
            if (!attached) {
                LOG.log(System.Logger.Level.INFO, "Private seat attachment denied");
                return;
            }
            synchronized (this) {
                if (closed) return;
                if (seat != hostSeat) guests.put(socket, connection);
            }
            PeerLink.Frame frame;
            while ((frame = link.read()) != null) {
                if (frame.type() == PeerLink.MSG) target.receive(connection, ClientToGREMessage.parseFrom(frame.body()));
                else if (frame.type() == PeerLink.BYE) {
                    target.receive(connection, ClientToGREMessage.newBuilder()
                            .setType(com.wizards.mtga.gre.ClientMessageType.ClientMessageType_ConcedeReq).build());
                    return;
                } else if (frame.type() != HEARTBEAT) return;
            }
        } catch (IOException | RuntimeException failure) {
            if (attached && !closed) LOG.log(System.Logger.Level.INFO, "Private peer connection lost for seat {0}", seat);
        } finally {
            if (connection != null) connection.close();
            if (attached) {
                if (seat == hostSeat) close();
                else target.detach(connection);
            }
            sockets.remove(socket);
            guests.remove(socket);
        }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            try { server.close(); } catch (IOException ignored) { }
            for (Socket socket : sockets) {
                LinkSession guest = guests.get(socket);
                if (guest == null) {
                    try { socket.close(); } catch (IOException ignored) { }
                } else {
                    guest.endHostedSession();
                }
            }
        }
        match.stopHostedGame();
        timer.shutdownNow();
        LOG.log(System.Logger.Level.INFO, "Private session stopped");
    }

    static void daemon(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }

    /** Socket writes cannot stall the Forge game thread. A full queue drops the attachment. */
    private static final class LinkSession extends MatchSession {
        private final PeerLink link;
        private final ArrayBlockingQueue<byte[]> outgoing = new ArrayBlockingQueue<>(128);
        private static final byte[] HOST_ENDED = new byte[0];
        private volatile boolean ending;

        LinkSession(PeerLink link) {
            this.link = link;
            daemon("private-match-writer", this::write);
        }

        @Override public void send(MatchServiceToClientMessage.Builder message, int requestId) {
            message.setRequestId(requestId).setTimestamp(System.currentTimeMillis());
            if (!outgoing.offer(message.build().toByteArray())) close();
        }

        private void write() {
            try {
                while (true) {
                    byte[] body = outgoing.poll(5, TimeUnit.SECONDS);
                    if (body == EMPTY) return;
                    if (body == HOST_ENDED) {
                        link.send(PeerLink.BYE, EMPTY);
                        return;
                    }
                    if (body == null) link.send(HEARTBEAT, EMPTY);
                    else link.send(PeerLink.TO_GUEST, body);
                }
            } catch (IOException | InterruptedException ignored) {
            } finally {
                closeLink();
            }
        }

        void endHostedSession() {
            ending = true;
            if (!outgoing.offer(HOST_ENDED)) closeLink();
            else CompletableFuture.delayedExecutor(2, TimeUnit.SECONDS).execute(this::closeLink);
        }

        @Override public void close() {
            if (!ending) closeLink();
        }

        private void closeLink() {
            link.close();
            outgoing.clear();
            outgoing.offer(EMPTY);
        }
    }
}
