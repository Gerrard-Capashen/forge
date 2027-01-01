package forge.mtga.peer;

import com.wizards.mtga.gre.*;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.mtga.draft.TableLink;
import forge.mtga.forge.CardDb;
import forge.mtga.forge.HeadlessGui;

import java.io.File;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** One coordinator-backed room and one accepted gameplay action through a loopback Worker. */
public final class CommanderRelaySmoke {
    private static void require(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !args[2].matches("ws://127\\.0\\.0\\.1:[0-9]+"))
            throw new IllegalArgumentException("Pass Forge data directory, prepared client and a loopback Worker origin");
        String coordinator = args[2];
        File client = new File(args[1]);
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        File database = CardDb.findDatabase(client);
        var state = CommanderLobby.JSON.fromJson(java.nio.file.Files.readString(client.toPath().resolve("forge-patch/state.json"))
                .replaceFirst("^\uFEFF", ""), com.google.gson.JsonObject.class);
        String core = CommanderLobby.JSON.fromJson(state.get("fingerprint").getAsString(), com.google.gson.JsonObject.class)
                .get("coreSha256").getAsString().toLowerCase(java.util.Locale.ROOT);
        String fingerprint = PeerGuest.fingerprint(database) + ":" + core;
        CardDb db = new CardDb(database);
        var choices = new CommanderDecks(db);
        var hostDeck = choices.fromArena("Commander\n1 Isamaru, Hound of Konda\nDeck\n99 Plains");
        var guestDeck = choices.fromArena("Commander\n1 Krenko, Mob Boss\nDeck\n99 Mountain");
        var transport = CommanderTransport.relayListener();
        try (var lobby = new CommanderLobby(db, fingerprint, "Commander smoke host", 0, 0, Duration.ofSeconds(120), transport)) {
            lobby.configure(2, CommanderLobby.Kind.Human);
            lobby.setDeck(1, hostDeck);
            String code = CommanderRelay.roomCode();
            var invite = CommanderRelay.invitation(code, fingerprint, lobby.invite(2));
            require(CommanderRelay.Invite.parse(invite.encode(), fingerprint).equals(invite), "Commander invitation was not accepted locally");
            Instant started = Instant.now();
            var admitted = new CompletableFuture<Integer>();
            TableLink.Ticket owner = CommanderRelay.queue(coordinator, CommanderRelay.invitation(code, fingerprint, ""), true, admitted::complete);
            try {
                require(admitted.get(20, TimeUnit.SECONDS) == 1, "Host was not first to gather");
                TableLink.Ticket peer = CommanderRelay.queue(coordinator, invite, false, ignored -> {});
                try (var host = CommanderRelay.host(owner.result().get(190, TimeUnit.SECONDS), Map.of(2, invite.direct()), lobby.port(), lobby::gamePort, started);
                     var guest = CommanderRelay.guest(peer.result().get(20, TimeUnit.SECONDS), invite, started)) {
                    lobby.relay(host);
                    host.startHost();
                    var pin = CommanderTransport.decodeInvitation(invite.direct());
                    var remote = CommanderTransport.relayEndpoint(pin.pin());
                    try (var guestLobby = new CommanderLobbyClient(remote, guest.lobbyPort(), pin.credential(), fingerprint, "Commander smoke guest")) {
                        guestLobby.deck(guestDeck);
                        guestLobby.ready(true);
                        lobby.start();
                        var hostLaunch = lobby.view(1).launch();
                        var guestLaunch = guestLobby.status().launch();
                        try (var a = new CommanderLobbyFixture.WireView(lobby.endpoint(), lobby.gamePort(), hostLaunch, fingerprint);
                             var b = new CommanderLobbyFixture.WireView(guestLobby.endpoint(), guest.gamePort(), guestLaunch, fingerprint)) {
                            for (var view : List.of(a, b)) {
                                var connect = view.next(GREMessageType.GREMessageType_ConnectResp);
                                require(connect.getSystemSeatIdsList().equals(List.of(1)), "Missing the local seat projection");
                                var opening = view.next(GREMessageType.GREMessageType_MulliganReq);
                                view.send(ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_MulliganResp)
                                        .setRespId(opening.getMsgId()).setGameStateId(opening.getGameStateId())
                                        .setMulliganResp(MulliganResp.newBuilder().setDecision(MulliganOption.MulliganOption_AcceptHand)).build());
                            }
                            var played = new CompletableFuture<Boolean>();
                            for (var view : List.of(a, b)) PrivateMatchHost.daemon("commander-relay-priority", () -> {
                                try {
                                    var actions = view.next(GREMessageType.GREMessageType_ActionsAvailableReq);
                                    var land = actions.getActionsAvailableReq().getActionsList().stream()
                                            .filter(action -> action.getActionType() == ActionType.ActionType_Play).findFirst().orElseThrow();
                                    view.send(ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_PerformActionResp)
                                            .setRespId(actions.getMsgId()).setGameStateId(actions.getGameStateId())
                                            .setPerformActionResp(PerformActionResp.newBuilder().addActions(land)).build());
                                    var after = view.next(GREMessageType.GREMessageType_ActionsAvailableReq);
                                    require(after.getActionsAvailableReq().getActionsList().stream().noneMatch(action -> action.getActionType() == ActionType.ActionType_Play),
                                            "The land play did not spend the available land play");
                                    played.complete(true);
                                } catch (Exception | AssertionError ignored) { /* Only one human receives the first main-phase priority. */ }
                            });
                            require(played.get(22, TimeUnit.SECONDS), "The authoritative server did not confirm a legal land play");
                        }
                    }
                    System.out.println("LOCAL COMMANDER TLS ROOM OK: both players kept, Forge accepted a land play");
                } finally { peer.cancel(); }
            } finally { owner.cancel(); }
        }
    }
}
