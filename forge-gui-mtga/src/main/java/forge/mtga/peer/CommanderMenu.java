package forge.mtga.peer;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import forge.mtga.fd.DeckStore;
import forge.mtga.fd.ProfileApi;
import forge.mtga.forge.AiPacing;
import forge.mtga.forge.CardDb;
import forge.mtga.net.MatchDoorServer;
import forge.mtga.profile.ProfileStore;
import forge.mtga.social.SocialClient;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Loopback presentation adapter for the native menu. CommanderLobby still owns the roster and rules integration. */
public final class CommanderMenu implements AutoCloseable {
    private static final int MAX_REQUEST = 131072;
    static final String AI_PACING_PREFERENCE = "commanderAiPacing";
    private final byte[] authorization;
    private final CardDb db;
    private final DeckStore savedDecks;
    private final String fingerprint;
    private final String name;
    private final CommanderDecks decks;
    private final ProfileStore profiles;
    private final ProfileApi profile;
    private CommanderLobby host;
    private CommanderLobbyClient guest;
    private CommanderRelay relay;
    private forge.mtga.draft.TableLink.Ticket gathering;
    private CommanderRelay.Invite invitation;
    private CommanderDecks.Choice prepared;
    private CommanderLobby.Cosmetics preparedCosmetics;
    private MatchDoorServer door;
    private Instant gatheredAt;
    private String code;
    private String mode;
    private String status;
    private volatile int waiting;
    private Map<Integer, String> invited = Map.of();
    private final Map<String, DeckOption> options = new LinkedHashMap<>();
    private String interruption;
    private boolean completed;
    private long launchGeneration;
    private SocialClient social;
    private CommanderFriendInvites friends;
    private CommanderFriendInvites.SeatGrant friendJoining;

    private record DeckOption(String id, String label, boolean saved, CommanderDecks.Choice preset) {}
    private record DeckLabel(String id, String label) {}
    private record Launch(int port, List<CommanderLobby.PlayerInfo> players, boolean host, long expiry) {}
    private record View(String mode, int localSlot, String status, String blocker, boolean gathering,
                        boolean formed, boolean started, boolean ready, String deck, boolean online,
                        String interruption, List<CommanderLobby.Row> rows, AiPacing aiPacing, List<String> aiProfiles,
                        boolean friendInvites, List<CommanderFriendInvites.HostView> invitations) {}

    public CommanderMenu(String token, CardDb db, File client, String name, ProfileApi profile,
                         DeckStore savedDecks) throws IOException {
        authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        this.db = db;
        this.savedDecks = savedDecks;
        this.name = name;
        this.profile = profile;
        this.profiles = profile.store();
        decks = new CommanderDecks(db);
        var state = CommanderLobby.JSON.fromJson(Files.readString(client.toPath().resolve("forge-patch/state.json"))
                .replaceFirst("^\uFEFF", ""), JsonObject.class);
        var original = CommanderLobby.JSON.fromJson(state.get("fingerprint").getAsString(), JsonObject.class);
        String core = original.get("coreSha256").getAsString();
        if (!core.matches("[0-9a-fA-F]{64}") || !state.getAsJsonObject("steps").getAsJsonObject("patch").get("ok").getAsBoolean())
            throw new IOException("Prepare a current patched MTGA Forge client for Commander");
        fingerprint = PeerGuest.fingerprint(CardDb.findDatabase(client)) + ":" + core.toLowerCase(java.util.Locale.ROOT);
    }

    public synchronized void attachSocial(SocialClient social) {
        this.social = social;
        friends = new CommanderFriendInvites(profiles.load().playerId, CommanderRelay.invitation("", fingerprint, "").build(),
                Clock.systemUTC(), social::sendCommanderMessage,
                list -> social.commanderInvitations(CommanderLobby.JSON.toJsonTree(list).getAsJsonArray()));
        social.onCommanderMessage(CommanderFriendInvites.PREFIX, this::friendMessage);
    }

    private synchronized void friendMessage(String from, String payload) { friends.receive(from, payload); }

    public void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            if (!"/commander".equals(exchange.getRequestURI().getPath()) || exchange.getRequestURI().getRawQuery() != null
                    || !"POST".equals(exchange.getRequestMethod()) || header == null
                    || !MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.UTF_8))) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST + 1);
            if (body.length > MAX_REQUEST) {
                exchange.sendResponseHeaders(413, -1);
                return;
            }
            Object result;
            try {
                result = execute(CommanderLobby.JSON.fromJson(new String(body, StandardCharsets.UTF_8), JsonObject.class));
            } catch (IllegalArgumentException | IOException problem) {
                result = Map.of("error", problem.getMessage() == null ? "Commander action failed." : problem.getMessage());
            } catch (RuntimeException problem) {
                result = Map.of("error", "Commander action failed. Return and try again.");
            }
            byte[] reply = CommanderLobby.JSON.toJson(result).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
        }
    }

    private synchronized Object execute(JsonObject request) throws IOException {
        return switch (request.get("action").getAsString()) {
            case "status" -> view();
            case "solo", "host" -> create(request.get("action").getAsString());
            case "join" -> join(request.get("invite").getAsString());
            case "configure" -> {
                if (host == null || gathering != null || relay != null) throw new IllegalArgumentException("Cancel gathering before changing the roster.");
                int slot = request.get("slot").getAsInt();
                if (slot < 2 || slot > 4) throw new IllegalArgumentException("Choose slot 2, 3 or 4.");
                var kind = CommanderLobby.Kind.valueOf(request.get("kind").getAsString());
                if ("solo".equals(mode) && kind == CommanderLobby.Kind.Human) throw new IllegalArgumentException("Solo seats can be AI or Empty.");
                host.configure(slot, kind);
                if (friends != null) friends.cancel(slot);
                if (kind == CommanderLobby.Kind.AI) restoreRandom(slot);
                yield view();
            }
            case "gather" -> gather();
            case "cancelGathering" -> cancelGathering();
            case "invite" -> {
                int slot = request.get("slot").getAsInt();
                if (friends != null && friends.reserved(slot) || host != null && host.friendBound(slot))
                    throw new IllegalArgumentException("This seat belongs to a friend invitation.");
                yield Map.of("invite", invitation(slot));
            }
            case "friendOffer", "friendCancel" -> editFriend(request);
            case "friendAccept", "friendDecline", "friendJoin" -> respondToFriend(request);
            case "decks" -> listDecks(request.get("source").getAsString());
            case "deck" -> selectDeck(request);
            case "aiProfile" -> {
                if (host == null) throw new IllegalArgumentException("Only the host can set AI behaviour.");
                host.setAiProfile(request.get("slot").getAsInt(), request.get("profile").getAsString());
                yield view();
            }
            case "pacing" -> {
                if (host == null) throw new IllegalArgumentException("Only the host can set AI speed.");
                String requested = request.has("speed") ? request.get("speed").getAsString() : "";
                AiPacing speed = AiPacing.preference(requested);
                if (!speed.name().equals(requested)) throw new IllegalArgumentException("Choose a supported AI speed.");
                host.setAiPacing(speed);
                profiles.update(profile -> profile.preferences.put(AI_PACING_PREFERENCE, speed.name()));
                yield view();
            }
            case "ready" -> {
                if (guest == null) throw new IllegalArgumentException("Wait for a seat before readying.");
                guest.ready(request.get("ready").getAsBoolean());
                yield view();
            }
            case "start" -> {
                if (host == null || gathering != null || "host".equals(mode) && relay == null)
                    throw new IllegalArgumentException("Wait for the lobby to form.");
                host.start();
                yield view();
            }
            case "enter" -> enter();
            case "leave" -> { close(); yield view(); }
            default -> throw new IllegalArgumentException("Unknown Commander action.");
        };
    }

    private View create(String kind) throws IOException {
        if ("host".equals(kind)) CommanderRelay.coordinator();
        close();
        host = new CommanderLobby(db, fingerprint, name, 0, 0, Duration.ofSeconds(120),
                "host".equals(kind) ? CommanderTransport.relayListener() : CommanderTransport.localListener());
        host.setHostCosmetics(CommanderLobby.Cosmetics.from(profile.self()));
        host.setAiPacing(AiPacing.preference(profiles.load().preferences.get(AI_PACING_PREFERENCE)));
        mode = kind;
        if ("solo".equals(kind)) {
            for (int slot = 2; slot <= 4; slot++) {
                host.configure(slot, CommanderLobby.Kind.AI);
                restoreRandom(slot);
            }
        } else {
            host.configure(2, CommanderLobby.Kind.Human);
            host.configure(3, CommanderLobby.Kind.AI);
            host.configure(4, CommanderLobby.Kind.AI);
            restoreRandom(3);
            restoreRandom(4);
        }
        return view();
    }

    private View join(String text) throws IOException {
        return join(text, null);
    }

    private View join(String text, CommanderFriendInvites.SeatGrant grant) throws IOException {
        String coordinator = CommanderRelay.coordinator();
        var decoded = CommanderRelay.Invite.parse(text, fingerprint);
        close();
        mode = "guest";
        invitation = decoded;
        friendJoining = grant;
        begin(coordinator, decoded, false);
        return view();
    }

    private View gather() throws IOException {
        if (host == null || !"host".equals(mode) || gathering != null || relay != null)
            throw new IllegalArgumentException("Create an Internet lobby before gathering.");
        if (friends != null) friends.checkGather(account -> social.commanderFriend(account, true));
        var guests = new LinkedHashMap<Integer, String>();
        for (var row : host.view(1).rows()) {
            if (row.slot() > 1 && row.kind() == CommanderLobby.Kind.Human) {
                host.configure(row.slot(), row.kind());
                guests.put(row.slot(), host.invite(row.slot()));
            }
        }
        if (guests.isEmpty()) throw new IllegalArgumentException("Configure at least one human guest. Use Play against AI for solo.");
        invited = Map.copyOf(guests);
        code = CommanderRelay.roomCode(1 + invited.size());
        begin(CommanderRelay.coordinator(), CommanderRelay.invitation(code, fingerprint, ""), true);
        return view();
    }

    private View editFriend(JsonObject request) throws IOException {
        int slot = request.get("slot").getAsInt();
        if (friends == null || host == null || !"host".equals(mode) || gathering != null || relay != null || host.frozen()
                || slot < 2 || slot > 4 || host.view(1).rows().get(slot - 1).kind() != CommanderLobby.Kind.Human)
            throw new IllegalArgumentException("Choose an available human seat before gathering.");
        if ("friendCancel".equals(request.get("action").getAsString())) friends.cancel(slot);
        else {
            String account = request.get("account").getAsString();
            if (!social.commanderFriend(account, true))
                throw new IllegalArgumentException("This friend is offline or unavailable.");
            friends.offer(slot, account);
        }
        return view();
    }

    private View respondToFriend(JsonObject request) throws IOException {
        if (friends == null) throw new IllegalArgumentException("Sign in to Friends and try again.");
        String id = request.get("id").getAsString();
        String action = request.get("action").getAsString();
        if (!"friendDecline".equals(action) && (mode != null || door != null))
            throw new IllegalArgumentException("Leave your current Commander lobby or match first.");
        if ("friendJoin".equals(action)) {
            var grant = friends.take(id);
            try {
                return join(grant.invitation(), grant);
            } catch (IOException | RuntimeException failure) {
                close();
                friends.guestAbandon(id);
                throw failure;
            }
        } else {
            if ("friendAccept".equals(action)) CommanderRelay.coordinator();
            try {
                friends.respond(id, "friendAccept".equals(action));
            } catch (GeneralSecurityException failure) {
                throw new IOException("Could not prepare a secure Commander invitation.");
            }
        }
        return view();
    }

    private View cancelGathering() throws IOException {
        if (host == null || host.frozen() || !"host".equals(mode))
            throw new IllegalArgumentException("This roster is frozen.");
        if (friends != null) friends.resetHost();
        if (gathering != null) gathering.cancel();
        if (relay != null) relay.close();
        gathering = null;
        relay = null;
        host.relay(null);
        code = null;
        invited = Map.of();
        for (var row : host.view(1).rows()) {
            if (row.slot() > 1 && row.kind() == CommanderLobby.Kind.Human) host.configure(row.slot(), row.kind());
        }
        status = "Gathering cleared. Invite friends or share fresh codes.";
        return view();
    }

    private void begin(String coordinator, CommanderRelay.Invite invite, boolean owner) {
        waiting = 0;
        gatheredAt = Instant.now();
        status = null;
        gathering = CommanderRelay.queue(coordinator, invite, owner, count -> waiting = count);
        gathering.result().orTimeout(200, TimeUnit.SECONDS);
    }

    private String invitation(int slot) {
        if (host == null || code == null || waiting == 0 || gathering == null || !invited.containsKey(slot))
            throw new IllegalArgumentException("Wait for gathering to start and select an invited human slot.");
        return CommanderRelay.invitation(code, fingerprint, invited.get(slot)).encode();
    }

    private void advance() throws IOException {
        if (friendJoining != null && friends.canceledByHost(friendJoining.offer(), friendJoining.source())) {
            close();
            status = "The host canceled your Commander invitation.";
            return;
        }
        if (relay != null && relay.ended() && door == null) {
            close();
            status = "The relay room ended. Create a new lobby or ask the host for a fresh invitation.";
        }
        if (gathering == null) return;
        if (!gathering.result().isDone()) {
            if (host != null && waiting > 0 && friends != null) {
                try {
                    for (int slot : invited.keySet())
                        friends.grant(slot, invitation(slot), binding -> host.bindFriend(slot, binding));
                } catch (GeneralSecurityException failure) {
                    cancelGathering();
                    status = "Could not prepare a secure seat grant. Start a new gathering.";
                }
            }
            return;
        }
        var pending = gathering;
        gathering = null;
        try {
            var ticket = pending.result().join();
            if (host != null) {
                relay = CommanderRelay.host(ticket, invited, host.port(), host::gamePort, gatheredAt);
                host.relay(relay);
                relay.startHost();
            } else {
                relay = CommanderRelay.guest(ticket, invitation, gatheredAt);
                var direct = CommanderTransport.decodeInvitation(invitation.direct());
                guest = new CommanderLobbyClient(CommanderTransport.relayEndpoint(direct.pin()), relay.lobbyPort(),
                        direct.credential(), fingerprint, name, friendJoining == null ? null : friendJoining.possession(),
                        CommanderLobby.Cosmetics.from(profile.self()));
                if (friendJoining != null) {
                    friends.guestConnected(friendJoining.offer());
                    friendJoining = null;
                }
                if (prepared != null) guest.deck(prepared, preparedCosmetics);
            }
            status = null;
        } catch (IOException | RuntimeException problem) {
            pending.cancel();
            if (guest != null) guest.close();
            if (relay != null) relay.close();
            guest = null;
            relay = null;
            if (host != null) host.relay(null);
            if (friends != null) {
                if (host != null) friends.resetHost();
                if (friendJoining != null) friends.guestAbandon(friendJoining.offer());
            }
            friendJoining = null;
            code = null;
            status = "The private room could not form. If a guest missed formation, gather again and share fresh invitations.";
        }
    }

    private Object listDecks(String source) {
        options.clear();
        if ("saved".equals(source)) {
            for (var saved : savedDecks.all()) {
                if (!decks.hasCommander(saved)) continue;
                var summary = saved.getAsJsonObject("Summary");
                String id = summary.get("DeckId").getAsString();
                options.put(id, new DeckOption(id, summary.get("Name").getAsString(), true, null));
            }
        } else if ("presets".equals(source)) {
            for (var preset : decks.presets()) {
                String id = Integer.toString(options.size() + 1);
                options.put(id, new DeckOption(id, preset.description(), false, preset));
            }
        }
        return Map.of("decks", options.values().stream().map(option -> new DeckLabel(option.id(), option.label())).toList());
    }

    private String randomPreference(int seat) {
        return "commanderRandomAi" + seat;
    }

    private void restoreRandom(int seat) {
        if ("true".equals(profiles.load().preferences.get(randomPreference(seat)))) host.setRandomDeck(seat);
    }

    private View selectDeck(JsonObject request) throws IOException {
        if (mode == null) throw new IllegalArgumentException("Open a lobby before choosing decks.");
        int seat = request.get("slot").getAsInt();
        if (host == null && seat != 0 && (guest == null || seat != guest.slot))
            throw new IllegalArgumentException("Guests can only choose their own deck.");
        if (request.has("random") && request.get("random").getAsBoolean()) {
            if (host == null) throw new IllegalArgumentException("Only the host can configure random AI decks.");
            host.setRandomDeck(seat);
            profiles.update(profile -> profile.preferences.put(randomPreference(seat), "true"));
            return view();
        }
        CommanderDecks.Choice deck;
        var cosmetics = CommanderLobby.Cosmetics.from(profile.self());
        if (request.has("text")) {
            String text = request.get("text").getAsString();
            if (text.getBytes(StandardCharsets.UTF_8).length > 65536) throw new IllegalArgumentException("Deck exceeds 64 KiB.");
            deck = request.has("format") && "arena".equals(request.get("format").getAsString())
                    ? decks.fromArena(text) : decks.fromText(text);
        } else {
            var option = options.get(request.get("id").getAsString());
            if (option == null) throw new IllegalArgumentException("Select a deck from the current list.");
            if (option.saved()) {
                var saved = savedDecks.get(option.id());
                deck = decks.fromSaved(saved);
                cosmetics = CommanderLobby.Cosmetics.from(profile.forDeck(saved.getAsJsonObject("Summary")));
            } else deck = option.preset();
        }
        if (host != null) {
            host.setDeck(seat, deck, cosmetics);
            if (seat > 1) profiles.update(profile -> profile.preferences.remove(randomPreference(seat)));
        }
        else {
            if (guest != null) guest.deck(deck, cosmetics);
            prepared = deck;
            preparedCosmetics = cosmetics;
        }
        return view();
    }

    private Launch enter() throws IOException {
        if (door != null) throw new IllegalArgumentException("A Commander match is already open.");
        var setup = host != null ? host.view(1).launch() : guest == null ? null : guest.status().launch();
        if (setup == null) throw new IllegalArgumentException("Wait for the host to start the match.");
        var endpoint = host != null ? host.endpoint() : guest.endpoint();
        int port = host != null ? host.gamePort() : relay.gamePort();
        var room = relay;
        long generation = ++launchGeneration;
        var local = new MatchDoorServer(0, () -> new PrivateMatchGuest(endpoint, port, setup.seat(), setup.invite(),
                fingerprint, ended -> lost(generation, room, ended), () -> finished(generation)));
        try {
            local.start();
        } catch (Exception problem) {
            local.stop();
            throw new IOException("Could not open the local Commander Match Door.");
        }
        door = local;
        return new Launch(local.localPort(), setup.players(), host != null,
                relay == null ? 0 : relay.expiryEstimate().getEpochSecond());
    }

    private synchronized void lost(long generation, CommanderRelay room, boolean ended) {
        if (launchGeneration == generation && door != null && !completed)
            interruption = room != null && room.ended() ? "relay-ended" : ended ? "host-ended" : "connection-lost";
    }

    private synchronized void finished(long generation) {
        if (launchGeneration == generation && door != null) completed = true;
    }

    private View view() throws IOException {
        advance();
        CommanderLobby.View lobby = null;
        if (door == null && guest != null) {
            try { lobby = guest.status(); }
            catch (IOException problem) {
                close();
                status = "The host closed the lobby or the connection was lost. Ask for a fresh invitation.";
            }
        }
        if (host != null) lobby = host.view(1);
        if (host != null && friends != null)
            for (var row : lobby.rows()) friends.connected(row.slot(), row.connected());
        int seat = host != null ? 1 : guest != null ? guest.slot : 0;
        boolean ready = lobby != null && seat > 0 && lobby.rows().get(seat - 1).ready();
        String message = gathering == null ? status : waiting == 0 ? "Connecting to the private queue…"
                : "Gathering " + waiting + " player(s). Prepare decks while you wait. Older coordinators use timed gathering.";
        return new View(mode, seat, message, lobby == null ? null : lobby.blocker(),
                gathering != null, relay != null, lobby != null && lobby.launch() != null, ready,
                prepared == null ? null : prepared.description(), online(), interruption,
                lobby == null ? List.of() : lobby.rows(), lobby == null ? null : lobby.aiPacing(),
                host == null ? List.of() : host.aiProfiles(), friends != null,
                host == null || friends == null ? List.of() : friends.hostView());
    }

    private static boolean online() {
        try { CommanderRelay.coordinator(); return true; }
        catch (IllegalArgumentException failure) { return false; }
    }

    @Override public synchronized void close() {
        if (friends != null) {
            friends.resetHost();
            if (friendJoining != null) friends.guestAbandon(friendJoining.offer());
        }
        friendJoining = null;
        var local = door;
        door = null;
        if (local != null) local.stop();
        if (gathering != null) gathering.cancel();
        if (guest != null) guest.close();
        if (host != null) host.close();
        if (relay != null) relay.close();
        gathering = null;
        guest = null;
        host = null;
        relay = null;
        invitation = null;
        prepared = null;
        preparedCosmetics = null;
        options.clear();
        mode = status = code = interruption = null;
        invited = Map.of();
        completed = false;
    }
}
