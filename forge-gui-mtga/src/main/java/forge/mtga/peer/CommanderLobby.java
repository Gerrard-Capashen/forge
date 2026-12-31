package forge.mtga.peer;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import forge.mtga.forge.CardDb;
import forge.mtga.forge.AiPacing;
import forge.mtga.forge.ForgeMatch;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Private pre-game room. Only the host can modify slots or freeze the roster. */
final class CommanderLobby implements AutoCloseable {
    static final int VERSION = 1;
    static final int COMMAND = 11;
    static final int STATUS = 12;
    static final int FRIEND_CHALLENGE = 13;
    static final int FRIEND_PROOF = 14;
    static final Gson JSON = new Gson();
    enum Kind { Human, AI, Empty }

    record Row(int slot, Kind kind, String name, boolean connected, String deck, boolean ready, String aiProfile) {}
    record PlayerInfo(String name, List<Integer> commanders, int logicalSeat, boolean ai, String avatar, String sleeve) {}

    record Cosmetics(String avatar, String sleeve) {
        static final Cosmetics DEFAULT = new Cosmetics("", "");
        Cosmetics {
            avatar = assetId(avatar);
            sleeve = assetId(sleeve);
        }
        static Cosmetics from(forge.mtga.profile.PublicProfile profile) {
            return new Cosmetics(profile.avatar(), profile.sleeve());
        }
        private static String assetId(String value) {
            return value != null && value.matches("[A-Za-z0-9_-]{1,128}") ? value : "";
        }
    }

    private static final List<String> BOT_NAMES = List.of("BotJohnson", "BotBoi", "Botzilla",
            "BotActually", "BotOfWar", "SirBotsALot", "ManaBot", "BotMcBotface", "BotWithNoPlan",
            "ProbablyABot", "BotlandLarry", "BotWithRocks", "BotOnTheStack", "BotOfParadise",
            "BotGo", "BotTopdeck", "BotThenPass", "BotFromExile", "BotOnCurve", "BotNeedsLands");
    record Launch(int seat, String invite, List<PlayerInfo> players) {}
    record View(List<Row> rows, String blocker, Launch launch, AiPacing aiPacing) {}

    private static final class Slot {
        Kind kind = Kind.Empty;
        String name = "";
        CommanderTransport.Invitation invite;
        Socket connection;
        CommanderDecks.Choice deck;
        boolean randomDeck;
        boolean ready;
        String aiProfile;
        CommanderFriendInvites.SeatBinding friend;
        boolean friendAdmitted;
        Cosmetics cosmetics = Cosmetics.DEFAULT;
    }

    private final Slot[] slots = {new Slot(), new Slot(), new Slot(), new Slot()};
    private final Set<Socket> connections = ConcurrentHashMap.newKeySet();
    private final ServerSocket listener;
    private final CommanderTransport.Listener transport;
    private final CommanderTransport.Endpoint endpoint;
    private final CardDb db;
    private final CommanderDecks decks;
    private final String fingerprint;
    private final int gamePort;
    private final Duration grace;
    private volatile PrivateMatchHost match;
    private volatile boolean closed;
    private volatile CommanderRelay relay;
    private List<ForgeMatch.Occupant> roster;
    private AiPacing aiPacing = AiPacing.Instant;
    private final List<String> aiProfiles;

    CommanderLobby(CardDb db, String fingerprint, String name, int lobbyPort, int gamePort, Duration grace)
            throws IOException {
        this(db, fingerprint, name, lobbyPort, gamePort, grace, CommanderTransport.localListener());
    }

    CommanderLobby(CardDb db, String fingerprint, String name, int lobbyPort, int gamePort, Duration grace,
                   CommanderTransport.Listener transport) throws IOException {
        this.db = db;
        this.decks = new CommanderDecks(db);
        this.fingerprint = fingerprint;
        this.gamePort = gamePort;
        this.grace = grace;
        var available = forge.ai.AiProfileUtil.getAvailableProfiles();
        aiProfiles = List.of("Default", "Cautious", "Reckless", "Hard", "Hardest").stream()
                .filter(available::contains).toList();
        slots[0].kind = Kind.Human;
        slots[0].name = CommanderDecks.label(name, "Host");
        this.transport = transport;
        endpoint = transport.endpoint();
        listener = transport.bind(lobbyPort);
        PrivateMatchHost.daemon("commander-lobby-listener", this::accept);
    }

    int port() { return listener.getLocalPort(); }
    CommanderTransport.Endpoint endpoint() { return endpoint; }
    int gamePort() { return match == null ? gamePort : match.port(); }
    boolean ended() { return match != null && match.isClosed(); }
    boolean frozen() { return match != null; }
    void relay(CommanderRelay relay) { this.relay = relay; }

    synchronized void configure(int index, Kind kind) {
        editing();
        if (index < 2 || index > slots.length) throw new IllegalArgumentException("The host slot is reserved");
        Slot slot = new Slot();
        slot.kind = kind;
        if (kind == Kind.AI) slot.name = "Forge AI " + index;
        if (kind == Kind.Human) slot.invite = transport.invitation(index);
        closeSocket(slots[index - 1].connection);
        slots[index - 1] = slot;
    }

    synchronized String invite(int index) {
        var invitation = slots[index - 1].invite;
        return invitation == null ? null : invitation.code();
    }

    synchronized String legacyInvite(int index) {
        var invitation = slots[index - 1].invite;
        return invitation == null ? null : invitation.legacyCode();
    }

    synchronized boolean friendBound(int index) {
        return index >= 2 && index <= slots.length && slots[index - 1].friend != null;
    }

    synchronized void bindFriend(int index, CommanderFriendInvites.SeatBinding binding) {
        editing();
        Slot slot = slots[index - 1];
        if (slot.kind != Kind.Human || slot.connection != null)
            throw new IllegalArgumentException("This human seat is no longer available.");
        slot.friend = binding;
    }

    synchronized void setDeck(int index, CommanderDecks.Choice deck) {
        setDeck(index, deck, null);
    }

    synchronized void setDeck(int index, CommanderDecks.Choice deck, Cosmetics cosmetics) {
        editing();
        if (index < 1 || index > slots.length) throw new IllegalArgumentException("Choose an occupied deck slot.");
        Slot slot = slots[index - 1];
        if (index != 1 && slot.kind != Kind.AI) throw new IllegalArgumentException("Select the host or an AI slot");
        slot.deck = decks.validate(deck);
        if (index == 1 && cosmetics != null) slot.cosmetics = cosmetics;
        slot.randomDeck = false;
    }

    synchronized void setHostCosmetics(Cosmetics cosmetics) {
        editing();
        slots[0].cosmetics = cosmetics;
    }

    synchronized void setRandomDeck(int index) {
        editing();
        if (index < 2 || index > slots.length || slots[index - 1].kind != Kind.AI)
            throw new IllegalArgumentException("Choose an AI slot for a random deck.");
        var slot = slots[index - 1];
        slot.randomDeck = true;
        slot.deck = null;
    }

    List<String> aiProfiles() { return aiProfiles; }

    synchronized void setAiProfile(int index, String profile) {
        editing();
        if (index < 2 || index > slots.length || slots[index - 1].kind != Kind.AI)
            throw new IllegalArgumentException("Choose an AI slot for AI behaviour.");
        if (!profile.isEmpty() && !aiProfiles.contains(profile))
            throw new IllegalArgumentException("Choose an installed AI profile.");
        slots[index - 1].aiProfile = profile.isEmpty() ? null : profile;
    }

    synchronized void start() throws IOException {
        editing();
        String blocker = blocker();
        if (blocker != null) throw new IllegalArgumentException(blocker);
        int randomSeats = 0;
        var fixedDecks = new ArrayList<CommanderDecks.Choice>();
        for (Slot slot : slots) {
            if (slot.randomDeck) randomSeats++;
            else if (slot.deck != null) fixedDecks.add(slot.deck);
        }
        var randomChoices = CommanderDecks.randomPresets(randomSeats == 0 ? List.of() : decks.presets(),
                fixedDecks, randomSeats, java.util.concurrent.ThreadLocalRandom.current()).iterator();
        var occupied = new ArrayList<ForgeMatch.Occupant>();
        var aiNames = new ArrayList<>(BOT_NAMES);
        for (Slot slot : slots) if (slot.kind == Kind.Human)
            aiNames.removeIf(name -> name.equalsIgnoreCase(slot.name));
        java.util.Collections.shuffle(aiNames, java.util.concurrent.ThreadLocalRandom.current());
        var nextName = aiNames.iterator();
        for (int i = 0; i < slots.length; i++) {
            Slot slot = slots[i];
            if (slot.kind != Kind.Empty) {
                var chosen = slot.randomDeck ? decks.validate(randomChoices.next()) : slot.deck;
                String name = slot.kind == Kind.AI ? nextName.next() : slot.name;
                occupied.add(new ForgeMatch.Occupant(i + 1, "private-" + (i + 1), chosen.seat(name),
                        slot.kind == Kind.Human, slot.aiProfile));
            }
        }
        var game = ForgeMatch.multiplayer(db, "local-match-1", occupied, aiPacing);
        var roomRelay = relay;
        match = new PrivateMatchHost(game, fingerprint, gamePort, 1, grace, transport,
                (socket, seat) -> roomRelay == null || roomRelay.allows(socket, game.roster().get(seat - 1).lobbySlot()));
        roster = game.roster();
    }

    synchronized void setAiPacing(AiPacing speed) {
        editing();
        aiPacing = java.util.Objects.requireNonNull(speed);
    }

    synchronized View view(int recipient) {
        var rows = new ArrayList<Row>();
        for (int i = 0; i < slots.length; i++) {
            Slot slot = slots[i];
            String deck = slot.deck == null ? "Missing" : "Valid";
            if (slot.deck != null && (recipient == i + 1 || slot.kind == Kind.AI)) deck = slot.deck.description();
            boolean randomReady = slot.randomDeck && !decks.presets().isEmpty();
            if (slot.randomDeck) deck = randomReady ? "Random Commander Deck" : "Random Commander Deck | No compatible presets";
            boolean connected = slot.kind == Kind.Human && (i == 0 || slot.connection != null);
            rows.add(new Row(i + 1, slot.kind, slot.name, connected, deck,
                    randomReady || slot.deck != null && (i == 0 || slot.kind == Kind.AI || slot.ready), slot.aiProfile));
        }
        Launch launch = null;
        if (match != null && !match.isClosed()) {
            for (int i = 0; i < roster.size(); i++) {
                if (roster.get(i).lobbySlot() != recipient) continue;
                var projected = new ArrayList<PlayerInfo>();
                for (int offset = 0; offset < roster.size(); offset++) {
                    int logicalIndex = (i + offset) % roster.size();
                    var occupant = roster.get(logicalIndex);
                    var seat = occupant.deck();
                    var cosmetics = slots[occupant.lobbySlot() - 1].cosmetics;
                    projected.add(new PlayerInfo(seat.name(), seat.commanders().stream()
                            .map(name -> seat.overrides().getOrDefault(name, db.grpId(name))).toList(),
                            logicalIndex + 1, !occupant.human(), cosmetics.avatar(), cosmetics.sleeve()));
                }
                launch = new Launch(i + 1, match.invite(i + 1), List.copyOf(projected));
            }
        }
        return new View(List.copyOf(rows), match == null ? blocker() : match.isClosed() ? "Match ended" : "Roster frozen", launch, aiPacing);
    }

    private String blocker() {
        int occupied = 0;
        for (Slot slot : slots) if (slot.kind != Kind.Empty) occupied++;
        if (occupied < 2) return "Configure at least two occupied slots";
        for (int i = 0; i < slots.length; i++) {
            Slot slot = slots[i];
            if (slot.kind == Kind.Empty) continue;
            String prefix = "Slot " + (i + 1) + " ";
            if (i != 0 && slot.kind == Kind.Human && slot.connection == null) return prefix + "is waiting for a guest";
            if (slot.randomDeck && decks.presets().isEmpty()) return "No compatible Forge Commander presets are available for random AI decks.";
            if (!slot.randomDeck && slot.deck == null) return prefix + "needs a valid Commander deck";
            if (i != 0 && slot.kind == Kind.Human && !slot.ready) return prefix + "is not ready";
        }
        return null;
    }

    private void editing() {
        if (closed || match != null) throw new IllegalArgumentException("The roster is frozen or the lobby is closed");
    }

    private void accept() {
        while (!closed) {
            try {
                Socket socket = listener.accept();
                synchronized (this) {
                    if (closed || connections.size() >= 12) { socket.close(); continue; }
                    connections.add(socket);
                }
                PrivateMatchHost.daemon("commander-lobby-guest", () -> serve(socket));
            } catch (IOException failure) {
                close();
            }
        }
    }

    private void serve(Socket socket) {
        int index = 0;
        try (socket) {
            PeerLink link = new PeerLink(socket);
            link.setReadTimeout(PrivateMatchHost.READ_TIMEOUT);
            JsonObject join = request(link, PeerLink.HELLO);
            if (join == null) return;
            index = join.get("slot").getAsInt();
            String key = join.get("invite").getAsString();
            Slot candidate;
            CommanderFriendInvites.SeatBinding friend;
            String rejection;
            synchronized (this) {
                candidate = index >= 2 && index <= slots.length ? slots[index - 1] : null;
                rejection = seatRejection(socket, index, candidate, key, join);
                friend = candidate == null ? null : candidate.friend;
            }
            if (rejection != null) {
                link.sendText(PeerLink.REJECT, "Lobby admission rejected. " + rejection);
                return;
            }
            if (friend != null && !proveFriend(link, friend)) {
                link.sendText(PeerLink.REJECT, "This seat requires the friend acceptance key.");
                return;
            }
            synchronized (this) {
                // A cancel, expiry, or another connection may have won during the TLS proof exchange.
                rejection = slots[index - 1] != candidate || candidate.friend != friend ? "Use the current invitation for your seat."
                        : seatRejection(socket, index, candidate, key, join);
                if (rejection == null) {
                    if (match == null) {
                        candidate.name = CommanderDecks.label(join.get("name").getAsString(), "Guest " + index);
                        candidate.cosmetics = readCosmetics(join);
                    }
                    candidate.connection = socket;
                    if (friend != null) candidate.friendAdmitted = true;
                }
            }
            if (rejection != null) {
                link.sendText(PeerLink.REJECT, "Lobby admission rejected. " + rejection);
                return;
            }
            if (!sendView(link, index, socket)) return;
            JsonObject command;
            while ((command = request(link, COMMAND)) != null) {
                try {
                    synchronized (this) {
                        Slot slot = slots[index - 1];
                        if (slot.connection != socket) return;
                        String action = command.get("action").getAsString();
                        if (!action.equals("status")) {
                            editing();
                            switch (action) {
                                case "deck" -> {
                                    slot.deck = decks.validate(JSON.fromJson(command.get("deck"), CommanderDecks.Choice.class));
                                    if (command.has("cosmetics")) slot.cosmetics = readCosmetics(command);
                                    slot.ready = false;
                                }
                                case "ready" -> {
                                    if (slot.deck == null) throw new IllegalArgumentException("Select a valid Commander deck first");
                                    slot.ready = command.get("ready").getAsBoolean();
                                }
                                default -> throw new IllegalArgumentException("Unsupported lobby action");
                            }
                        }
                    }
                    if (!sendView(link, index, socket)) return;
                } catch (IllegalArgumentException failure) {
                    link.sendText(PeerLink.REJECT, failure.getMessage());
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // A broken connection or malformed frame can only retire its own lobby attachment.
        } finally {
            synchronized (this) {
                if (index >= 2 && index <= slots.length && slots[index - 1].connection == socket) {
                    Slot slot = slots[index - 1];
                    slot.connection = null;
                    if (match == null) {
                        slot.name = "";
                        slot.ready = false;
                        slot.deck = null;
                    }
                }
            }
            connections.remove(socket);
        }
    }

    private static boolean proveFriend(PeerLink link, CommanderFriendInvites.SeatBinding friend) throws IOException {
        byte[] challenge = CommanderInviteCrypto.random(32);
        link.setReadTimeout(5000);
        try {
            link.sendText(FRIEND_CHALLENGE, CommanderInviteCrypto.encode(challenge));
            var frame = link.read();
            return frame != null && frame.type() == FRIEND_PROOF && frame.body().length <= 86 &&
                    CommanderInviteCrypto.verify(friend.possession(), challenge, CommanderInviteCrypto.decode(frame.text(), 64));
        } catch (java.security.GeneralSecurityException | IllegalArgumentException invalid) {
            return false;
        } finally {
            link.setReadTimeout(PrivateMatchHost.READ_TIMEOUT);
        }
    }

    private static Cosmetics readCosmetics(JsonObject packet) {
        if (!packet.has("cosmetics") || !packet.get("cosmetics").isJsonObject()) return Cosmetics.DEFAULT;
        return JSON.fromJson(packet.get("cosmetics"), Cosmetics.class);
    }

    private String seatRejection(Socket socket, int index, Slot slot, String key, JsonObject join) {
        return relay != null && !relay.allows(socket, index) ? "This relay connection is assigned to another seat."
                : admissionRejection(slot, key, join);
    }

    private String admissionRejection(Slot slot, String key, JsonObject join) {
        if (slot == null || slot.invite == null || !MessageDigest.isEqual(
                slot.invite.credential().getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8)))
            return "Use the current invitation for your seat.";
        if (closed || ended()) return "The host's room has ended.";
        if (slot.friend != null && (slot.friendAdmitted || slot.friend.expired() || match != null))
            return "This friend grant has already been used or expired.";
        if (slot.connection != null) return "This seat is already connected. Close the previous guest lobby.";
        if (join.get("v").getAsInt() != VERSION) return "The host and guest need compatible ForgeCommander versions.";
        String offered = join.get("fp").getAsString();
        if (fingerprint.equals(offered)) return null;
        int hostSeparator = fingerprint.lastIndexOf(':');
        int guestSeparator = offered.lastIndexOf(':');
        if (hostSeparator < 0 || guestSeparator < 0)
            return "The Arena build or generated card database differs from the host.";
        if (!fingerprint.substring(hostSeparator + 1).equals(offered.substring(guestSeparator + 1)))
            return "The Arena build differs from the host. Use the same patched Arena build on both computers.";
        return "The generated card database differs from the host. Build it with the same ForgeCommander version on both computers.";
    }

    private boolean sendView(PeerLink link, int index, Socket socket) throws IOException {
        View snapshot;
        synchronized (this) {
            if (slots[index - 1].connection != socket || closed) return false;
            snapshot = view(index);
        }
        link.sendText(STATUS, JSON.toJson(snapshot));
        return true;
    }

    private static JsonObject request(PeerLink link, int type) throws IOException {
        var frame = link.read();
        if (frame == null) return null;
        if (frame.type() != type || frame.body().length > 65536) throw new IOException("Invalid lobby frame");
        return JSON.fromJson(frame.text(), JsonObject.class);
    }

    private static void closeSocket(Socket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) {}
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try { listener.close(); } catch (IOException ignored) {}
        connections.forEach(CommanderLobby::closeSocket);
        if (match != null) match.close();
    }
}
