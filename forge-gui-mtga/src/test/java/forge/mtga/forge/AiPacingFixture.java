package forge.mtga.forge;

import com.google.common.collect.ArrayListMultimap;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.event.GameEventAttackersDeclared;
import forge.game.event.GameEventBlockersDeclared;
import forge.game.event.GameEventCombatChanged;
import forge.game.event.GameEventLandPlayed;
import forge.game.event.GameEventPlayerPriority;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.event.GameEventSpellRemovedFromStack;
import forge.game.event.GameEventSpellResolved;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.player.GamePlayerUtil;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static forge.mtga.forge.AiActionPacer.Action.*;

/** Fixed events and bounded timing of the same waiter used by hosted Commander. */
public final class AiPacingFixture {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Card card(Player owner, String name) {
        return Card.fromPaperCard(forge.StaticData.instance().getCommonCards().getUniqueByName(name), owner);
    }

    private static void events(CardDb db) {
        var deck = new ForgeMatch.Seat("Human", Map.of("Plains", 60), Map.of());
        var room = ForgeMatch.multiplayer(db, "pacing", List.of(
                new ForgeMatch.Occupant(1, "human", deck, true), new ForgeMatch.Occupant(2, "ai", deck, false)));
        var humanSlot = new RegisteredPlayer(ForgeSmoke.deck("Human", deck.deck())).setPlayer(room.humanController(1).newLobbyPlayer());
        var aiSlot = new RegisteredPlayer(ForgeSmoke.deck("AI", deck.deck())).setPlayer(GamePlayerUtil.createAiPlayer("AI", 1, ""));
        Game game = new Match(new GameRules(GameType.Constructed), List.of(humanSlot, aiSlot), "Pacing fixture").createGame();
        Player human = game.getPlayers().stream().filter(p -> !p.getController().isAI()).findFirst().orElseThrow();
        Player ai = game.getPlayers().stream().filter(p -> p.getController().isAI()).findFirst().orElseThrow();
        var pacer = new AiActionPacer(AiPacing.Normal);
        var land = card(ai, "Plains");
        check(pacer.classify(game, new GameEventLandPlayed(ai.getView(), land.getView()), item -> false) == LAND, "AI land");
        check(pacer.classify(game, new GameEventLandPlayed(human.getView(), land.getView()), item -> true) == null, "Human land");
        check(pacer.classify(game, new GameEventPlayerPriority(ai.getView(), PhaseType.MAIN1, ai.getView()), item -> true) == null,
                "Routine AI priority must not be paced");

        var spell = card(ai, "Grizzly Bears").getFirstSpellAbility();
        spell.setActivatingPlayer(ai);
        game.getStack().add(spell);
        var cast = new GameEventSpellAbilityCast(spell, game.getStack().peek(), 0);
        var resolved = new GameEventSpellResolved(spell, false);
        var removed = new GameEventSpellRemovedFromStack(spell.getView());
        check(pacer.classify(game, cast, item -> false) == null
                && pacer.classify(game, resolved, item -> false) == null
                && pacer.classify(game, removed, item -> false) == null, "Hidden stack entries resolve without pacing");
        check(pacer.classify(game, cast, item -> true) == STACK
                && pacer.classify(game, cast, item -> true) == null, "Pace a visible AI stack entry once");
        var mana = land.getManaAbilities().get(0);
        mana.setActivatingPlayer(ai);
        check(pacer.classify(game, new GameEventSpellAbilityCast(mana.getView(), null, 0, ""), item -> true) == null,
                "Mana payment must not be paced");
        check(pacer.classify(game, resolved, item -> false) == null, "Wait for stack removal");
        check(pacer.classify(game, removed, item -> true) == RESOLUTION && pacer.classify(game, removed, item -> true) == null,
                "One resolution delay per stack entry");
        game.getStack().clear();
        repeatedTriggers(game, ai);

        var attacker = card(human, "Grizzly Bears");
        var blocker = card(ai, "Savannah Lions");
        var attacks = ArrayListMultimap.<GameEntity, Card>create();
        check(pacer.classify(game, new GameEventAttackersDeclared(ai, attacks), item -> true) == null, "No attackers");
        attacks.put(human, blocker);
        check(pacer.classify(game, new GameEventAttackersDeclared(ai, attacks), item -> true) == ATTACK, "AI attack");
        check(pacer.classify(game, new GameEventAttackersDeclared(human, attacks), item -> true) == null, "Human attack");
        var blocks = ArrayListMultimap.<Card, Card>create();
        blocks.put(attacker, attacker);
        pacer.classify(game, new GameEventBlockersDeclared(ai, Map.of(ai, blocks)), item -> true);
        check(pacer.classify(game, new GameEventCombatChanged(), item -> true) == null, "Unblocked sentinel");
        blocks.put(attacker, blocker);
        var declaration = new GameEventBlockersDeclared(ai, Map.of(ai, blocks));
        check(pacer.classify(game, declaration, item -> true) == null, "Do not pause before other defenders decide");
        pacer.classify(game, declaration, item -> true);
        check(pacer.classify(game, new GameEventCombatChanged(), item -> true) == BLOCK
                && pacer.classify(game, new GameEventCombatChanged(), item -> true) == null, "Coalesce block declarations");
        ai.concede();
        check(pacer.classify(game, new GameEventLandPlayed(PlayerView.get(ai), land.getView()), item -> true) == null,
                "Eliminated AI cannot schedule pacing");
    }

    private static void repeatedTriggers(Game game, Player ai) {
        var pacer = new AiActionPacer(AiPacing.Relaxed);
        var defenses = card(ai, "Flourishing Defenses");
        int[] stackTimes = {2500, 1875, 1406, 1055, 791, 0, 0};
        int[] resolutionTimes = {1250, 938, 703, 527, 396, 0, 0};
        for (int expected : stackTimes) {
            var response = addDefensesTrigger(game, defenses, ai);
            check(pacer.classify(game, new GameEventSpellAbilityCast(response.getSpellAbility(), response, 0), item -> true)
                    == STACK && pacer.delayMillis(STACK) == expected, "Duplicate trigger stack delay: " + expected);
        }
        for (int expected : resolutionTimes) {
            var item = game.getStack().peek();
            var ability = item.getSpellAbility();
            check(pacer.classify(game, new GameEventSpellResolved(ability, false), visible -> true) == null, "Pace after removal");
            game.getStack().remove(item);
            check(pacer.classify(game, new GameEventSpellRemovedFromStack(ability.getView()), visible -> true)
                    == RESOLUTION && pacer.delayMillis(RESOLUTION) == expected, "Duplicate trigger resolution delay: " + expected);
        }
        var secondBatch = addDefensesTrigger(game, defenses, ai);
        check(pacer.classify(game, new GameEventSpellAbilityCast(secondBatch.getSpellAbility(), secondBatch, 0), item -> true)
                == STACK && pacer.delayMillis(STACK) == stackTimes[0], "Same trigger starts at full delay after the stack clears");
        var anotherDefenses = addDefensesTrigger(game, card(ai, "Flourishing Defenses"), ai);
        check(pacer.classify(game, new GameEventSpellAbilityCast(anotherDefenses.getSpellAbility(), anotherDefenses, 0), item -> true)
                == STACK && pacer.delayMillis(STACK) == stackTimes[0], "A different source starts a new run");
        game.getStack().clear();
        System.out.println("AI repeated triggers: stack " + java.util.Arrays.toString(stackTimes)
                + " ms, resolution " + java.util.Arrays.toString(resolutionTimes) + " ms");
    }

    private static SpellAbilityStackInstance addDefensesTrigger(Game game, Card source, Player ai) {
        var ability = new SpellAbility.EmptySa(forge.game.ability.ApiType.Token, source, ai);
        ability.setTrigger(source.getTriggers().get(0));
        game.getStack().add(ability);
        return game.getStack().peek();
    }

    private static void timings() throws Exception {
        check(AiPacing.preference(null) == AiPacing.Normal && AiPacing.preference("Fast") == AiPacing.Fast, "Preference");
        for (AiPacing preset : AiPacing.values()) {
            var pacer = new AiActionPacer(preset);
            long before = System.nanoTime();
            pacer.pause(STACK, pacer.revision());
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before);
            check(elapsed >= preset.duration(STACK) - 2 && elapsed < preset.duration(STACK) + 1000, "Stack timing " + preset);
            check(preset.duration(LAND) <= 700 && preset.duration(LAND) <= preset.duration(STACK), "Short land delay");
            System.out.println("AI pacing fixture " + preset + " stack " + elapsed + "ms, land target " + preset.duration(LAND)
                    + "ms, resolution target " + preset.duration(RESOLUTION) + "ms");
        }
        for (boolean interrupt : new boolean[]{false, true}) {
            var pacer = new AiActionPacer(AiPacing.Relaxed);
            Thread waiter = new Thread(() -> pacer.pause(STACK, pacer.revision()));
            waiter.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (waiter.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) Thread.onSpinWait();
            check(waiter.getState() == Thread.State.TIMED_WAITING, "Pacer reached its wait");
            if (interrupt) waiter.interrupt(); else pacer.cancelWait();
            waiter.join(750);
            check(!waiter.isAlive(), interrupt ? "Shutdown releases wait" : "Concession or reconnect releases wait");
        }
        var pacer = new AiActionPacer(AiPacing.Relaxed);
        long stale = pacer.revision();
        pacer.cancelWait();
        long before = System.nanoTime();
        pacer.pause(STACK, stale);
        check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before) < 750, "Cancel before parking");
    }

    public static void main(String[] args) throws Exception {
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        events(new CardDb(CardDb.findDatabase(new File(args[1]))));
        timings();
        System.out.println("AI PACING FIXTURE OK");
    }
}
