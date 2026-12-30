package forge.mtga.forge;

import com.wizards.mtga.gre.GameStateMessage;
import forge.game.GameEntityCounterTable;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.CounterEnumType;
import forge.game.player.RegisteredPlayer;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.player.GamePlayerUtil;

import java.io.File;
import java.util.List;
import java.util.Map;

/** Checks the optional public PlayerInfo field in an ordinary two-player match. */
public final class RadCounterFixture {
    public static void main(String[] args) throws Exception {
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        var db = new CardDb(CardDb.findDatabase(new File(args[1])));
        var deck = ForgeSmoke.deck("Rad counter fixture", Map.of("Forest", 60));
        var a = new RegisteredPlayer(deck).setPlayer(GamePlayerUtil.createAiPlayer("First", 1, ""));
        var b = new RegisteredPlayer(deck).setPlayer(GamePlayerUtil.createAiPlayer("Second", 1, ""));
        var game = new Match(new GameRules(GameType.Constructed), List.of(a, b), "Rad counter fixture").createGame();
        var first = game.getPlayers().get(0);
        var second = game.getPlayers().get(1);
        game.getPhaseHandler().setPlayerTurn(first);
        var view = new StateSync(game, first, second, db, Map.of(), "rad-counter-fixture");
        var info = StateSync.matchInfo(1, 1, 60);
        expectCount(wire(view.full(info)), 1, 0);
        expectCount(wire(view.full(info)), 2, 0);

        // Apply counters through Forge's replacement path, as radiation effects do.
        var counters = new GameEntityCounterTable();
        first.addRadCounters(3, first, counters);
        second.addRadCounters(1, first, counters);
        var paper = forge.StaticData.instance().getCommonCards().getUniqueByName("Grizzly Bears");
        var source = forge.game.card.Card.fromPaperCard(paper, first);
        counters.replaceCounterEffect(game, source.getFirstSpellAbility());
        var gained = wire(view.diff(true, true));
        expectCount(gained, 1, 3);
        expectCount(gained, 2, 1);

        first.removeRadCounters(2);
        expectCount(wire(view.diff(true, true)), 1, 1);
        first.removeRadCounters(1);
        expectCount(wire(view.diff(true, true)), 1, 0);

        var reversed = new StateSync(game, second, first, db, Map.of(), "rad-counter-reconnect");
        var snapshot = wire(reversed.full(info));
        expectCount(snapshot, 1, second.getCounters(CounterEnumType.RAD));
        expectCount(snapshot, 2, first.getCounters(CounterEnumType.RAD));
        System.out.println("RAD COUNTER PROJECTION OK");
    }

    private static GameStateMessage wire(GameStateMessage.Builder packet) throws Exception {
        return GameStateMessage.parseFrom(packet.build().toByteArray());
    }

    private static void expectCount(GameStateMessage packet, int seat, int count) {
        var row = packet.getPlayersList().stream().filter(p -> p.getSystemSeatNumber() == seat).findFirst().orElseThrow();
        var values = row.getUnknownFields().getField(StateSync.RAD_COUNTERS_FIELD).getVarintList();
        if (!values.equals(count == 0 ? List.of() : List.of((long) count)))
            throw new AssertionError("Unexpected rad count for seat " + seat);
    }
}
