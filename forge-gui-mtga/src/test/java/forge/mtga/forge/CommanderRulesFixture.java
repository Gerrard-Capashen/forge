package forge.mtga.forge;

import com.google.protobuf.UnknownFieldSet;
import com.wizards.mtga.gre.GameStateMessage;
import forge.game.GameEntityCounterTable;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardDamageTable;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.player.GamePlayerUtil;

import java.io.File;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

public final class CommanderRulesFixture {
    private static void check(boolean value, String description) {
        if (!value) throw new AssertionError(description);
    }

    private static Card commander(Player owner, String name) {
        Card card = Card.fromPaperCard(forge.StaticData.instance().getCommonCards().getUniqueByName(name), owner);
        owner.addCommander(card);
        owner.getZone(ZoneType.Command).add(card);
        return card;
    }

    private static int preview(Card card, Player player) {
        var spell = card.getFirstSpellAbility();
        return ForgeBackend.withPreviewCost(spell, player).getPayCosts().getTotalMana().getCMC();
    }

    private static void damage(Player victim, Card source, int amount, boolean combat) {
        var damage = new CardDamageTable();
        damage.put(source, victim, amount);
        victim.getGame().getAction().dealDamage(combat, damage, new CardDamageTable(), new GameEntityCounterTable(), null);
    }

    private static void projected(GameStateMessage packet, int defender, int owner, Card commander, int damage) throws Exception {
        var row = packet.getPlayersList().stream().filter(p -> p.getSystemSeatNumber() == defender).findFirst().orElseThrow();
        var payload = UnknownFieldSet.parseFrom(row.getUnknownFields().getField(StateSync.COMMANDER_DAMAGE_FIELD)
                .getLengthDelimitedList().get(0));
        for (var bytes : payload.getField(1).getLengthDelimitedList()) {
            var entry = UnknownFieldSet.parseFrom(bytes);
            if (entry.getField(2).getVarintList().get(0) != commander.getId()) continue;
            check(entry.getField(1).getVarintList().get(0) == owner, "projected commander owner");
            check(entry.getField(3).getLengthDelimitedList().get(0).toStringUtf8().equals(commander.getRules().getName()),
                    "public commander identity");
            check(entry.getField(4).getVarintList().get(0) == damage, "independent projected commander total");
            return;
        }
        throw new AssertionError("Missing commander " + commander);
    }

    private static GameStateMessage full(StateSync view) throws Exception {
        return GameStateMessage.parseFrom(view.full(StateSync.matchInfo(1, 1, 60, false)).build().toByteArray());
    }

    public static void main(String[] args) throws Exception {
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        var roster = new ArrayList<RegisteredPlayer>();
        for (int i = 0; i < 4; i++) {
            var entry = new RegisteredPlayer(ForgeSmoke.deck("Seat " + i, Map.of("Plains", 60)));
            entry.setPlayer(GamePlayerUtil.createAiPlayer("Seat " + i, 1, ""));
            entry.setStartingLife(40);
            roster.add(entry);
        }
        var rules = new GameRules(GameType.Commander);
        rules.setAppliedVariants(EnumSet.of(GameType.Commander));
        var game = new Match(rules, roster, "Commander fixture").createGame();
        var db = new CardDb(CardDb.findDatabase(new File(args[1])));
        var players = List.copyOf(game.getPlayers());
        var a = game.getPlayers().get(0);
        var b = game.getPlayers().get(1);
        var c = game.getPlayers().get(2);
        var d = game.getPlayers().get(3);
        var isamaru = commander(a, "Isamaru, Hound of Konda");
        var yargle = commander(b, "Yargle, Glutton of Urborg");
        var second = commander(a, "Keleth, Sunmane Familiar");
        var viewA = new StateSync(game, a, players, db, Map.of(), "damage-a");
        var viewD = new StateSync(game, d, players, db, Map.of(), "damage-d");
        game.getPhaseHandler().setPlayerTurn(a);
        for (var view : List.of(viewA, viewD)) {
            var opening = full(view);
            for (var defender : players) {
                projected(opening, view.seatOf(defender), view.seatOf(a), isamaru, 0);
                projected(opening, view.seatOf(defender), view.seatOf(a), second, 0);
                projected(opening, view.seatOf(defender), view.seatOf(b), yargle, 0);
            }
        }
        check(preview(isamaru, a) == 1, "printed cost on initial cast");
        a.incCommanderCast(isamaru);
        check(preview(isamaru, a) == 3, "first commander tax");
        a.incCommanderCast(isamaru);
        check(preview(isamaru, a) == 5 && preview(yargle, b) == 5, "second tax and independent commander");
        check(isamaru.getCastFrom() == null, "preview leaves cast origin unchanged");
        a.getZone(ZoneType.Command).remove(isamaru);
        a.getZone(ZoneType.Hand).add(isamaru);
        check(preview(isamaru, a) == 1, "tax excluded outside the command zone");

        damage(c, isamaru, 10, true);
        damage(c, yargle, 11, true);
        damage(c, second, 8, true);
        damage(c, isamaru, 1, false);
        damage(d, isamaru, 2, true);
        var ordinary = Card.fromPaperCard(forge.StaticData.instance().getCommonCards().getUniqueByName("Grizzly Bears"), b);
        damage(d, ordinary, 3, true);
        var confinement = Card.fromPaperCard(forge.StaticData.instance().getCommonCards()
                .getUniqueByName("Solitary Confinement"), d);
        d.getZone(ZoneType.Battlefield).add(confinement);
        damage(d, isamaru, 5, true);
        game.getAction().checkGameOverCondition();
        check(!c.hasLost() && c.getCommanderDamage(isamaru) == 10 && c.getCommanderDamage(yargle) == 11,
                "multiple commanders and noncombat damage are not combined");
        check(d.getCommanderDamage(isamaru) == 2 && d.getLife() == 35 && d.getCommanderDamage(ordinary) == 0,
                "independent defender and prevented damage");
        for (var view : List.of(viewA, viewD)) {
            var diff = GameStateMessage.parseFrom(view.diff(true).build().toByteArray());
            projected(diff, view.seatOf(c), view.seatOf(a), isamaru, 10);
            projected(diff, view.seatOf(c), view.seatOf(a), second, 8);
            projected(diff, view.seatOf(c), view.seatOf(b), yargle, 11);
            projected(diff, view.seatOf(d), view.seatOf(a), isamaru, 2);
        }
        c.setLife(18, null);
        isamaru.setController(b, game.getNextTimestamp());
        damage(a, isamaru, 3, true);
        damage(c, isamaru, 11, true);
        game.getAction().checkGameOverCondition();
        check(c.hasLost() && c.getLife() == 7 && c.getOutcome().lossState == forge.game.player.GameLossReason.CommanderDamage
                && c.getCommanderDamage(isamaru) == 21, "positive-life loss after control change");
        check(!game.isGameOver() && game.getPlayers().size() == 3, "Forge continues after commander loss");
        a.concede();
        game.getAction().checkGameOverCondition();
        var rejoined = new StateSync(game, d, players, db, Map.of(), "damage-reconnect");
        var snapshot = full(rejoined);
        projected(snapshot, rejoined.seatOf(a), rejoined.seatOf(a), isamaru, 3);
        projected(snapshot, rejoined.seatOf(c), rejoined.seatOf(a), isamaru, 21);
        projected(snapshot, rejoined.seatOf(c), rejoined.seatOf(a), second, 8);
        projected(snapshot, 1, rejoined.seatOf(a), isamaru, 2);
        viewA.enableSpectators();
        projected(full(viewA), viewA.seatOf(d), 1, isamaru, 2);
        for (var variant : List.of(GameType.Constructed, GameType.Commander)) {
            var duelRules = new GameRules(variant);
            if (variant == GameType.Commander) duelRules.addAppliedVariant(GameType.Commander);
            var duel = new Match(duelRules, roster.subList(0, 2), "Two-seat fixture").createGame();
            var duelPlayers = List.copyOf(duel.getPlayers());
            var viewer = duelPlayers.get(0);
            duel.getPhaseHandler().setPlayerTurn(viewer);
            commander(viewer, "Isamaru, Hound of Konda");
            var packet = full(new StateSync(duel, viewer, duelPlayers, db, Map.of(), "damage-duel"));
            check(packet.getPlayersList().stream().noneMatch(p -> p.getUnknownFields().hasField(StateSync.COMMANDER_DAMAGE_FIELD)),
                    "two-seat game excludes the commander damage extension");
        }
        System.out.println("COMMANDER DAMAGE PROJECTION OK");
        System.out.println("COMMANDER RULES FIXTURE OK");
    }
}
