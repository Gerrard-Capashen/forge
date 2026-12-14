package forge.mtga.forge;

import com.wizards.mtga.gre.GameStateMessage;
import com.wizards.mtga.gre.PlayerStatus;
import com.wizards.mtga.gre.ZoneType;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.player.GamePlayerUtil;
import forge.game.player.RegisteredPlayer;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class CommanderProjectionFixture {
    private static final List<String> HANDS = List.of("Plains", "Swamp", "Forest");

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static Card add(Player player, String name, forge.game.zone.ZoneType type) {
        Card card = Card.fromPaperCard(forge.StaticData.instance().getCommonCards().getUniqueByName(name), player);
        player.getZone(type).add(card);
        return card;
    }

    private static GameStateMessage packet(StateSync view) throws Exception {
        return GameStateMessage.parseFrom(view.full(StateSync.matchInfo(1, 1, 60, false)).build().toByteArray());
    }

    private static void checkPrivacy(GameStateMessage message, boolean eliminated) {
        for (var zone : message.getZonesList()) {
            if (zone.getType() != ZoneType.ZoneType_Hand && zone.getType() != ZoneType.ZoneType_Library) continue;
            if (!eliminated && zone.getOwnerSeatId() == 1 && zone.getType() == ZoneType.ZoneType_Hand) continue;
            check(message.getGameObjectsList().stream().filter(o -> o.getZoneId() == zone.getZoneId())
                    .allMatch(o -> o.getGrpId() == 0 && o.getOverlayGrpId() == 0
                            && o.getCardTypesCount() == 0 && o.getUniqueAbilitiesCount() == 0), "hidden zone face");
        }
    }

    public static void main(String[] args) throws Exception {
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        CardDb db = new CardDb(CardDb.findDatabase(new File(args[1])));
        for (int size = 2; size <= 4; size++) {
            for (int humans = 1; humans <= size; humans++) {
                List<ForgeMatch.Occupant> occupants = new ArrayList<>();
                for (int i = 0; i < size; i++) {
                    int slot = size == 3 && i > 0 ? i + 2 : i + 1;
                    occupants.add(new ForgeMatch.Occupant(slot, "participant-" + slot,
                            new ForgeMatch.Seat("Seat " + slot, Map.of("Plains", 60), Map.of()), i >= size - humans));
                }
                ForgeMatch room = ForgeMatch.multiplayer(db, "test", occupants);
                check(room.roster().size() == size, "occupied seats");
                for (int seat = 1; seat <= size; seat++) {
                    check((room.humanController(seat) != null) == occupants.get(seat - 1).human(), "controller assignment");
                }
            }
        }

        List<ForgeMatch.Occupant> roster = List.of(
                new ForgeMatch.Occupant(1, "human-a", new ForgeMatch.Seat("A", Map.of("Plains", 60), Map.of()), true),
                new ForgeMatch.Occupant(3, "ai", new ForgeMatch.Seat("B", Map.of("Swamp", 60), Map.of()), false),
                new ForgeMatch.Occupant(4, "human-c", new ForgeMatch.Seat("C", Map.of("Forest", 60), Map.of()), true));
        ForgeMatch room = ForgeMatch.multiplayer(db, "commander-projection", roster);
        List<RegisteredPlayer> registered = new ArrayList<>();
        for (var entry : room.roster()) {
            var player = new RegisteredPlayer(ForgeSmoke.deck(entry.deck().name(), entry.deck().deck()));
            var backend = room.humanController(registered.size() + 1);
            player.setPlayer(backend == null ? GamePlayerUtil.createAiPlayer(entry.deck().name(), 1, "")
                    : backend.newLobbyPlayer());
            registered.add(player);
        }
        Game game = new Match(new GameRules(GameType.Constructed), registered, "Commander projection fixture").createGame();
        List<Player> players = List.copyOf(game.getPlayers());
        game.setAge(forge.game.GameStage.Play);
        List<Card> secrets = new ArrayList<>();
        for (int i = 0; i < players.size(); i++) {
            secrets.add(add(players.get(i), HANDS.get(i), forge.game.zone.ZoneType.Hand));
            add(players.get(i), HANDS.get(i), forge.game.zone.ZoneType.Library);
        }
        Player a = players.get(0), b = players.get(1), c = players.get(2);
        Card borrowed = add(a, "Grizzly Bears", forge.game.zone.ZoneType.Battlefield);
        borrowed.setController(c, game.getNextTimestamp());
        game.getAction().controllerChangeZoneCorrection(borrowed);
        StateSync va = new StateSync(game, a, players, db, Map.of(), room.matchId());
        StateSync vc = new StateSync(game, c, players, db, Map.of(), room.matchId());
        game.getPhaseHandler().setPlayerTurn(a);
        check(turnPreview(packet(va)) == 0, "ordinary constructed omits Commander turn metadata");
        game.getRules().addAppliedVariant(GameType.Commander);
        check(turnPreview(packet(va)) == va.seatOf(b) && turnPreview(packet(vc)) == vc.seatOf(b),
                "standard turn order projects the AI independently to both viewers");
        game.reverseTurnOrder();
        check(turnPreview(packet(va)) == va.seatOf(c) && turnPreview(packet(vc)) == 1,
                "reverse order follows Forge rather than presentation positions");
        game.resetTurnOrder();
        for (Player viewer : players) {
            StateSync view = new StateSync(game, viewer, players, db, Map.of(), room.matchId());
            check(view.seatOf(viewer) == 1, "local protocol seat");
            check(players.stream().map(view::seatOf).distinct().count() == 3, "distinct target keys");
            for (Player other : players) check(view.player(view.seatOf(other)) == other, "round trip");
        }
        int bear = db.grpId("Grizzly Bears");
        check(bear != 0, "card database");
        for (StateSync view : List.of(va, vc)) {
            GameStateMessage msg = packet(view);
            check(msg.getGameInfo().getStage() == com.wizards.mtga.gre.GameStage.GameStage_Play, "midgame full state stage");
            checkPrivacy(msg, false);
            int ownGroup = db.grpId(HANDS.get(players.indexOf(view.player(1))));
            check(msg.getGameObjectsList().stream().anyMatch(o -> o.getOwnerSeatId() == 1 && o.getGrpId() == ownGroup),
                    "own hand known");
            check(msg.getPlayersCount() == 3 && msg.getTeamsCount() == 3 && msg.getZonesList().stream()
                    .map(z -> z.getZoneId()).distinct().count() == msg.getZonesCount(), "roster and zones");
            check(msg.getGameObjectsList().stream().anyMatch(o -> o.getGrpId() == bear
                    && o.getOwnerSeatId() == view.seatOf(a) && o.getControllerSeatId() == view.seatOf(c)),
                    "owner and controller in packet");
        }
        // A newly drawn Forest has a face for its owner and a face-down identity for the other viewer.
        game.getAction().moveToHand(c.getCardsIn(forge.game.zone.ZoneType.Library).get(0), null);
        for (StateSync view : List.of(va, vc)) {
            var update = GameStateMessage.parseFrom(view.diff(true).build().toByteArray());
            int drawnSeat = view.seatOf(c);
            int hand = update.getZonesList().stream().filter(z -> z.getType() == ZoneType.ZoneType_Hand && z.getOwnerSeatId() == drawnSeat)
                    .findFirst().orElseThrow().getZoneId();
            var card = update.getGameObjectsList().stream().filter(o -> o.getZoneId() == hand && o.getOwnerSeatId() == drawnSeat)
                    .findFirst().orElseThrow();
            check(card.getGrpId() == (view == vc ? db.grpId("Forest") : 0), "drawn Forest face projection");
            check(update.getAnnotationsList().stream().anyMatch(annotation -> annotation.getTypeList().contains(
                    com.wizards.mtga.gre.AnnotationType.AnnotationType_ZoneTransfer) && annotation.getAffectedIdsList().contains(card.getInstanceId())
                    && annotation.getDetailsList().stream().anyMatch(d -> d.getKey().equals("zone_dest") && d.getValueInt32(0) == hand)),
                    "drawn Forest transfer identifies the projected hand");
        }
        var loan = add(a, "Savannah Lions", forge.game.zone.ZoneType.Battlefield);
        loan.setController(c, game.getNextTimestamp());
        game.getAction().controllerChangeZoneCorrection(loan);
        int lion = db.grpId("Savannah Lions");
        for (StateSync view : List.of(va, vc)) {
            var before = packet(view);
            check(before.getGameObjectsList().stream().anyMatch(card -> card.getGrpId() == lion
                    && card.getZoneId() == StateSync.Z_BF && card.getControllerSeatId() == view.seatOf(c)),
                    "stolen creature starts on the controller's battlefield");
        }
        game.getAction().moveToGraveyard(loan, null);
        for (StateSync view : List.of(va, vc)) {
            var update = GameStateMessage.parseFrom(view.diff(true).build().toByteArray());
            var arrival = update.getGameObjectsList().stream().filter(card -> card.getGrpId() == lion).findFirst().orElseThrow();
            int grave = 23 + 10 * view.seatOf(a);
            check(arrival.getZoneId() == grave && arrival.getOwnerSeatId() == view.seatOf(a),
                    "stolen creature arrives in the owner's projected graveyard");
            check(update.getAnnotationsList().stream().anyMatch(annotation -> annotation.getTypeList().contains(
                    com.wizards.mtga.gre.AnnotationType.AnnotationType_ZoneTransfer)
                    && annotation.getAffectedIdsList().contains(arrival.getInstanceId())
                    && annotation.getDetailsList().stream().anyMatch(detail -> detail.getKey().equals("zone_src")
                        && detail.getValueInt32(0) == StateSync.Z_BF)
                    && annotation.getDetailsList().stream().anyMatch(detail -> detail.getKey().equals("zone_dest")
                        && detail.getValueInt32(0) == grave)), "movement annotation identifies the same projected destination");
        }
        System.out.println("STOLEN CREATURE TRANSFER PROJECTION OK");
        int secret = db.grpId(HANDS.get(1));
        va.reveal(List.of(secrets.get(1)));
        check(packet(va).getGameObjectsList().stream().anyMatch(o -> o.getGrpId() == secret), "scoped reveal");
        check(packet(vc).getGameObjectsList().stream().noneMatch(o -> o.getGrpId() == secret), "other viewer still redacted");
        va.clearRevealed();
        checkPrivacy(packet(va), false);
        Card libraryTop = b.getCardsIn(forge.game.zone.ZoneType.Library).get(0);
        libraryTop.addMayLookTemp(a);
        check(packet(va).getGameObjectsList().stream().anyMatch(o -> o.getGrpId() == secret), "Forge look permission");
        checkPrivacy(packet(vc), false);
        libraryTop.removeMayLookTemp(a);
        checkPrivacy(packet(va), false);
        var beforeLoss = packet(vc);
        va.enableSpectators();
        vc.enableSpectators();
        libraryTop.addMayLookTemp(a);
        var privateState = packet(va);
        int privateId = privateState.getGameObjectsList().stream()
                .filter(o -> o.getGrpId() == secret && o.getZoneId() != StateSync.Z_BF)
                .findFirst().orElseThrow().getInstanceId();
        int borrowedId = beforeLoss.getGameObjectsList().stream().filter(o -> o.getGrpId() == bear)
                .findFirst().orElseThrow().getInstanceId();
        int aOnC = vc.seatOf(a), bOnC = vc.seatOf(b);
        a.concede();
        game.getAction().checkGameOverCondition();
        check(a.hasLost() && !game.isGameOver() && game.getPlayers().size() == 2, "Forge removes one player and continues");
        check(game.getCardsIn(forge.game.zone.ZoneType.Battlefield).stream().noneMatch(card -> card.getId() == borrowed.getId()),
                "Forge removes departing owner's controlled permanent");
        var visibleLoss = vc.diff(false, false);
        check(visibleLoss != null, "permanent removal must not keep a completed loss in transit");
        var lossDiff = GameStateMessage.parseFrom(visibleLoss.build().toByteArray());
        check(lossDiff.getPrevGameStateId() == beforeLoss.getGameStateId()
                && lossDiff.getDiffDeletedInstanceIdsList().contains(borrowedId), "loss diff removes borrowed object");
        for (StateSync view : List.of(va, vc)) {
            GameStateMessage msg = packet(view);
            checkPrivacy(msg, view == va);
            check(msg.getPlayersList().stream().anyMatch(p -> p.getSystemSeatNumber() == view.seatOf(a)
                    && p.getStatus() == PlayerStatus.PlayerStatus_PendingLoss), "stable loss record");
            check(msg.getGameObjectsList().stream().noneMatch(o -> o.getGrpId() == bear), "removed object absent");
        }
        check(vc.seatOf(a) == aOnC && vc.seatOf(b) == bOnC, "seat stability");
        var observed = packet(va);
        check(observed.getGameObjectsList().stream().noneMatch(o -> o.getInstanceId() == privateId),
                "spectator library backs retain no private identity");
        var spectatorLibrary = observed.getZonesList().stream()
                .filter(z -> z.getType() == ZoneType.ZoneType_Library && z.getOwnerSeatId() == va.seatOf(b))
                .findFirst().orElseThrow();
        check(spectatorLibrary.getObjectInstanceIdsCount() == b.getZone(forge.game.zone.ZoneType.Library).size(),
                "spectator library count remains visible");
        libraryTop.addMayLookTemp(c);
        va.reveal(secrets.subList(1, 2));
        var hiddenUpdate = GameStateMessage.parseFrom(va.diff(true).build().toByteArray());
        check(hiddenUpdate.getGameObjectsList().stream().noneMatch(o -> o.getGrpId() == secret),
                "spectator may not see private permissions or choices");
        Card lantern = add(b, "Lantern of Insight", forge.game.zone.ZoneType.Battlefield);
        game.getAction().checkStaticAbilities(false);
        var lit = GameStateMessage.parseFrom(va.diff(true).build().toByteArray());
        check(lit.getGameObjectsList().stream().anyMatch(o -> o.getZoneId() == spectatorLibrary.getZoneId()
                && o.getGrpId() == secret
                && o.getVisibility() == com.wizards.mtga.gre.Visibility.Visibility_Public),
                "Forge's public continuous reveal appears in the spectator projection");
        game.getAction().moveToGraveyard(lantern, null);
        game.getAction().checkStaticAbilities(false);
        checkPrivacy(packet(va), true);
        va.revealToSpectator(List.of(secrets.get(1)), b);
        var publicUpdate = GameStateMessage.parseFrom(va.diff(true).build().toByteArray());
        check(publicUpdate.getGameObjectsList().stream().anyMatch(o -> o.getGrpId() == secret
                        && o.getOwnerSeatId() == va.seatOf(b)), "spectator receives a public reveal");
        game.getPhaseHandler().setPlayerTurn(c);
        check(turnPreview(packet(vc)) == vc.seatOf(b), "ordinary rotation skips the eliminated seat");
        game.getPhaseHandler().addExtraTurn(c);
        check(turnPreview(packet(vc)) == 1 && turnPreview(packet(va)) == va.seatOf(c),
                "scheduled extra turn distinguishes local and remote perspectives");
        Card chronatog = add(c, "Chronatog", forge.game.zone.ZoneType.Battlefield);
        var skip = forge.game.ability.AbilityFactory.getAbility("DB$ SkipTurn | NumTurns$ 1 | Defined$ You", chronatog);
        skip.setActivatingPlayer(c);
        new forge.game.ability.effects.SkipTurnEffect().resolve(skip);
        check(turnPreview(packet(vc)) == 0 && game.getPhaseHandler().getNextTurn() == c,
                "pending skip publishes no guess and leaves Forge's turn queue untouched");
        System.out.println("TURN PREVIEW OK");
        game.getPhaseHandler().setPlayerTurn(b);
        Card played = b.playLand(secrets.get(1), null);
        check(played.isInZone(forge.game.zone.ZoneType.Battlefield), "Forge survivor plays a land");
        b.setLife(19, null);
        var continued = GameStateMessage.parseFrom(vc.diff(true).build().toByteArray());
        check(continued.getPlayersList().stream().anyMatch(p -> p.getSystemSeatNumber() == bOnC
                && p.getLifeTotal() == 19), "survivor updates after loss");
        check(continued.getTurnInfo().getActivePlayer() == bOnC, "survivor active seat");
        check(continued.getGameObjectsList().stream().anyMatch(o -> o.getZoneId() == StateSync.Z_BF
                && o.getGrpId() == secret && o.getOwnerSeatId() == bOnC && o.getControllerSeatId() == bOnC),
                "survivor play becomes public under stable seat");
        b.concede();
        c.concede();
        game.getAction().checkGameOverCondition();
        check(game.isGameOver() && game.getOutcome().isDraw(), "Forge records simultaneous final losses as a draw");
        System.out.println("COMMANDER PROJECTION FIXTURE OK");
    }

    private static int turnPreview(GameStateMessage message) {
        var values = message.getTurnInfo().getUnknownFields().getField(51094).getVarintList();
        return values.isEmpty() ? 0 : Math.toIntExact(values.get(0));
    }
}
