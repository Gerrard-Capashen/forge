package forge.mtga.peer;

import com.google.gson.JsonObject;
import com.wizards.mtga.gre.*;
import forge.gui.GuiBase;
import forge.localinstance.properties.ForgeConstants;
import forge.model.FModel;
import forge.mtga.art.ArtServer;
import forge.mtga.forge.CardDb;
import forge.mtga.forge.HeadlessGui;
import forge.mtga.net.MatchDoorServer;
import forge.mtga.draft.TableLink;

import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URI;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class CommanderLobbyFixture {
    private static final String FP = "fixture-card-database:fixture-arena-core";
    private static final GREMessageType MULLIGAN = GREMessageType.GREMessageType_MulliganReq;
    private static final GREMessageType ACTIONS = GREMessageType.GREMessageType_ActionsAvailableReq;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface private interface Checked { void run() throws Exception; }

    private static void invalid(Checked action, String message) throws Exception {
        try { action.run(); } catch (IllegalArgumentException expected) {
            check(expected.getMessage().contains(message), "Unexpected rejection: " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection: " + message);
    }

    private static CommanderDecks.Choice imported(CommanderDecks decks, String name, String commander, String basic) throws Exception {
        Path file = Files.createTempFile("commander-lobby-", ".dck");
        try {
            Files.writeString(file, "[metadata]\nName=" + name + "\n[Main]\n99 " + basic + "\n[Commander]\n1 " + commander + "\n");
            return decks.fromFile(file);
        } finally { Files.delete(file); }
    }

    private static CommanderDecks.Choice preset(CommanderDecks decks) throws Exception {
        File[] files = new File(ForgeConstants.COMMANDER_PRECON_DIR).listFiles((dir, name) -> name.endsWith(".dck"));
        if (files != null) for (File file : files) {
            try { return decks.fromFile(file.toPath()); }
            catch (IllegalArgumentException ignored) {}
        }
        throw new AssertionError("No valid installed Commander preset");
    }

    private static CommanderLobby.Cosmetics cosmetics(int index) {
        return switch (index) {
            case 0 -> new CommanderLobby.Cosmetics("Avatar_Basic_JaceBeleren", "CardBack_Default");
            case 1 -> new CommanderLobby.Cosmetics("Avatar_Basic_ChandraNalaar", "CardBack_FixtureGuest");
            default -> new CommanderLobby.Cosmetics("../../invalid", "");
        };
    }

    private static List<CommanderLobby.PlayerInfo> wireInfo(CardDb db, List<CommanderDecks.Choice> choices, String layout,
                                                           int viewer, Map<Integer, String> names) {
        var expected = new ArrayList<CommanderLobby.PlayerInfo>();
        for (int offset = 0; offset < layout.length(); offset++) {
            int index = (offset + viewer) % layout.length();
            char kind = layout.charAt(index);
            if (kind == '-') continue;
            int logicalSeat = (int)layout.substring(0, index + 1).chars().filter(slot -> slot != '-').count();
            String name = index == 0 ? "Host" : kind == 'H' ? "Guest " + (index + 1) : names.get(logicalSeat);
            var vanity = kind == 'A' ? CommanderLobby.Cosmetics.DEFAULT : cosmetics(index);
            var choice = choices.get(index);
            expected.add(new CommanderLobby.PlayerInfo(name, choice.command().keySet().stream()
                    .map(card -> choice.printings().getOrDefault(card, db.grpId(card))).toList(),
                    logicalSeat, kind == 'A', vanity.avatar(), vanity.sleeve()));
        }
        return expected;
    }

    private static void match(CardDb db, List<CommanderDecks.Choice> choices, String layout) throws Exception {
        match(db, choices, layout, null);
    }

    private static CommanderLobbyClient join(CommanderLobby lobby, String invite, String fingerprint, String name,
                                             String directLan) throws IOException {
        return directLan == null ? new CommanderLobbyClient(lobby.port(), invite, fingerprint, name)
                : CommanderLobbyClient.joinLan(directLan, lobby.port(), invite, fingerprint, name);
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static void checkAiProfiles(CommanderLobby lobby) throws ReflectiveOperationException {
        var game = (forge.game.Game) field(field(field(lobby, "match"), "match"), "game");
        var cautious = game.getPlayers().get(1);
        var reckless = game.getPlayers().get(2);
        check(((forge.ai.LobbyPlayerAi) cautious.getLobbyPlayer()).getAiProfile().equals("Cautious"), "Cautious AI profile was not applied");
        check(((forge.ai.LobbyPlayerAi) reckless.getLobbyPlayer()).getAiProfile().equals("Reckless"), "Reckless AI profile was not applied");
        check(!forge.ai.AiProfileUtil.getBoolProperty(cautious, forge.ai.AiProps.PLAY_AGGRO)
                && forge.ai.AiProfileUtil.getBoolProperty(reckless, forge.ai.AiProps.PLAY_AGGRO), "AI profiles did not change aggression");
    }

    private static void match(CardDb db, List<CommanderDecks.Choice> choices, String layout, String directLan) throws Exception {
        match(db, choices, layout, directLan, null);
    }

    private static void match(CardDb db, List<CommanderDecks.Choice> choices, String layout, String directLan, String coordinator) throws Exception {
        var guests = new ArrayList<CommanderLobbyClient>();
        var natives = new ArrayList<WireView>();
        int lobbyPort;
        int gamePort;
        var transport = coordinator != null ? CommanderTransport.relayListener() :
                directLan == null ? CommanderTransport.localListener() : CommanderTransport.lanListener(directLan);
        try (var lobby = new CommanderLobby(db, FP, "Host", 0, 0, Duration.ofSeconds(120), transport);
             var relay = new RelayFixture(coordinator, lobby, layout)) {
            lobbyPort = lobby.port();
            if (coordinator != null && layout.equals("HHHH")) relay.assertAdmission();
            lobby.setDeck(1, choices.get(0));
            lobby.setHostCosmetics(cosmetics(0));
            for (int i = 1; i < layout.length(); i++) {
                final int slot = i + 1;
                char kind = layout.charAt(i);
                if (kind == '-') continue;
                if (coordinator == null) lobby.configure(slot, kind == 'A' ? CommanderLobby.Kind.AI : CommanderLobby.Kind.Human);
                if (kind == 'A') lobby.setDeck(slot, choices.get(i));
                else {
                    String invite = lobby.invite(slot);
                    if (coordinator != null) {
                        var guest = relay.client(slot, "Guest " + slot);
                        guests.add(guest);
                        check(guest.deck(choices.get(i), cosmetics(i)).rows().get(0).deck().equals("Valid"), "host deck metadata leaked through relay");
                        guest.ready(true);
                        continue;
                    }
                    invalid(() -> join(lobby, invite, "fixture-card-database:different-core", "Bad", directLan),
                            "Arena build differs");
                    invalid(() -> join(lobby, invite, "different-card-database:fixture-arena-core", "Bad", directLan),
                            "generated card database differs");
                    if (directLan != null) {
                        check(invite.length() == 45, "unexpected Direct LAN invitation length");
                        String legacy = lobby.legacyInvite(slot);
                        var compact = CommanderTransport.decodeInvitation(invite);
                        var full = CommanderTransport.decodeInvitation(legacy);
                        check(compact.credential().equals(full.credential()) && full.pin().startsWith(compact.pin()),
                                "the compatibility invite does not describe the same seat and room");
                        invalid(() -> join(lobby, legacy, "fixture-card-database:different-core", "Older guest", directLan),
                                "Arena build differs");
                        String badPin = legacy.substring(0, legacy.length() - 1) + (legacy.endsWith("0") ? "1" : "0");
                        try (var wrong = join(lobby, badPin, FP, "Wrong certificate", directLan)) {
                            throw new AssertionError("A wrong LAN certificate was accepted");
                        } catch (IOException expected) {
                            check(expected.getMessage().contains("TLS check failed"), "Expected certificate rejection before admission");
                        }
                        invalid(() -> join(lobby, invite.replaceFirst("^[2-4]", "4"), FP, "Wrong seat", directLan),
                                "admission rejected");
                    }
                    var guest = join(lobby, invite, FP, "Guest " + slot, directLan);
                    guests.add(guest);
                    invalid(() -> join(lobby, invite, FP, "Duplicate", directLan), "admission rejected");
                    invalid(() -> guest.ready(true), "Select a valid");
                    var deck = new JsonObject();
                    deck.addProperty("slot", 1);
                    deck.addProperty("action", "deck");
                    deck.add("deck", CommanderLobby.JSON.toJsonTree(choices.get(i)));
                    deck.add("cosmetics", CommanderLobby.JSON.toJsonTree(cosmetics(i)));
                    guest.send(deck);
                    var pacing = new JsonObject();
                    pacing.addProperty("action", "pacing");
                    pacing.addProperty("speed", "Relaxed");
                    invalid(() -> guest.send(pacing), "Unsupported lobby action");
                    var profile = new JsonObject();
                    profile.addProperty("action", "aiProfile");
                    profile.addProperty("slot", 3);
                    profile.addProperty("profile", "Reckless");
                    invalid(() -> guest.send(profile), "Unsupported lobby action");
                    check(guest.view().aiPacing() == lobby.view(1).aiPacing(), "Guest changed host pacing");
                    check(lobby.view(1).rows().get(0).deck().startsWith(choices.get(0).name()), "guest edited host deck");
                    check(guest.view().rows().get(0).deck().equals("Valid"), "host deck metadata leaked");
                    guest.ready(true);
                }
            }
            if (layout.equals("HAAA")) {
                invalid(() -> lobby.setAiProfile(1, "Cautious"), "Choose an AI slot");
                invalid(() -> lobby.setAiProfile(2, "Unsupported"), "installed AI profile");
                lobby.setAiProfile(2, "Cautious");
                lobby.setAiProfile(3, "Reckless");
                lobby.setAiProfile(4, "Hard");
                lobby.setAiProfile(4, "");
                var rows = lobby.view(1).rows();
                check("Cautious".equals(rows.get(1).aiProfile()) && "Reckless".equals(rows.get(2).aiProfile())
                        && rows.get(3).aiProfile() == null, "Lobby did not retain independent AI profiles");
            }
            check(lobby.view(1).blocker() == null, "valid lobby cannot start");
            lobby.start();
            gamePort = lobby.gamePort();
            invalid(() -> lobby.configure(2, CommanderLobby.Kind.Empty), "frozen");
            invalid(() -> lobby.setDeck(1, choices.get(3)), "frozen");
            invalid(() -> lobby.setHostCosmetics(cosmetics(1)), "frozen");
            invalid(() -> lobby.setAiPacing(forge.mtga.forge.AiPacing.Relaxed), "frozen");
            invalid(() -> lobby.setAiProfile(2, "Default"), "frozen");
            var hostPlayers = lobby.view(1).launch().players();
            var names = new HashMap<Integer, String>();
            var unique = new java.util.HashSet<String>();
            for (var player : hostPlayers) {
                check(unique.add(player.name()), "duplicate player display name");
                if (player.ai()) check(player.name().contains("Bot"), "AI seat was not named by the host");
                names.put(player.logicalSeat(), player.name());
            }
            check(hostPlayers.equals(wireInfo(db, choices, layout, 0, names)), "host projection");
            natives.add(new WireView(lobby.endpoint(), lobby.gamePort(), lobby.view(1).launch()));
            for (var guest : guests) {
                var launch = guest.status().launch();
                check(launch.players().equals(wireInfo(db, choices, layout, guest.slot - 1, names)), "guest projection");
                check(!launch.invite().equals(lobby.view(1).launch().invite()), "game invitation leaked across slots");
                invalid(() -> guest.ready(false), "frozen");
                invalid(() -> guest.deck(choices.get(0), cosmetics(0)), "frozen");
                natives.add(new WireView(guest.endpoint(), coordinator == null ? lobby.gamePort() : relay.guest(guest.slot).gamePort(), launch));
            }
            for (int index = 0; index < natives.size(); index++) {
                var wire = natives.get(index);
                check(wire.next(GREMessageType.GREMessageType_ConnectResp).getSystemSeatIdsList().equals(List.of(1)), "local seat");
                var state = wire.next(GREMessageType.GREMessageType_GameStateMessage).getGameStateMessage();
                check(state.getPlayersCount() == layout.chars().filter(c -> c != '-').count(), "wrong number of Forge players");
                check(state.getPlayersList().stream().allMatch(player -> player.getLifeTotal() == 40), "starting life");
                if (layout.equals("HAAA")) checkAiProfiles(lobby);
                var zones = new HashMap<Integer, ZoneInfo>();
                for (var zone : state.getZonesList()) zones.put(zone.getZoneId(), zone);
                var choice = choices.get(index == 0 ? 0 : guests.get(index - 1).slot - 1);
                int ownHand = 0;
                for (var object : state.getGameObjectsList()) {
                    ZoneInfo zone = zones.get(object.getZoneId());
                    if (zone == null) continue;
                    if (zone.getType() == ZoneType.ZoneType_Library
                            || zone.getType() == ZoneType.ZoneType_Hand && zone.getOwnerSeatId() != 1)
                        check(object.getGrpId() == 0, "hidden opening card leaked");
                    if (zone.getType() == ZoneType.ZoneType_Hand && zone.getOwnerSeatId() == 1 && object.getGrpId() != 0) {
                        ownHand++;
                        String card = db.name(object.getGrpId());
                        check(object.getGrpId() == choice.printings().getOrDefault(card, object.getGrpId()),
                                "opening hand did not use the chosen printing for " + card);
                    }
                }
                check(ownHand == 7, "own opening hand not visible");
                var prompt = wire.next(MULLIGAN);
                if (index == 1 && coordinator != null && layout.equals("HHAA")) {
                    var firstGuest = guests.get(0);
                    var launch = firstGuest.status().launch();
                    check(launch.players().equals(wireInfo(db, choices, layout, firstGuest.slot - 1, names)),
                            "roster changed before reconnect");
                    relay.dropAttachment(firstGuest.slot);
                    wire.close();
                    wire = relay.resume(firstGuest, launch);
                    natives.set(index, wire);
                    wire.next(GREMessageType.GREMessageType_ConnectResp);
                    var full = wire.next(GREMessageType.GREMessageType_GameStateMessage).getGameStateMessage();
                    check(full.getType() == GameStateType.GameStateType_Full && full.getPlayersCount() == state.getPlayersCount(),
                            "reconnected guest did not receive full state with same roster");
                    var restored = wire.next(MULLIGAN);
                    check(restored.getGameStateId() > prompt.getGameStateId(), "opening request was not refreshed");
                    prompt = restored;
                    System.out.println("RELAY GUEST SOCKET RECONNECT RESTORED MULLIGAN OK");
                }
                wire.send(ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_MulliganResp)
                        .setRespId(prompt.getMsgId()).setGameStateId(prompt.getGameStateId())
                        .setMulliganResp(MulliganResp.newBuilder().setDecision(MulliganOption.MulliganOption_AcceptHand)).build());
            }
            var priority = new java.util.concurrent.CompletableFuture<GREToClientMessage>();
            for (var wire : natives) PrivateMatchHost.daemon("lobby-fixture-priority", () -> {
                try { priority.complete(wire.next(ACTIONS)); }
                catch (Exception | AssertionError ignored) { /* Another human may receive the first priority. */ }
            });
            var action = priority.get(20, java.util.concurrent.TimeUnit.SECONDS);
            check(action.getActionsAvailableReq().getActionsCount() > 0, "no playable priority");
            System.out.println("COMMANDER LOBBY " + layout + (coordinator != null ? " RELAY TLS" : directLan == null ? "" : " DIRECT LAN TLS") + " OK");
            if (relay.host != null) System.out.println("Relay bytes through first playable priority, host " + relay.host.sentBytes()
                    + ", guests " + relay.guests.values().stream().mapToLong(CommanderRelay::sentBytes).sum());
        } finally {
            for (var wire : natives) wire.close();
            for (var guest : guests) guest.close();
        }
        String address = transport.address().getHostAddress();
        closed(address, lobbyPort);
        closed(address, gamePort);
    }

    private static final class RelayFixture implements AutoCloseable {
        CommanderRelay host;
        final Map<Integer, CommanderRelay> guests = new LinkedHashMap<>();
        final Map<Integer, CommanderRelay.Invite> invitations = new LinkedHashMap<>();
        final Map<Integer, TableLink.Seated> tickets = new LinkedHashMap<>();

        RelayFixture(String coordinator, CommanderLobby lobby, String layout) throws Exception {
            if (coordinator == null) return;
            if (!URI.create(coordinator).getHost().equals("127.0.0.1"))
                throw new IllegalArgumentException("Run this fixture against a disposable loopback Worker.");
            var invited = new LinkedHashMap<Integer, String>();
            String code = CommanderRelay.roomCode((int) layout.chars().filter(slot -> slot == 'H').count());
            for (int i = 1; i < layout.length(); i++) {
                if (layout.charAt(i) == '-') continue;
                int slot = i + 1;
                boolean human = layout.charAt(i) == 'H';
                lobby.configure(slot, human ? CommanderLobby.Kind.Human : CommanderLobby.Kind.AI);
                if (human) {
                    invited.put(slot, lobby.invite(slot));
                    invitations.put(slot, CommanderRelay.invitation(code, FP, lobby.invite(slot)));
                }
            }
            var started = Instant.now();
            var first = new CompletableFuture<Integer>();
            try {
                var owner = CommanderRelay.queue(coordinator, CommanderRelay.invitation(code, FP, ""), true, first::complete);
                check(first.get(10, TimeUnit.SECONDS) == 1, "Host did not enter the private queue first");
                var waiting = new LinkedHashMap<Integer, TableLink.Ticket>();
                // Order guests differently from lobby slots, so relay slots cannot accidentally supply game identities.
                for (int slot : invited.keySet().stream().sorted(java.util.Comparator.reverseOrder()).toList()) {
                    var invitation = invitations.get(slot);
                    check(CommanderRelay.Invite.parse(invitation.encode(), FP).equals(invitation), "Internet invite round trip");
                    waiting.put(slot, CommanderRelay.queue(coordinator, invitation, false, count -> {}));
                }
                host = CommanderRelay.host(owner.result().get(15, TimeUnit.SECONDS), invited, lobby.port(), lobby::gamePort, started);
                lobby.relay(host);
                host.startHost();
                for (var entry : waiting.entrySet()) {
                    var ticket = entry.getValue().result().get(15, TimeUnit.SECONDS);
                    tickets.put(entry.getKey(), ticket);
                    guests.put(entry.getKey(), CommanderRelay.guest(ticket, invitations.get(entry.getKey()), started));
                }
            } catch (Exception | AssertionError failure) {
                close();
                throw failure;
            }
        }

        CommanderRelay guest(int slot) { return guests.get(slot); }

        CommanderLobbyClient client(int slot, String name) throws IOException {
            var key = CommanderTransport.decodeInvitation(invitations.get(slot).direct());
            return new CommanderLobbyClient(CommanderTransport.relayEndpoint(key.pin()), guest(slot).lobbyPort(),
                    key.credential(), FP, name);
        }

        void assertAdmission() throws Exception {
            var two = CommanderTransport.decodeInvitation(invitations.get(2).direct());
            var three = CommanderTransport.decodeInvitation(invitations.get(3).direct());
            invalid(() -> CommanderRelay.Invite.parse(invitations.get(2).encode(), "incompatible"), "same Commander protocol build");
            String previousBuild = System.getProperty("mtga.commanderBuild");
            try {
                System.setProperty("mtga.commanderBuild", "fixture-incompatible-build");
                invalid(() -> CommanderRelay.Invite.parse(invitations.get(2).encode(), FP), "same Commander protocol build");
            } finally {
                if (previousBuild == null) System.clearProperty("mtga.commanderBuild");
                else System.setProperty("mtga.commanderBuild", previousBuild);
            }
            invalid(() -> new CommanderLobbyClient(CommanderTransport.relayEndpoint(two.pin()), guest(2).lobbyPort(),
                    three.credential(), FP, "Wrong relay seat"), "assigned to another seat");
            try (var duplicate = CommanderRelay.guest(tickets.get(3), invitations.get(3), Instant.now())) {
                throw new AssertionError("Duplicate relay socket accepted");
            } catch (IOException expected) {
                check(expected.getMessage().contains("attach"), "unexpected duplicate rejection");
            }
            try (var ignored = CommanderTransport.relayEndpoint("00".repeat(16)).connect(guest(4).lobbyPort(), 5000)) {
                throw new AssertionError("Wrong host certificate accepted");
            } catch (IOException expected) {
                check(expected.getMessage().contains("TLS check failed"), "Wrong certificate test did not reach TLS");
            }
            System.out.println("RELAY WRONG PIN, BUILD, DUPLICATE AND CROSS-SEAT ADMISSION REJECTED");
        }

        void dropAttachment(int slot) throws Exception {
            var field = CommanderRelay.class.getDeclaredField("link");
            field.setAccessible(true);
            ((TableLink) field.get(guest(slot))).closeBytes();
        }

        WireView resume(CommanderLobbyClient client, CommanderLobby.Launch launch) throws Exception {
            long until = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            do {
                try { return new WireView(client.endpoint(), guest(client.slot).gamePort(), launch); }
                catch (IOException | AssertionError pendingClose) { Thread.sleep(150); }
            } while (System.nanoTime() < until);
            throw new AssertionError("The guest did not reattach to its existing relay seat");
        }

        @Override public void close() {
            if (host != null) host.close();
            guests.values().forEach(CommanderRelay::close);
        }
    }

    private static void closed(String address, int port) throws Exception {
        try (var socket = new Socket(address, port)) {
            throw new AssertionError("A completed lobby left its listener open");
        } catch (java.net.ConnectException expected) {
            // Closing a room retires both listeners before the next match.
        }
    }

    private static void artListener(CardDb db) throws Exception {
        int port;
        try (var art = new ArtServer(db, 0)) {
            art.start();
            port = art.localPort();
            check(port > 0, "Commander art listener did not bind");
            var request = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/art/unknown")
                    .toURL().openConnection();
            try {
                request.setConnectTimeout(2000);
                request.setReadTimeout(2000);
                check(request.getResponseCode() == 404, "Commander art listener did not handle the request");
            } finally {
                request.disconnect();
            }
        }
        closed("127.0.0.1", port);
    }

    private static void pregame(CardDb db, CommanderDecks.Choice deck) throws Exception {
        try (var lobby = new CommanderLobby(db, FP, "Host", 0, 0, Duration.ofSeconds(120))) {
            invalid(lobby::start, "at least two");
            lobby.configure(3, CommanderLobby.Kind.Human);
            invalid(lobby::start, "valid Commander deck");
            lobby.setDeck(1, deck);
            invalid(lobby::start, "waiting for a guest");
            var invite = lobby.invite(3);
            try (var guest = new CommanderLobbyClient(lobby.port(), invite, FP, "Ready guest")) {
                guest.deck(deck);
                invalid(lobby::start, "not ready");
                guest.ready(true);
                lobby.configure(3, CommanderLobby.Kind.Human);
                invalid(guest::status, "admission rejected");
            } catch (java.io.IOException expected) {
                // Removing the guest closes the old socket.
            }
            invalid(() -> new CommanderLobbyClient(lobby.port(), invite, FP, "Revoked"), "admission rejected");
            try (var guest = new CommanderLobbyClient(lobby.port(), lobby.invite(3), FP, "Leaving guest")) {
                guest.deck(deck);
                guest.ready(true);
            }
            long until = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (lobby.view(1).rows().get(2).connected() && System.nanoTime() < until) Thread.sleep(10);
            invalid(lobby::start, "waiting for a guest");
            check(lobby.view(1).rows().get(2).deck().equals("Missing"), "disconnected guest deck retained");
        }
    }

    static final class WireView implements AutoCloseable {
        private final PeerLink link;
        private final ArrayDeque<GREToClientMessage> messages = new ArrayDeque<>();

        WireView(CommanderTransport.Endpoint endpoint, int port, CommanderLobby.Launch launch) throws Exception {
            this(endpoint, port, launch, FP);
        }

        WireView(CommanderTransport.Endpoint endpoint, int port, CommanderLobby.Launch launch, String fingerprint) throws Exception {
            link = new PeerLink(endpoint.connect(port, 5000));
            link.setReadTimeout(8000);
            try {
                var hello = new JsonObject();
                hello.addProperty("v", PrivateMatchHost.VERSION);
                hello.addProperty("fp", fingerprint);
                hello.addProperty("seat", launch.seat());
                hello.addProperty("invite", launch.invite());
                link.sendText(PeerLink.HELLO, hello.toString());
                check(link.read().type() == PeerLink.HELLO_OK, "game attachment rejected");
                var connect = ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_ConnectReq);
                connect.getConnectReqBuilder().getDefaultSettingsBuilder().addStops(Stop.newBuilder()
                        .setStopType(StopType.StopType_PrecombatMainPhase).setAppliesTo(SettingScope.SettingScope_Team)
                        .setStatus(SettingStatus.SettingStatus_Set));
                link.send(PeerLink.CONNECT, connect.build().toByteArray());
            } catch (Exception | AssertionError failure) {
                link.close();
                throw failure;
            }
        }

        GREToClientMessage next(GREMessageType type) throws Exception {
            long until = System.nanoTime() + Duration.ofSeconds(18).toNanos();
            while (System.nanoTime() < until) {
                if (messages.isEmpty()) {
                    var frame = link.read();
                    if (frame == null) break;
                    if (frame.type() == PeerLink.TO_GUEST) messages.addAll(MatchServiceToClientMessage.parseFrom(frame.body())
                            .getGreToClientEvent().getGreToClientMessagesList());
                } else {
                    var message = messages.remove();
                    if (message.getType() == type) return message;
                }
            }
            throw new AssertionError("Missing " + type);
        }

        void send(ClientToGREMessage msg) throws Exception { link.send(PeerLink.MSG, msg.toByteArray()); }
        @Override public void close() { link.close(); }
    }

    public static void main(String[] args) throws Exception {
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        var db = new CardDb(CardDb.findDatabase(new File(args[1])));
        artListener(db);
        var decks = new CommanderDecks(db);
        var plains = imported(decks, "Private deck one", "Isamaru, Hound of Konda", "Plains");
        String yargle = "Yargle, Glutton of Urborg";
        var swamp = decks.fromArena("Commander\n1 " + yargle + " (DAR) 113\nDeck\n99 Swamp (DMU) 268");
        var red = imported(decks, "Private deck three", "Krenko, Mob Boss", "Mountain");
        var preset = preset(decks);
        invalid(() -> imported(decks, "Invalid commander", "Plains", "Plains"), "illegal commander");
        invalid(() -> decks.validate(new CommanderDecks.Choice("Missing", Map.of("Not a card", 99),
                plains.command(), Map.of(), null)), "does not recognize");
        invalid(() -> decks.validate(new CommanderDecks.Choice("Short deck", Map.of("Plains", 98),
                plains.command(), Map.of(), null)), "at least");
        var partners = decks.validate(new CommanderDecks.Choice("Partner deck", Map.of("Island", 98),
                Map.of("Thrasios, Triton Hero", 1, "Tymna the Weaver", 1), Map.of(), null));
        check(partners.seat("Partners").commanders().size() == 2, "partner commanders collapsed");
        var saved = new JsonObject();
        saved.add("Summary", CommanderLobby.JSON.fromJson("{\"Name\":\"Saved deck\"}", JsonObject.class));
        int selectedPlains = db.printingId("Plains", "DMU", "262");
        check(selectedPlains > 0 && selectedPlains != db.grpId("Plains"), "need a non-default Plains printing");
        check(swamp.printings().containsKey("Swamp"), "need a recognized Swamp printing for guest submission");
        int selectedYargle = db.printingId(yargle, "DAR", "113");
        check(selectedYargle > 0 && selectedYargle != db.grpId(yargle)
                && swamp.printings().getOrDefault(yargle, 0) == selectedYargle, "need a non-default commander printing");
        saved.add("Deck", CommanderLobby.JSON.fromJson("{\"MainDeck\":[{\"cardId\":" + selectedPlains
                + ",\"quantity\":52},{\"cardId\":" + db.grpId("Plains")
                + ",\"quantity\":47}],\"CommandZone\":[{\"cardId\":" + db.grpId("Isamaru, Hound of Konda")
                + ",\"quantity\":1}]}", JsonObject.class));
        var savedChoice = decks.fromSaved(saved);
        check(savedChoice.command().equals(plains.command()) && savedChoice.main().equals(plains.main()), "native saved deck format");
        check(savedChoice.seat("Host").overrides().get("Plains") == selectedPlains, "first saved printing lost");
        var badChoice = new CommanderDecks.Choice("Untrusted printings", plains.main(), plains.command(),
                Map.of(), null, Map.of("Plains", db.grpId("Swamp"), "Island", db.grpId("Island")));
        check(decks.validate(badChoice).printings().isEmpty(), "mismatched or unrelated printing accepted");
        var oldJson = CommanderLobby.JSON.toJsonTree(plains).getAsJsonObject();
        oldJson.remove("printings");
        check(decks.validate(CommanderLobby.JSON.fromJson(oldJson, CommanderDecks.Choice.class)).printings().isEmpty(),
                "legacy guest deck did not retain default printing behavior");
        Path deckDirectory = Files.createTempDirectory("commander-collection-");
        var collection = new forge.mtga.fd.DeckStore(deckDirectory.toFile());
        String originalId = "098c96e9-bfaa-4cfe-a125-b907f216b966";
        String normalId = "217d44ed-826a-4914-8e18-a3d442b4835e";
        try {
            var summary = saved.getAsJsonObject("Summary");
            var stored = saved.getAsJsonObject("Deck");
            collection.put(originalId, summary, stored);
            collection.put(normalId, summary, new JsonObject());
            var unrelated = collection.get(normalId);
            summary.addProperty("Name", "Edited deck");
            collection.put(originalId, summary, stored);
            check(decks.fromSaved(collection.get(originalId)).name().equals("Edited deck"), "saved deck reread after edit");
            check(collection.get(normalId).equals(unrelated) && !decks.hasCommander(unrelated), "unrelated decks preserved");
        } finally {
            collection.delete(originalId);
            collection.delete(normalId);
            Files.delete(deckDirectory);
        }
        var arena = decks.fromArena("Commander\n1 Isamaru, Hound of Konda (CHK) 19\n\nDeck\n52 Plains (DMU) 262\n47 Plains");
        check(arena.main().equals(plains.main()) && arena.command().equals(plains.command()), "Arena sections and printing hints");
        check(arena.printings().equals(Map.of("Plains", selectedPlains)), "exact Arena printing or fallback incorrect");
        var forgeImport = decks.fromText("[metadata]\nName=Printed lands\n[Commander]\n1 Isamaru, Hound of Konda\n[Main]\n99 Plains|DMU|[262]");
        check(forgeImport.printings().getOrDefault("Plains", 0) == selectedPlains, "explicit Forge printing lost");
        check(decks.fromArena("Commander\n1 Thrasios, Triton Hero\n1 Tymna the Weaver\nDeck\n98 Island")
                .command().equals(partners.command()), "Arena partner commanders");
        invalid(() -> decks.fromArena("Commander\n1 Isamaru, Hound of Konda\nDeck\n99 Not a card"), "does not recognize");
        invalid(() -> decks.fromArena("Commander\n1 Isamaru, Hound of Konda\nDeck\n59 Plains"), "at least");
        invalid(() -> decks.fromArena("Commander\n1 Isamaru, Hound of Konda\nDeck\n99 Swamp"), "color");
        invalid(() -> CommanderDecks.randomPresets(List.of(), List.of(), 1, new java.util.Random(93)), "No compatible");
        var alias = new CommanderDecks.Choice("Renamed copy", plains.main(), plains.command(), plains.side(), plains.companion());
        var shuffled = CommanderDecks.randomPresets(List.of(plains, alias, swamp, red), List.of(),
                3, new java.util.Random(93));
        check(shuffled.stream().map(CommanderDecks.Choice::command).distinct().count() == 3, "duplicate random deck with alternatives");
        check(CommanderDecks.randomPresets(List.of(plains), List.of(), 3, new java.util.Random(93))
                .equals(List.of(plains, plains, plains)), "small random pool");
        try (var lobby = new CommanderLobby(db, FP, "Host", 0, 0, Duration.ofSeconds(120))) {
            lobby.setDeck(1, arena);
            invalid(() -> lobby.setRandomDeck(1), "AI slot");
            for (int slot = 2; slot <= 4; slot++) {
                lobby.configure(slot, CommanderLobby.Kind.AI);
                lobby.setRandomDeck(slot);
                check(lobby.view(1).rows().get(slot - 1).deck().equals("Random Commander Deck"), "random deck leaked before launch");
            }
            lobby.start();
            check(lobby.view(1).launch().players().stream().allMatch(player -> !player.commanders().isEmpty()), "random commander missing");
            invalid(() -> lobby.setRandomDeck(2), "frozen");
        }
        System.out.println("DECK SOURCES AND RANDOM AI FIXTURE OK");
        var localDoor = new MatchDoorServer(0, () -> null);
        try {
            localDoor.start();
            check(localDoor.localPort() > 0, "native proxy did not receive a loopback port");
        } finally { localDoor.stop(); }
        pregame(db, plains);
        for (String layout : List.of("HA--", "HAAA", "HHAA", "H-HA", "HHHA", "HHHH"))
            match(db, List.of(savedChoice, swamp, red, preset), layout);
        if (args.length > 2 && args[2].startsWith("ws://")) {
            for (String layout : List.of("HHAA", "H-HA", "HHHA", "HHHH"))
                match(db, List.of(plains, swamp, red, preset), layout, null, args[2]);
        } else if (args.length > 2) {
            var address = args[2].equals("auto") ? NetworkInterface.networkInterfaces()
                    .flatMap(NetworkInterface::inetAddresses)
                    .filter(ip -> ip instanceof Inet4Address && ip.isSiteLocalAddress())
                    .findFirst().orElseThrow(() -> new AssertionError("No private IPv4 interface found")).getHostAddress() : args[2];
            invalid(() -> CommanderTransport.lanEndpoint("0.0.0.0", "0".repeat(64)), "private IPv4");
            match(db, List.of(plains, swamp, red, preset), "HHAA", address);
        }
        System.out.println("COMMANDER LOBBY FIXTURE OK");
    }
}
