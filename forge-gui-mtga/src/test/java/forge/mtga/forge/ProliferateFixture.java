package forge.mtga.forge;

import com.wizards.mtga.gre.ClientMessageType;
import com.wizards.mtga.gre.ClientToGREMessage;
import com.wizards.mtga.gre.GREToClientMessage;
import com.wizards.mtga.gre.IdType;
import com.wizards.mtga.gre.MatchServiceToClientMessage;
import forge.LobbyPlayer;
import forge.StaticData;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.ability.ApiType;
import forge.game.ability.effects.CountersProliferateEffect;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.player.Player;
import forge.game.player.PlayerController;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.mtga.net.MatchSession;
import forge.player.GamePlayerUtil;

import java.io.File;
import java.util.List;
import java.util.Map;

/** Runs the real resolution and Arena's wire request with a simulated SelectN reply. */
public final class ProliferateFixture {
    public static void main(String[] args) throws Exception {
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        var db = new CardDb(CardDb.findDatabase(new File(args[1])));
        var lands = Map.of("Forest", 60);
        var deck = ForgeSmoke.deck("Proliferate fixture", lands);
        var local = GamePlayerUtil.createAiPlayer("Local", 1, "");
        var a = new RegisteredPlayer(deck).setPlayer(local);
        var b = new RegisteredPlayer(deck).setPlayer(GamePlayerUtil.createAiPlayer("Opponent", 1, ""));
        var game = new Match(new GameRules(GameType.Constructed), List.of(a, b), "Proliferate fixture").createGame();
        var players = List.copyOf(game.getPlayers());
        var first = players.get(0);
        var second = players.get(1);
        game.setAge(GameStage.Play);
        game.getPhaseHandler().setPlayerTurn(first);
        var paper = StaticData.instance().getCommonCards().getUniqueByName("Grizzly Bears");
        var permanent = Card.fromPaperCard(paper, first);
        var noCounters = Card.fromPaperCard(paper, second);
        first.getZone(ZoneType.Battlefield).add(permanent);
        second.getZone(ZoneType.Battlefield).add(noCounters);
        var view = new StateSync(game, first, second, db, new java.util.HashMap<>(), "proliferate-fixture");
        var info = StateSync.matchInfo(1, 1, 60);
        view.setInfo(info);
        view.full(info).build();
        int permanentId = view.iid(permanent), ineligibleId = view.iid(noCounters);
        var backend = new ForgeBackend(db, lands, lands);
        setField(backend, "game", game);
        setField(backend, "human", first);
        setField(backend, "sync", view);
        setField(backend, "introSent", true);

        var type = Class.forName(ForgeBackend.class.getName() + "$MtgaController");
        var controller = type.getDeclaredConstructor(ForgeBackend.class, Game.class, Player.class, LobbyPlayer.class);
        controller.setAccessible(true);
        first.dangerouslySetController((PlayerController) controller.newInstance(backend, game, first, local));
        var ability = new SpellAbility.EmptySa(ApiType.Proliferate, permanent, first);
        var effect = new CountersProliferateEffect();
        var session = new FixtureSession(backend);
        setField(backend, "session", session);

        first.setCounters(CounterEnumType.RAD, 1);
        session.prepare(List.of(1), List.of());
        effect.resolve(ability);
        check(session.requests == 1 && first.getCounters(CounterEnumType.RAD) == 1,
                "zero selections with one eligible player are allowed");

        first.setCounters(CounterEnumType.ENERGY, 2);
        second.setCounters(CounterEnumType.RAD, 4);
        permanent.setCounters(CounterEnumType.P1P1, 2);
        session.prepare(List.of(1, 2, permanentId), List.of(1, 1, permanentId, ineligibleId));
        effect.resolve(ability);
        check(session.requests == 1 && first.getCounters(CounterEnumType.RAD) == 2 &&
                first.getCounters(CounterEnumType.ENERGY) == 3, "the selected player gains exactly one of each counter");
        check(permanent.getCounters(CounterEnumType.P1P1) == 3 &&
                second.getCounters(CounterEnumType.RAD) == 4 && noCounters.getCounters().isEmpty(),
                "one mixed decision changes only the chosen eligible objects");

        session.prepare(List.of(1, 2, permanentId), List.of(1, 2, permanentId));
        effect.resolve(ability);
        check(session.requests == 1 && first.getCounters(CounterEnumType.RAD) == 3 &&
                second.getCounters(CounterEnumType.RAD) == 5 && permanent.getCounters(CounterEnumType.P1P1) == 4,
                "both players and a permanent can be selected together");
        System.out.println("PROLIFERATE SELECTION OK");
    }

    private static final class FixtureSession extends MatchSession {
        private final ForgeBackend backend;
        private List<Integer> options, picks;
        private int requests;

        private FixtureSession(ForgeBackend backend) {
            this.backend = backend;
        }

        private void prepare(List<Integer> options, List<Integer> picks) {
            this.options = options;
            this.picks = picks;
            requests = 0;
        }

        @Override
        public void send(MatchServiceToClientMessage.Builder message, int requestId) {
            for (GREToClientMessage gre : message.getGreToClientEvent().getGreToClientMessagesList()) {
                if (!gre.hasSelectNReq()) continue;
                requests++;
                var question = gre.getSelectNReq();
                check(question.getMinSel() == 0 && question.getMaxSel() == options.size() &&
                        question.getIdType() == IdType.IdType_InstanceId && question.getIdsList().equals(options),
                        "one native prompt allows the entire eligible set");
                check(question.getPrompt().getParametersList().stream().anyMatch(p ->
                        p.getParameterName().equals("ForgeChoice") && p.getStringValue().equals("Proliferate")),
                        "prompt identifies the explicit confirmation workflow");
                var reply = ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_SelectNResp);
                reply.getSelectNRespBuilder().addAllIds(picks);
                backend.onClientMessage(this, reply.build());
            }
        }
    }

    private static void setField(ForgeBackend backend, String name, Object value) throws ReflectiveOperationException {
        var field = ForgeBackend.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(backend, value);
    }

    private static void check(boolean pass, String description) {
        if (!pass) throw new AssertionError(description);
    }
}
