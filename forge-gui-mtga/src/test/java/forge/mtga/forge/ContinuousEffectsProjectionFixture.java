package forge.mtga.forge;

import com.google.common.eventbus.Subscribe;
import com.wizards.mtga.gre.GameObjectInfo;
import com.wizards.mtga.gre.GameStateMessage;
import forge.StaticData;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCopyService;
import forge.game.event.GameEventPlayerStatsChanged;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.player.GamePlayerUtil;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** A player keyword notification must never publish partially applied effects on any card. */
public final class ContinuousEffectsProjectionFixture {
    private static void check(boolean pass, String description) {
        if (!pass) throw new AssertionError(description);
    }

    private static Card add(Player p, String name) {
        Card card = Card.fromPaperCard(StaticData.instance().getCommonCards().getUniqueByName(name), p);
        p.getZone(ZoneType.Battlefield).add(card);
        return card;
    }

    private static GameObjectInfo card(GameStateMessage state, int id) {
        return state.getGameObjectsList().stream().filter(o -> o.getInstanceId() == id).findFirst().orElseThrow();
    }

    public static void main(String[] args) throws Exception {
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        CardDb db = new CardDb(CardDb.findDatabase(new File(args[1])));
        var deck = ForgeSmoke.deck("Continuous effects", Map.of("Forest", 60));
        var a = new RegisteredPlayer(deck).setPlayer(GamePlayerUtil.createAiPlayer("Giant controller", 1, ""));
        var b = new RegisteredPlayer(deck).setPlayer(GamePlayerUtil.createAiPlayer("White controller", 1, ""));
        Game game = new Match(new GameRules(GameType.Constructed), List.of(a, b), "Continuous effects fixture").createGame();
        List<Player> players = List.copyOf(game.getPlayers());
        Player green = players.get(0), white = players.get(1);
        game.setAge(GameStage.Play);
        game.getPhaseHandler().setPlayerTurn(green);

        Card land = add(green, "Forest");
        for (int i = 1; i < 9; i++) add(green, "Forest");
        Card giant = add(green, "Beanstalk Giant");
        Card shalai = add(white, "Shalai, Voice of Plenty");
        Card bears = add(white, "Grizzly Bears");
        Card anthem = add(white, "Always Watching");
        game.getAction().checkStaticAbilities();
        StateSync projection = new StateSync(game, green, players, db, Map.of(), "continuous-effects");
        var info = StateSync.matchInfo(1, 1, 60);
        projection.setInfo(info);
        GameStateMessage baseline = projection.full(info).build();
        int giantId = projection.iid(giant);
        int bearsId = projection.iid(bears);
        var stableKeywords = card(baseline, bearsId).getUniqueAbilitiesList();
        check(card(baseline, giantId).getPower().getValue() == 9, "Giant starts at 9/9");
        check(card(baseline, bearsId).getPower().getValue() == 3 && !stableKeywords.isEmpty(), "Anthem and keywords are present");

        List<GameStateMessage> sent = new ArrayList<>();
        Runnable settled = () -> {
            check(!game.getAction().isStaticAbilityStateUnsettled(), "settled callback runs outside recalculation");
            var diff = projection.diff(false, false);
            if (diff != null) sent.add(diff.build());
        };
        int[] intermediateNotifications = {0};
        game.subscribeToEvents(new Object() {
            @Subscribe public void on(GameEventPlayerStatsChanged event) {
                if (!game.getAction().isStaticAbilityStateUnsettled()) return;
                intermediateNotifications[0]++;
                check(projection.diff(false, false) == null, "intermediate keyword change is not serialized");
                game.getAction().afterStaticAbilities(settled);
            }
        });

        for (int i = 0; i < 5; i++) game.getAction().checkStaticAbilities();
        check(intermediateNotifications[0] > 0, "Shalai causes notifications inside real recalculation");
        check(sent.isEmpty(), "recalculating unchanged effects emits no messages");
        Card hypothetical = CardCopyService.getLKICopy(shalai);
        game.getAction().checkStaticAbilities(false, new HashSet<>(), new CardCollection(hypothetical));
        check(game.getAction().isStaticAbilityStateUnsettled() && projection.diff(false, false) == null && sent.isEmpty(),
                "hypothetical board cannot publish before restoration");
        game.getAction().checkStaticAbilities(false);
        check(!game.getAction().isStaticAbilityStateUnsettled() && sent.isEmpty(), "restoring the real board emits no transient diff");

        green.getZone(ZoneType.Battlefield).remove(land);
        green.getZone(ZoneType.Graveyard).add(land);
        game.getAction().checkStaticAbilities(false);
        check(sent.size() == 1, "real land loss publishes once");
        GameObjectInfo updatedGiant = card(sent.remove(0), giantId);
        check(updatedGiant.getPower().getValue() == 8 && updatedGiant.getToughness().getValue() == 8,
                "real land loss changes the Giant to 8/8");

        white.getZone(ZoneType.Battlefield).remove(anthem);
        white.getZone(ZoneType.Graveyard).add(anthem);
        game.getAction().checkStaticAbilities(false);
        check(sent.size() == 1 && card(sent.get(0), bearsId).getPower().getValue() == 2,
                "real anthem removal publishes the final 2/2");
        check(card(sent.get(0), bearsId).getUniqueAbilitiesCount() < stableKeywords.size(),
                "real keyword removal publishes alongside the stat change");
        System.out.println("PASS continuous-effects projection");
    }
}
