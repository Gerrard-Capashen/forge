package forge.mtga.forge;

import com.google.gson.JsonObject;
import com.wizards.mtga.gre.*;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.mtga.net.MatchSession;
import forge.mtga.peer.PeerLink;
import forge.mtga.peer.PrivateMatchGuest;
import forge.mtga.peer.PrivateMatchHost;

import java.io.File;
import java.net.Socket;
import java.time.Duration;
import java.util.HashMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public final class HostedLifecycleFixture {
    private static final GREMessageType MULLIGAN = GREMessageType.GREMessageType_MulliganReq;
    private static final GREMessageType ACTIONS = GREMessageType.GREMessageType_ActionsAvailableReq;
    static final ClientToGREMessage CONNECT = connect();

    private static ClientToGREMessage connect() {
        var message = ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_ConnectReq);
        message.getConnectReqBuilder().getDefaultSettingsBuilder().addStops(Stop.newBuilder()
                .setStopType(StopType.StopType_PrecombatMainPhase).setAppliesTo(SettingScope.SettingScope_Team)
                .setStatus(SettingStatus.SettingStatus_Set));
        return message.build();
    }

    static final class View extends MatchSession {
        final BlockingQueue<GREToClientMessage> messages = new LinkedBlockingQueue<>();
        final BlockingQueue<MatchGameRoomStateChangedEvent> results = new LinkedBlockingQueue<>();
        @Override public void send(MatchServiceToClientMessage.Builder message, int requestId) {
            try {
                var packet = MatchServiceToClientMessage.parseFrom(message.build().toByteArray());
                messages.addAll(packet.getGreToClientEvent().getGreToClientMessagesList());
                if (packet.hasMatchGameRoomStateChangedEvent()) results.add(packet.getMatchGameRoomStateChangedEvent());
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }
        @Override public void close() { }
        GREToClientMessage next(GREMessageType type) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (System.nanoTime() < deadline) {
                GREToClientMessage message = messages.poll(100, TimeUnit.MILLISECONDS);
                if (message != null && message.getType() == type) return message;
            }
            throw new AssertionError("Missing " + type);
        }
    }

    private static void concedeBeforePriority(CardDb db) throws Exception {
        var room = ForgeMatch.multiplayer(db, "solo-concession-before-priority", roster("HAAA"));
        room.setFirstSeat(0);
        var timer = new ScheduledThreadPoolExecutor(1);
        var view = new View();
        try {
            var seat = new HostedSeat(room.humanController(1), timer, Duration.ofSeconds(120), System::nanoTime);
            check(seat.attach(view, CONNECT), "solo concession attach");
            view.next(GREMessageType.GREMessageType_ConnectResp);
            snapshot(view);
            var mulligan = view.next(MULLIGAN);
            var game = room.humanController(1).player().getGame();
            var concededOnTurn = new java.util.concurrent.atomic.AtomicInteger();
            game.subscribeToEvents(new Object() {
                @com.google.common.eventbus.Subscribe
                public void on(forge.game.event.GameEventPlayerPriority priority) {
                    if (priority.phase() != forge.game.phase.PhaseType.MAIN1 ||
                            !priority.priority().equals(room.humanController(1).player().getView()) ||
                            !concededOnTurn.compareAndSet(0, game.getPhaseHandler().getTurn())) return;
                    check(seat.receive(view, ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_SetSettingsReq)
                            .setSetSettingsReq(SetSettingsReq.newBuilder().setSettings(SettingsMessage.newBuilder()
                                    .setAutoPassOption(AutoPassOption.AutoPassOption_FullControl))).build()), "solo full control");
                    check(seat.receive(view, ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_ConcedeReq).build()),
                            "concession before priority was rejected");
                    // This is the game thread after PhaseHandler's loss check, at the same event
                    // boundary where the server can apply a freshly queued concession.
                    room.applyConcessions();
                }
            });
            check(seat.receive(view, keep(mulligan)), "solo concession keep");
            boolean advanced = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (System.nanoTime() < deadline) {
                var state = view.next(GREMessageType.GREMessageType_GameStateMessage).getGameStateMessage();
                if (concededOnTurn.get() > 0 && state.hasTurnInfo() &&
                        state.getTurnInfo().getTurnNumber() > concededOnTurn.get() && state.getTurnInfo().getActivePlayer() > 1 &&
                        room.humanController(1).player().hasLost()) {
                    advanced = true;
                    break;
                }
            }
            check(advanced && game.getLostPlayers().size() == 1,
                    "solo concession failed to preserve the AI seats");
        } finally {
            room.stopHostedGame();
            timer.shutdownNow();
        }
        System.out.println("SOLO COMMANDER CONCESSION BEFORE PRIORITY OK");
    }

    private static void spectators(CardDb db) throws Exception {
        var room = ForgeMatch.multiplayer(db, "commander-spectator", roster("HHH-"));
        room.setFirstSeat(0);
        try (var host = new PrivateMatchHost(room, "fixture", 0, 1, Duration.ofSeconds(120))) {
            var views = new View[] {new View(), new View(), new View()};
            var guests = new PrivateMatchGuest[3];
            int hostCommander = 0;
            try {
                for (int i = 0; i < guests.length; i++) {
                    int seat = i + 1;
                    guests[i] = new PrivateMatchGuest(host.port(), seat, host.invite(seat), "fixture");
                    guests[i].onConnect(views[i], CONNECT);
                }
                for (int i = 0; i < guests.length; i++) {
                    views[i].next(GREMessageType.GREMessageType_ConnectResp);
                    var opening = snapshot(views[i]);
                    if (i == 0) {
                        int command = opening.getZonesList().stream().filter(zone -> zone.getType() == ZoneType.ZoneType_Command)
                                .findFirst().orElseThrow().getZoneId();
                        hostCommander = opening.getGameObjectsList().stream()
                                .filter(card -> card.getZoneId() == command && card.getOwnerSeatId() == 1)
                                .findFirst().orElseThrow().getInstanceId();
                    }
                    guests[i].onClientMessage(views[i], keep(views[i].next(MULLIGAN)));
                }
                var hostPrompt = views[0].next(ACTIONS);
                var concede = ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_ConcedeReq).build();
                guests[0].onClientMessage(views[0], concede);
                GameStateMessage eliminated;
                do {
                    eliminated = views[0].next(GREMessageType.GREMessageType_GameStateMessage).getGameStateMessage();
                } while (eliminated.getPlayersList().stream().noneMatch(player -> player.getSystemSeatNumber() == 1 &&
                        player.getStatus() == PlayerStatus.PlayerStatus_PendingLoss));
                check(eliminated.getDiffDeletedInstanceIdsList().contains(hostCommander),
                        "loss sent ahead of departing player's object removals");
                check(!host.isClosed() && !room.humanController(2).player().getGame().isGameOver(), "eliminated host stopped room");
                guests[0].onClientMessage(views[0], answer(hostPrompt, ClientMessageType.ClientMessageType_PerformActionResp)
                        .setPerformActionResp(PerformActionResp.newBuilder().addActions(Action.newBuilder()
                                .setActionType(ActionType.ActionType_Pass))).build());
                guests[0].onClientMessage(views[0], concede);
                var turn = views[1].next(ACTIONS);
                var land = turn.getActionsAvailableReq().getActionsList().stream()
                        .filter(action -> action.getActionType() == ActionType.ActionType_Play).findFirst().orElseThrow();
                guests[1].onClientMessage(views[1], answer(turn, ClientMessageType.ClientMessageType_PerformActionResp)
                        .setPerformActionResp(PerformActionResp.newBuilder().addActions(land)).build());
                GameStateMessage update;
                do {
                    update = views[0].next(GREMessageType.GREMessageType_GameStateMessage).getGameStateMessage();
                } while (update.getGameObjectsList().stream().noneMatch(o -> o.getZoneId() == StateSync.Z_BF &&
                        o.getGrpId() != 0 && o.getControllerSeatId() == 2));
                check(!room.humanController(2).player().hasLost(), "spectator affected active seat");
                guests[2].onClientMessage(views[2], concede);
                int[] winningSeats = {2, 1, 3};
                for (int i = 0; i < views.length; i++) {
                    var intermission = views[i].next(GREMessageType.GREMessageType_IntermissionReq);
                    check(intermission.getIntermissionReq().getResult().getWinningTeamId() == winningSeats[i],
                            "incorrect projected intermission winner");
                    MatchGameRoomStateChangedEvent event;
                    do {
                        event = views[i].results.poll(12, TimeUnit.SECONDS);
                        check(event != null, "room completion missing");
                    } while (event.getGameRoomInfo().getStateType() != MatchGameRoomStateType.MatchGameRoomStateType_MatchCompleted);
                    check(event.getGameRoomInfo().getFinalMatchResult().getResultListList().stream()
                            .anyMatch(result -> result.getScope() == MatchScope.MatchScope_Match
                                    && result.getWinningTeamId() == intermission.getIntermissionReq().getResult().getWinningTeamId()),
                            "room winner differs from intermission");
                }
                check(room.humanController(2).player().getGame().getOutcome().getWinningLobbyPlayer() == room.humanController(2).player().getLobbyPlayer(),
                        "Forge winner after sequential concessions");
            } finally {
                for (var guest : guests) if (guest != null) guest.close();
            }
        }
        System.out.println("HOSTED SPECTATOR OK");
    }

    static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    static ClientToGREMessage.Builder answer(GREToClientMessage question, ClientMessageType type) {
        return ClientToGREMessage.newBuilder().setType(type).setRespId(question.getMsgId()).setGameStateId(question.getGameStateId());
    }

    static ClientToGREMessage keep(GREToClientMessage prompt) {
        return answer(prompt, ClientMessageType.ClientMessageType_MulliganResp)
                .setMulliganResp(MulliganResp.newBuilder().setDecision(MulliganOption.MulliganOption_AcceptHand)).build();
    }

    private static void londonMulligan(CardDb db, String layout, int mulligans, int free) throws Exception {
        var room = ForgeMatch.multiplayer(db, "london-" + layout + "-" + mulligans, roster(layout));
        room.setFirstSeat(0);
        try (var host = new PrivateMatchHost(room, "fixture", 0, 1, Duration.ofSeconds(120));
             var guest = new PrivateMatchGuest(host.port(), 1, host.invite(1), "fixture")) {
            var view = new View();
            guest.onConnect(view, CONNECT);
            view.next(GREMessageType.GREMessageType_ConnectResp);
            check(snapshot(view).getGameInfo().getFreeMulliganCount() == free, "wrong opening free mulligan count");
            for (int count = 0; count <= mulligans; count++) {
                var prompt = view.next(MULLIGAN);
                check(prompt.getMulliganReq().getFreeMulliganCount() == free &&
                        prompt.getMulliganReq().getMulliganCount() == count, "wrong native mulligan label inputs");
                guest.onClientMessage(view, count == mulligans ? keep(prompt)
                        : answer(prompt, ClientMessageType.ClientMessageType_MulliganResp).setMulliganResp(
                                MulliganResp.newBuilder().setDecision(MulliganOption.MulliganOption_Mulligan)).build());
            }
            int bottom = mulligans - free;
            if (bottom > 0) {
                var prompt = view.next(GREMessageType.GREMessageType_GroupReq);
                var group = prompt.getGroupReq();
                check(group.getContext() == GroupingContext.GroupingContext_LondonMulligan &&
                        group.getInstanceIdsCount() == 7, "missing London opening hand selection");
                var keep = group.getGroupSpecs(0);
                var tuck = group.getGroupSpecs(1);
                check(keep.getLowerBound() == 7 - bottom && keep.getUpperBound() == 7 - bottom &&
                        tuck.getLowerBound() == bottom && tuck.getUpperBound() == bottom,
                        "wrong London keep and bottom counts");
                var reply = answer(prompt, ClientMessageType.ClientMessageType_GroupResp);
                var ids = group.getInstanceIdsList();
                reply.getGroupRespBuilder()
                        .addGroups(Group.newBuilder().setZoneType(keep.getZoneType()).setSubZoneType(keep.getSubZoneType())
                                .addAllIds(ids.subList(0, 7 - bottom)))
                        .addGroups(Group.newBuilder().setZoneType(tuck.getZoneType()).setSubZoneType(tuck.getSubZoneType())
                                .addAllIds(ids.subList(7 - bottom, 7)));
                guest.onClientMessage(view, reply.build());
            }
            view.next(ACTIONS); // A mistakenly requested extra tuck would leave Forge waiting here.
        }
    }

    private static void expectStatus(View view, int seat, int expected) throws Exception {
        for (;;) {
            var message = view.next(GREMessageType.GREMessageType_UIMessage);
            var field = message.getUnknownFields().getField(51095).getVarintList();
            if (field.isEmpty()) continue;
            check(message.hasUiMessage() && message.getUiMessage().getSerializedSize() == 0,
                    "decision notification included private payload");
            if (((field.get(0) >> ((seat - 1) * 3)) & 7) == expected) return;
        }
    }

    static GameStateMessage snapshot(View view) throws Exception {
        var gs = view.next(GREMessageType.GREMessageType_GameStateMessage).getGameStateMessage();
        check(gs.getType() == GameStateType.GameStateType_Full, "reattach must start from full state");
        var zones = new HashMap<Integer, ZoneInfo>();
        gs.getZonesList().forEach(zone -> zones.put(zone.getZoneId(), zone));
        for (GameObjectInfo card : gs.getGameObjectsList()) {
            ZoneInfo zone = zones.get(card.getZoneId());
            if (zone.getType() == ZoneType.ZoneType_Library
                    || zone.getType() == ZoneType.ZoneType_Hand && zone.getOwnerSeatId() != 1) {
                check(card.getGrpId() == 0, "reconnect disclosed a hidden card face");
            }
        }
        check(gs.getGameObjectsList().stream().anyMatch(card -> card.getGrpId() != 0
                && zones.get(card.getZoneId()).getType() == ZoneType.ZoneType_Hand), "own hand missing");
        return gs;
    }

    private static void decisions(CardDb db) throws Exception {
        var room = ForgeMatch.multiplayer(db, "hosted-decisions", roster("HHHH"));
        room.setFirstSeat(0);
        var timer = new ScheduledThreadPoolExecutor(1);
        timer.setRemoveOnCancelPolicy(true);
        var time = new AtomicLong();
        var controllers = new HostedSeat[4];
        var views = new View[4];
        try {
            for (int i = 0; i < 4; i++) {
                controllers[i] = new HostedSeat(room.humanController(i + 1), timer, Duration.ofSeconds(120), time::get);
                views[i] = new View();
                check(controllers[i].attach(views[i], CONNECT), "initial attach");
            }
            var opening = new GREToClientMessage[4];
            for (int i = 0; i < 4; i++) {
                check(views[i].next(GREMessageType.GREMessageType_ConnectResp).getSystemSeatIdsList().equals(List.of(1)), "local seat");
                check(snapshot(views[i]).getPlayersCount() == 4, "roster");
                opening[i] = views[i].next(MULLIGAN);
            }
            expectStatus(views[1], 4, 2);
            var original = views[0];
            controllers[0].detach(original);
            expectStatus(views[1], 4, 6);
            var reconnect = new View();
            check(controllers[0].attach(reconnect, CONNECT), "opening reconnect");
            check(!controllers[0].attach(new View(), CONNECT), "simultaneous duplicate attachment");
            reconnect.next(GREMessageType.GREMessageType_ConnectResp);
            snapshot(reconnect);
            var newOpening = reconnect.next(MULLIGAN);
            expectStatus(reconnect, 1, 2);
            check(!controllers[0].receive(original, keep(newOpening)), "old connection accepted");
            check(!controllers[0].receive(reconnect, keep(opening[0])), "old opening decision accepted");
            check(controllers[0].receive(reconnect, keep(newOpening)), "restored opening decision rejected");
            check(!controllers[0].receive(reconnect, keep(newOpening)), "duplicate opening accepted");
            views[0] = reconnect;
            for (int i = 1; i < 4; i++) check(controllers[i].receive(views[i], keep(opening[i])), "keep");

            GREToClientMessage first = views[0].next(ACTIONS);
            expectStatus(views[1], 4, 1);
            controllers[0].detach(views[0]);
            controllers[1].detach(views[1]);
            controllers[2].detach(views[2]);
            time.set(TimeUnit.SECONDS.toNanos(119));
            var newC = new View();
            check(controllers[2].attach(newC, CONNECT), "early reattach");
            newC.next(GREMessageType.GREMessageType_ConnectResp);
            check(snapshot(newC).getTurnInfo().getTurnNumber() == 1, "midgame full snapshot");
            time.set(TimeUnit.SECONDS.toNanos(120));
            var expiryRace = CompletableFuture.runAsync(controllers[1]::expireIfDue);
            check(!controllers[1].attach(new View(), CONNECT), "reattach at deadline should lose");
            expiryRace.get(2, TimeUnit.SECONDS);
            controllers[0].expireIfDue();
            controllers[2].expireIfDue();   // the cancelled timer cannot retire C
            check(!controllers[0].receive(views[0], answer(first, ClientMessageType.ClientMessageType_PerformActionResp)
                    .setPerformActionResp(PerformActionResp.newBuilder().addActions(Action.newBuilder()
                            .setActionType(ActionType.ActionType_Pass))).build()), "expired action accepted");
            var survivorPrompt = newC.next(ACTIONS);
            check(room.humanController(1).player().hasLost() && room.humanController(2).player().hasLost(), "simultaneous concessions");
            check(!room.humanController(3).player().hasLost() && !room.humanController(4).player().getGame().isGameOver(), "surviving game");

            // Reconnect a recipient after the eliminated seats have been removed from Forge's active list.
            controllers[2].detach(newC);
            var afterLoss = new View();
            check(controllers[2].attach(afterLoss, CONNECT), "reattach after opponent loss");
            afterLoss.next(GREMessageType.GREMessageType_ConnectResp);
            var midgame = snapshot(afterLoss);
            check(midgame.getPlayersCount() == 4, "eliminations renumbered seats");
            check(midgame.getPlayersList().stream().filter(p -> p.getStatus() == PlayerStatus.PlayerStatus_PendingLoss).count() == 2,
                    "loss missing from reconnect snapshot");
            var restored = afterLoss.next(ACTIONS);
            check(restored.getGameStateId() > survivorPrompt.getGameStateId(), "prompt not rebased");
            Action land = restored.getActionsAvailableReq().getActionsList().stream()
                    .filter(action -> action.getActionType() == ActionType.ActionType_Play).findFirst().orElseThrow();
            check(controllers[2].receive(afterLoss, answer(restored, ClientMessageType.ClientMessageType_PerformActionResp)
                    .setPerformActionResp(PerformActionResp.newBuilder().addActions(land)).build()), "restored action");
            views[3].next(ACTIONS);
            check(room.humanController(3).player().getCardsIn(forge.game.zone.ZoneType.Battlefield).size() == 1,
                    "restored land action did not reach Forge");

            // Exercise hosted combat-damage routing independently of the rules-engine combat fixture.
            var assignment = DamageAssigner.newBuilder().setInstanceId(100).setTotalDamage(10)
                    .addAssignments(DamageAssignment.newBuilder().setInstanceId(200).setAssignedDamage(3))
                    .addAssignments(DamageAssignment.newBuilder().setInstanceId(3).setAssignedDamage(7)).build();
            controllers[3].sendGre(GREToClientMessage.newBuilder().setType(GREMessageType.GREMessageType_AssignDamageReq)
                    .addSystemSeatIds(1).setGameStateId(restored.getGameStateId())
                    .setAssignDamageReq(AssignDamageReq.newBuilder().addDamageAssigners(assignment)));
            var damage = views[3].next(GREMessageType.GREMessageType_AssignDamageReq);
            check(controllers[3].hasPendingDecision(), "host did not register combat damage assignment");
            var oldDamageView = views[3];
            controllers[3].detach(oldDamageView);
            var damageView = new View();
            check(controllers[3].attach(damageView, CONNECT), "reconnect during combat damage assignment");
            damageView.next(GREMessageType.GREMessageType_ConnectResp);
            snapshot(damageView);
            check(damageView.messages.stream().noneMatch(message -> message.hasAssignDamageReq()),
                    "combat damage replayed before the client initialized its battlefield");
            check(controllers[3].receive(damageView, ClientToGREMessage.newBuilder()
                    .setType(ClientMessageType.ClientMessageType_SetSettingsReq).build()), "reconnect settings rejected");
            var resumedDamage = damageView.next(GREMessageType.GREMessageType_AssignDamageReq);
            check(resumedDamage.getAssignDamageReq().equals(damage.getAssignDamageReq()), "damage assignment changed on reconnect");
            var response = answer(resumedDamage, ClientMessageType.ClientMessageType_AssignDamageResp)
                    .setAssignDamageResp(AssignDamageResp.newBuilder().addAssigners(assignment)).build();
            check(!controllers[3].receive(damageView, response.toBuilder().setRespId(damage.getMsgId()).build()),
                    "host accepted an answer for an obsolete damage request");
            check(!controllers[3].receive(oldDamageView, response), "host accepted damage from the old connection");
            check(controllers[3].receive(damageView, response), "host rejected the current combat damage assignment");
            check(!controllers[3].receive(damageView, response), "host accepted duplicate damage assignment");
        } finally {
            room.stopHostedGame();
            timer.shutdownNow();
        }
    }

    private static void authentication(CardDb db) throws Exception {
        var room = ForgeMatch.multiplayer(db, "hosted-authentication", roster("H-HA"));
        try (var host = new PrivateMatchHost(room, "fixture", 0, 1, Duration.ofSeconds(120))) {
            check(host.port() > 0 && host.invite(1) != null && host.invite(2) != null && host.invite(3) == null, "invite roster");
            for (String mismatch : List.of("seat", "version", "database")) {
                try (Socket socket = new Socket("127.0.0.1", host.port())) {
                    var link = new PeerLink(socket);
                    link.setReadTimeout(3000);
                    JsonObject hello = new JsonObject();
                    hello.addProperty("v", mismatch.equals("version") ? 99 : 1);
                    hello.addProperty("fp", mismatch.equals("database") ? "incompatible" : "fixture");
                    hello.addProperty("seat", mismatch.equals("seat") ? 2 : 1);
                    hello.addProperty("invite", host.invite(1));
                    link.sendText(PeerLink.HELLO, hello.toString());
                    check(link.read().type() == PeerLink.REJECT, "admitted incompatible " + mismatch);
                }
            }
        }
    }

    private static final class WireView implements AutoCloseable {
        final PeerLink link;
        final ArrayDeque<GREToClientMessage> messages = new ArrayDeque<>();

        WireView(PrivateMatchHost host, int seat) throws Exception {
            var socket = new Socket("127.0.0.1", host.port());
            try {
                link = new PeerLink(socket);
                link.setReadTimeout(7000);
                var hello = new JsonObject();
                hello.addProperty("v", 1);
                hello.addProperty("fp", "fixture");
                hello.addProperty("seat", seat);
                hello.addProperty("invite", host.invite(seat));
                link.sendText(PeerLink.HELLO, hello.toString());
                check(link.read().type() == PeerLink.HELLO_OK, "valid seat denied");
                link.send(PeerLink.CONNECT, CONNECT.toByteArray());
            } catch (Exception | AssertionError e) {
                socket.close();
                throw e;
            }
        }

        GREToClientMessage next(GREMessageType type) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (System.nanoTime() < deadline) {
                while (!messages.isEmpty()) {
                    var message = messages.removeFirst();
                    if (message.getType() == type) return message;
                }
                var frame = link.read();
                check(frame != null, "peer closed awaiting " + type);
                if (frame.type() == PeerLink.TO_GUEST) messages.addAll(MatchServiceToClientMessage
                        .parseFrom(frame.body()).getGreToClientEvent().getGreToClientMessagesList());
            }
            throw new AssertionError("Timed out expecting " + type);
        }

        void reply(ClientToGREMessage reply) throws Exception { link.send(PeerLink.MSG, reply.toByteArray()); }

        void expectSessionClosed(boolean expectHostEnded) throws Exception {
            PeerLink.Frame frame;
            boolean ended = false;
            while ((frame = link.read()) != null) {
                check(frame.type() != PeerLink.RESULT, "transport closure reported a game outcome");
                if (frame.type() == PeerLink.BYE) ended = true;
            }
            check(ended == expectHostEnded, "incorrect explicit host-ended notification");
        }

        @Override public void close() { link.close(); }
    }

    private static void socketLifecycle(CardDb db) throws Exception {
        for (String layout : List.of("HAAA", "HHAA", "H-HA", "HHHH")) {
            var room = ForgeMatch.multiplayer(db, "hosted-socket", roster(layout));
            room.setFirstSeat(0);
            try (var host = new PrivateMatchHost(room, "fixture", 0, 1, Duration.ofSeconds(120))) {
                var wires = new ArrayList<WireView>();
                try {
                    for (int seat = 1; seat <= room.roster().size(); seat++) {
                        if (room.roster().get(seat - 1).human()) wires.add(new WireView(host, seat));
                    }
                    for (WireView wire : wires) {
                        check(wire.next(GREMessageType.GREMessageType_ConnectResp).getSystemSeatIdsList().equals(List.of(1)), "wire seat map");
                        check(wire.next(GREMessageType.GREMessageType_GameStateMessage).getGameStateMessage().getPlayersCount()
                                == room.roster().size(), "wire occupancy");
                        wire.reply(keep(wire.next(MULLIGAN)));
                    }
                    if (layout.equals("HAAA")) {
                        wires.get(0).next(ACTIONS);
                        host.close();
                        wires.get(0).expectSessionClosed(false);
                    }
                    if (layout.equals("HHAA")) {
                        wires.get(1).link.send(PeerLink.BYE, new byte[0]);
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                        boolean guestLost = false;
                        while (!guestLost && System.nanoTime() < deadline) {
                            var diff = wires.get(0).next(GREMessageType.GREMessageType_GameStateMessage);
                            guestLost = diff.getGameStateMessage().getPlayersList().stream().anyMatch(player ->
                                    player.getSystemSeatNumber() == 2 && player.getStatus() == PlayerStatus.PlayerStatus_PendingLoss);
                        }
                        check(guestLost && !host.isClosed(), "guest's deliberate leave did not concede its own seat");
                    }
                    if (layout.equals("HHHH")) {
                        var owner = wires.get(0);
                        owner.next(ACTIONS);
                        owner.reply(ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_ConcedeReq).build());
                        var guest = wires.get(1);
                        var next = guest.next(ACTIONS);
                        check(!host.isClosed() && room.humanController(1).player().hasLost(), "host loss ended its session");
                        // An action from a different seat cannot consume the real prompt.
                        guest.reply(answer(next, ClientMessageType.ClientMessageType_PerformActionResp)
                                .setPerformActionResp(PerformActionResp.newBuilder().addActions(Action.newBuilder()
                                        .setActionType(ActionType.ActionType_Play).setInstanceId(999_999))).build());
                        var land = next.getActionsAvailableReq().getActionsList().stream()
                                .filter(x -> x.getActionType() == ActionType.ActionType_Play).findFirst().orElseThrow();
                        guest.reply(answer(next, ClientMessageType.ClientMessageType_PerformActionResp)
                                .setPerformActionResp(PerformActionResp.newBuilder().addActions(land)).build());
                        wires.get(2).next(ACTIONS);
                        check(room.humanController(2).player().getCardsIn(forge.game.zone.ZoneType.Battlefield).size() == 1,
                                "valid action after rejected offer or host loss failed");
                        owner.close();
                        guest.expectSessionClosed(true);
                        check(host.isClosed(), "host transport closure did not terminate session");
                    }
                } finally {
                    wires.forEach(WireView::close);
                }
            }
        }
        System.out.println("PRIVATE SOCKET FIXTURE OK");
    }

    private static final List<String> COLORS = List.of("Plains", "Swamp", "Mountain", "Forest");
    private static final List<String> COMMANDERS = List.of("Isamaru, Hound of Konda", "Yargle, Glutton of Urborg",
            "Krenko, Mob Boss", "Ghalta, Primal Hunger");

    static List<ForgeMatch.Occupant> roster(String layout) {
        if (!layout.matches("[HA-]{4}")) throw new IllegalArgumentException("Use four lobby slots: H, A or -");
        var roster = new ArrayList<ForgeMatch.Occupant>();
        for (int slot = 0; slot < layout.length(); slot++) {
            char participant = layout.charAt(slot);
            if (participant == '-') continue;
            int index = roster.size();
            String name = (participant == 'H' ? "Human " : "Forge AI ") + (char) ('A' + index);
            var deck = new ForgeMatch.Seat(name, Map.of(COLORS.get(index), 99), Map.of(), Map.of(), null,
                    List.of(COMMANDERS.get(index)), List.of(), 40);
            roster.add(new ForgeMatch.Occupant(slot + 1, "private-" + (slot + 1), deck, participant == 'H'));
        }
        return roster;
    }

    public static void main(String[] args) throws Exception {
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        CardDb db = new CardDb(CardDb.findDatabase(new File(args[1])));
        concedeBeforePriority(db);
        authentication(db);
        decisions(db);
        londonMulligan(db, "HA--", 1, 0);
        londonMulligan(db, "H-AA", 2, 1);
        londonMulligan(db, "HAAA", 1, 1);
        londonMulligan(db, "HAAA", 2, 1);
        System.out.println("HOSTED LONDON MULLIGAN PROJECTION OK");
        spectators(db);
        socketLifecycle(db);
        System.out.println("HOSTED LIFECYCLE FIXTURE OK");
    }
}
