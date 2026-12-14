package forge.mtga.peer;

import com.google.gson.JsonParser;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.mtga.draft.TableLink;
import forge.mtga.forge.CardDb;
import forge.mtga.forge.HeadlessGui;
import java.io.File;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class CommanderFriendInvitesFixture {
    private static final String FP = "fixture-card-database:fixture-client";
    private static final String BUILD = CommanderRelay.invitation("", FP, "").build();
    private static final String HOST = id(1), FIRST = id(2), SECOND = id(3), THIRD = id(4);

    private static final class TestClock extends Clock {
        long now = 1_800_000_000_000L;
        @Override public long millis() { return now; }
        @Override public Instant instant() { return Instant.ofEpochMilli(now); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }

    private record Wire(String from, String to, String payload) {}

    private static final class Network {
        final TestClock clock = new TestClock();
        final ArrayDeque<Wire> wire = new ArrayDeque<>();
        final Map<String, CommanderFriendInvites> peers = new LinkedHashMap<>();
        final Map<String, List<CommanderFriendInvites.GuestView>> views = new LinkedHashMap<>();

        CommanderFriendInvites add(String id, String build) {
            var result = new CommanderFriendInvites(id, build, clock, (to, payload) -> {
                wire.add(new Wire(id, to, payload));
                return true;
            }, view -> views.put(id, view));
            peers.put(id, result);
            return result;
        }

        void send(Wire frame) {
            var target = peers.get(frame.to);
            if (target != null) target.receive(frame.from, frame.payload);
        }

        void flush() { while (!wire.isEmpty()) send(wire.remove()); }
        String pending(String id) { return views.get(id).get(0).id(); }
        String state(CommanderFriendInvites host) { return host.hostView().get(0).state(); }
    }

    @FunctionalInterface private interface Checked { void run() throws Exception; }
    private static void rejects(Checked work, String message) throws Exception {
        try { work.run(); }
        catch (IOException | IllegalArgumentException rejected) {
            check(rejected.getMessage().contains(message), "Unexpected rejection: " + rejected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection: " + message);
    }

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static String id(int n) { return new UUID(0, n).toString(); }

    private static void protocol() throws Exception {
        var net = new Network();
        var host = net.add(HOST, BUILD);
        var guest = net.add(FIRST, BUILD);
        net.add(SECOND, "0".repeat(64));
        host.offer(2, FIRST);
        var first = net.wire.peek();
        net.send(new Wire(THIRD, FIRST, first.payload));
        check(!net.views.containsKey(FIRST), "Unrelated sender impersonated the host");
        net.flush();
        check("Delivered".equals(net.state(host)), "Receipt was not acknowledged");
        net.send(first);
        check(net.views.get(FIRST).size() == 1, "Duplicate offer was displayed");
        rejects(() -> host.offer(3, FIRST), "already has");
        rejects(() -> host.checkGather(account -> true), "outstanding");
        net.clock.now += 3500;
        host.offer(2, FIRST);
        net.flush();
        check(net.views.get(FIRST).size() == 1, "Resend produced another invitation");
        guest.respond(net.pending(FIRST), false);
        net.flush();
        check("Declined".equals(net.state(host)), "Decline not surfaced");

        host.offer(2, SECOND);
        net.flush();
        check("Incompatible".equals(net.state(host)) && !net.views.containsKey(SECOND), "Incompatible friend offered admission");
        host.offer(2, THIRD);
        net.flush();
        check("Pending".equals(net.state(host)), "Offline drop treated as acceptance");
        net.clock.now += CommanderFriendInvites.OFFER_MS + 1;
        host.expire();
        check("Expired".equals(net.state(host)), "Offline offer did not expire");
        host.offer(2, FIRST);
        var delayed = net.wire.remove();
        host.cancel(2);
        net.flush();
        net.send(delayed);
        check(net.views.get(FIRST).isEmpty(), "An offer arriving after cancellation opened a prompt");
        host.offer(2, FIRST);
        net.flush();
        String expiring = net.pending(FIRST);
        net.clock.now += CommanderFriendInvites.OFFER_MS + 1;
        rejects(() -> guest.respond(expiring, true), "no longer available");
        host.offer(2, FIRST);
        net.flush();
        String accepted = net.pending(FIRST);
        guest.respond(accepted, true);
        net.flush();
        rejects(() -> host.checkGather(account -> false), "offline");
        host.checkGather(account -> true);
        String invite = CommanderRelay.invitation(CommanderRelay.roomCode(), FP,
                new CommanderTransport.Listener(null, null, "01".repeat(16)).invitation(2).code()).encode();
        var bindings = new ArrayList<CommanderFriendInvites.SeatBinding>();
        host.grant(2, invite, bindings::add);
        var valid = net.wire.remove();
        check(!valid.payload.contains(invite), "Plaintext grant on social wire");
        var damaged = JsonParser.parseString(valid.payload.substring(CommanderFriendInvites.PREFIX.length())).getAsJsonObject();
        String ciphertext = damaged.get("cipher").getAsString();
        damaged.addProperty("cipher", (ciphertext.startsWith("A") ? "B" : "A") + ciphertext.substring(1));
        net.send(new Wire(HOST, FIRST, CommanderFriendInvites.PREFIX + damaged));
        rejects(() -> guest.take(accepted), "no longer available");
        net.send(new Wire(THIRD, FIRST, valid.payload));
        rejects(() -> guest.take(accepted), "no longer available");
        var replacement = net.add(FIRST, BUILD);
        net.send(valid);
        rejects(() -> replacement.take(accepted), "no longer available");
        net.peers.put(FIRST, guest);
        net.send(valid);
        var seat = guest.take(accepted);
        check(seat.invitation().equals(invite) && bindings.size() == 1, "Grant was not recovered and bound");
        net.send(valid);
        rejects(() -> guest.take(accepted), "no longer available");
        byte[] challenge = CommanderInviteCrypto.random(32);
        byte[] proof = CommanderInviteCrypto.sign(seat.possession(), challenge);
        check(CommanderInviteCrypto.verify(bindings.get(0).possession(), challenge, proof), "Possession proof failed");
        check(!CommanderInviteCrypto.verify(bindings.get(0).possession(), CommanderInviteCrypto.random(32), proof),
                "Proof was replayable on another attachment");
        host.resetHost();
        net.flush();
        check(guest.canceledByHost(accepted, HOST), "Lobby closure did not revoke in-flight admission");
        check(host.hostView().isEmpty(), "New room inherited an invitation");
        System.out.println("COMMANDER FRIEND INVITATION LIFECYCLE, PRIVATE GRANT AND PROOF OK");
    }

    private static void room(CardDb db, List<CommanderDecks.Choice> decks, String coordinator, String layout) throws Exception {
        var net = new Network();
        var invitations = net.add(HOST, BUILD);
        var accounts = List.of(HOST, FIRST, SECOND, THIRD);
        for (int i = 1; i < 4; i++) if (layout.charAt(i) == 'H') net.add(accounts.get(i), BUILD);
        var codes = new LinkedHashMap<Integer, String>();
        var tickets = new LinkedHashMap<Integer, TableLink.Ticket>();
        var guestRelays = new ArrayList<CommanderRelay>();
        var guests = new ArrayList<CommanderLobbyClient>();
        CommanderRelay hostRelay = null;
        try (var lobby = new CommanderLobby(db, FP, "Host", 0, 0, Duration.ofSeconds(120), CommanderTransport.relayListener())) {
            for (int i = 0; i < layout.length(); i++) {
                switch (layout.charAt(i)) {
                    case 'A' -> { lobby.configure(i + 1, CommanderLobby.Kind.AI); lobby.setDeck(i + 1, decks.get(i)); }
                    case 'H' -> {
                        if (i == 0) lobby.setDeck(1, decks.get(0));
                        else {
                            lobby.configure(i + 1, CommanderLobby.Kind.Human);
                            codes.put(i + 1, lobby.invite(i + 1));
                            invitations.offer(i + 1, accounts.get(i));
                        }
                    }
                    default -> {}
                }
            }
            net.flush();
            for (int slot : codes.keySet()) net.peers.get(accounts.get(slot - 1)).respond(net.pending(accounts.get(slot - 1)), true);
            net.flush();
            invitations.checkGather(net.peers::containsKey);
            String code = CommanderRelay.roomCode();
            var ready = new CompletableFuture<Integer>();
            var since = Instant.now();
            var hostTicket = CommanderRelay.queue(coordinator, CommanderRelay.invitation(code, FP, ""), true, ready::complete);
            try {
                check(ready.get(10, TimeUnit.SECONDS) == 1, "Host did not queue first");
                for (var entry : codes.entrySet()) {
                    var encoded = CommanderRelay.invitation(code, FP, entry.getValue()).encode();
                    invitations.grant(entry.getKey(), encoded, binding -> lobby.bindFriend(entry.getKey(), binding));
                }
                net.flush();
                var grants = new LinkedHashMap<Integer, CommanderFriendInvites.SeatGrant>();
                for (int slot : codes.keySet().stream().sorted(java.util.Comparator.reverseOrder()).toList()) {
                    var account = accounts.get(slot - 1);
                    var seat = net.peers.get(account).take(net.pending(account));
                    grants.put(slot, seat);
                    tickets.put(slot, CommanderRelay.queue(coordinator, CommanderRelay.Invite.parse(seat.invitation(), FP), false, count -> {}));
                }
                hostRelay = CommanderRelay.host(hostTicket.result().get(45, TimeUnit.SECONDS), codes, lobby.port(), lobby::gamePort, since);
                lobby.relay(hostRelay);
                hostRelay.startHost();
                for (var entry : tickets.entrySet()) {
                    int slot = entry.getKey();
                    var seat = grants.get(slot);
                    var invite = CommanderRelay.Invite.parse(seat.invitation(), FP);
                    var relay = CommanderRelay.guest(entry.getValue().result().get(45, TimeUnit.SECONDS), invite, since);
                    guestRelays.add(relay);
                    var direct = CommanderTransport.decodeInvitation(invite.direct());
                    var endpoint = CommanderTransport.relayEndpoint(direct.pin());
                    rejects(() -> new CommanderLobbyClient(endpoint, relay.lobbyPort(), direct.credential(), FP, "Unbound"), "matching friend");
                    var wrong = CommanderInviteCrypto.keys("Ed25519").getPrivate();
                    for (int retry = 0; retry < 2; retry++) {
                        rejects(() -> new CommanderLobbyClient(endpoint, relay.lobbyPort(), direct.credential(), FP, "Unbound", wrong),
                                "friend acceptance key");
                    }
                    var client = new CommanderLobbyClient(endpoint, relay.lobbyPort(), direct.credential(), FP, "Guest " + slot, seat.possession());
                    guests.add(client);
                    client.deck(decks.get(slot - 1));
                    client.ready(true);
                }
                lobby.start();
                check(lobby.view(1).launch().players().size() == layout.chars().filter(c -> c != '-').count(), "Roster lost a participant");
                for (var guest : guests) {
                    var view = guest.status();
                    check(view.rows().get(0).deck().equals("Valid") && view.launch() != null, "Deck privacy or launch failed");
                    var seat = grants.get(guest.slot);
                    var invite = CommanderRelay.Invite.parse(seat.invitation(), FP);
                    var direct = CommanderTransport.decodeInvitation(invite.direct());
                    var endpoint = CommanderTransport.relayEndpoint(direct.pin());
                    int port = guestRelays.get(guests.indexOf(guest)).lobbyPort();
                    guest.close();
                    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                    do {
                        if (!lobby.view(1).rows().get(guest.slot - 1).connected()) break;
                        Thread.sleep(20);
                    } while (System.nanoTime() < deadline);
                    rejects(() -> new CommanderLobbyClient(endpoint, port, direct.credential(), FP, "Second", seat.possession()),
                            "already been used");
                }
            } finally {
                hostTicket.cancel();
                tickets.values().forEach(TableLink.Ticket::cancel);
                guests.forEach(CommanderLobbyClient::close);
                guestRelays.forEach(CommanderRelay::close);
                if (hostRelay != null) hostRelay.close();
            }
        }
        System.out.println("COMMANDER FRIEND GRANTS THROUGH LOCAL RELAY " + layout + " OK");
    }

    private static void missingGuest(CardDb db, CommanderDecks.Choice deck, String coordinator) throws Exception {
        try (var lobby = new CommanderLobby(db, FP, "Host", 0, 0, Duration.ofSeconds(120), CommanderTransport.relayListener())) {
            lobby.setDeck(1, deck);
            lobby.configure(2, CommanderLobby.Kind.Human);
            var code = CommanderRelay.roomCode();
            var first = new CompletableFuture<Integer>();
            var ticket = CommanderRelay.queue(coordinator, CommanderRelay.invitation(code, FP, ""), true, first::complete);
            try {
                check(first.get(10, TimeUnit.SECONDS) == 1, "Host did not queue first");
                var room = ticket.result().get(45, TimeUnit.SECONDS);
                rejects(() -> CommanderRelay.host(room, Map.of(2, lobby.invite(2)), lobby.port(), lobby::gamePort, Instant.now()),
                        "missed formation");
                lobby.configure(2, CommanderLobby.Kind.AI);
                lobby.setDeck(2, deck);
                lobby.start();
                check(lobby.view(1).launch().players().size() == 2, "A missing human froze the roster");
            } finally {
                ticket.cancel();
            }
        }
        System.out.println("COMMANDER MISSING RELAY GUEST REJECTED, ROSTER REMAINS EDITABLE");
    }

    public static void main(String[] args) throws Exception {
        protocol();
        if (args.length == 0) return;
        if (!args[2].matches("ws://127\\.0\\.0\\.1:[0-9]+")) throw new IllegalArgumentException("Use a local Worker.");
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        var db = new CardDb(CardDb.findDatabase(new File(args[1])));
        var registry = new CommanderDecks(db);
        var decks = List.of(
                registry.fromArena("Commander\n1 Isamaru, Hound of Konda\nDeck\n99 Plains"),
                registry.fromArena("Commander\n1 Yargle, Glutton of Urborg\nDeck\n99 Swamp"),
                registry.fromArena("Commander\n1 Krenko, Mob Boss\nDeck\n99 Mountain"),
                registry.fromArena("Commander\n1 Ghalta, Primal Hunger\nDeck\n99 Forest"));
        for (String layout : List.of("HHAA", "HHHA", "HHHH", "H-HA")) room(db, decks, args[2], layout);
        missingGuest(db, decks.get(0), args[2]);
    }
}
