package forge.mtga.forge;

import forge.game.Game;
import forge.game.event.GameEvent;
import forge.game.event.GameEventAttackersDeclared;
import forge.game.event.GameEventBlockersDeclared;
import forge.game.event.GameEventCombatChanged;
import forge.game.event.GameEventLandPlayed;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.event.GameEventSpellRemovedFromStack;
import forge.game.event.GameEventSpellResolved;
import forge.game.event.GameEventTurnPhase;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbilityStackInstance;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

/** One presentation clock per game, owned by its game thread. Socket threads can cancel a wait. */
final class AiActionPacer {
    enum Action { LAND, STACK, RESOLUTION, ATTACK, BLOCK }

    private final AiPacing speed;
    private final AtomicLong revision = new AtomicLong();
    private final Set<Integer> visibleAiStack = new HashSet<>();
    private volatile Thread waiting;
    private boolean aiBlocks;
    private int resolvingAi = -1;

    AiActionPacer(AiPacing speed) { this.speed = speed; }

    long revision() { return revision.get(); }

    void cancelWait() {
        revision.incrementAndGet();
        LockSupport.unpark(waiting);
    }

    Action classify(Game game, GameEvent event, Predicate<SpellAbilityStackInstance> visibleStackItem) {
        if (event instanceof GameEventTurnPhase) {
            aiBlocks = false;
            resolvingAi = -1;
        } else if (event instanceof GameEventBlockersDeclared blocks) {
            // An unblocked attacker is represented by an attacker-to-itself entry.
            aiBlocks |= ai(game, blocks.defendingPlayer()) && blocks.blockers().values().stream()
                    .flatMap(group -> group.entries().stream()).anyMatch(entry -> !entry.getKey().equals(entry.getValue()));
        } else if (event instanceof GameEventCombatChanged) {
            boolean completedBlocks = aiBlocks;
            aiBlocks = false;
            if (completedBlocks) return Action.BLOCK;
        } else if (event instanceof GameEventSpellResolved resolved) {
            SpellAbilityStackInstance top = game.getStack().peek();
            if (top != null && top.getSpellAbility().getId() == resolved.spell().getId()
                    && visibleAiStack.contains(resolved.spell().getId())
                    && ai(game, PlayerView.get(top.getActivatingPlayer()))) resolvingAi = resolved.spell().getId();
        } else if (event instanceof GameEventSpellRemovedFromStack removed) {
            if (removed.sa() == null) {
                visibleAiStack.clear();
                resolvingAi = -1;
                return null;
            }
            int ability = removed.sa().getId();
            visibleAiStack.remove(ability);
            if (resolvingAi == ability) {
                resolvingAi = -1;
                return Action.RESOLUTION;
            }
        } else if (event instanceof GameEventSpellAbilityCast cast && cast.si() != null) {
            // A zone update can have already published the entry by the time Forge fires this event.
            for (SpellAbilityStackInstance item : game.getStack()) {
                if (item.getId() == cast.si().getId() && ai(game, PlayerView.get(item.getActivatingPlayer()))
                        && visibleStackItem.test(item) && visibleAiStack.add(item.getSpellAbility().getId()))
                    return Action.STACK;
            }
        } else if (event instanceof GameEventLandPlayed land && ai(game, land.player())) {
            return Action.LAND;
        } else if (event instanceof GameEventAttackersDeclared attacks && !attacks.attackersMap().isEmpty()
                && ai(game, attacks.player())) {
            return Action.ATTACK;
        }
        return null;
    }

    private static boolean ai(Game game, PlayerView view) {
        var actor = view == null ? null : game.getPlayer(view);
        return actor != null && !actor.hasLost() && actor.getController().isAI();
    }

    void pause(Action action, long expectedRevision) {
        int milliseconds = speed.duration(action);
        if (milliseconds == 0 || revision.get() != expectedRevision) return;
        long started = System.nanoTime();
        long deadline = started + TimeUnit.MILLISECONDS.toNanos(milliseconds);
        waiting = Thread.currentThread();
        try {
            long remaining;
            while (!Thread.currentThread().isInterrupted() && revision.get() == expectedRevision
                    && (remaining = deadline - System.nanoTime()) > 0) {
                LockSupport.parkNanos(this, remaining);
            }
        } finally {
            waiting = null;
        }
        if (Boolean.getBoolean("mtga.pacingDiagnostics")) {
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            System.out.println("[mtga] AI pace " + action + " preset=" + speed + " target=" + milliseconds
                    + "ms elapsed=" + elapsed + "ms cancelled="
                    + (revision.get() != expectedRevision || Thread.currentThread().isInterrupted()));
        }
    }
}
