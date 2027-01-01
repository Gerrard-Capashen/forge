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
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

/** One presentation clock per game, owned by its game thread. Socket threads can cancel a wait. */
final class AiActionPacer {
    enum Action { LAND, STACK, RESOLUTION, ATTACK, BLOCK }

    private static final double COPY_DELAY_FACTOR = 0.75;
    private static final int PACED_COPIES = 5;

    /** One untargeted trigger from a particular permanent and controller. */
    private record TriggerKey(int source, int trigger, int controller) {
        static TriggerKey of(SpellAbilityStackInstance item) {
            if (item == null || !item.isTrigger() || item.getSourceCard() == null || item.getActivatingPlayer() == null)
                return null;
            for (var ability = item.getSpellAbility(); ability != null; ability = ability.getSubAbility())
                if (ability.usesTargeting()) return null;
            return new TriggerKey(item.getSourceCard().getId(), item.getSpellAbility().getSourceTrigger(),
                    item.getActivatingPlayer().getId());
        }
    }

    private static final class TriggerRun {
        private TriggerKey previous;
        private int duplicates;

        int next(TriggerKey trigger) {
            duplicates = trigger != null && trigger.equals(previous) ? Math.min(PACED_COPIES, duplicates + 1) : 0;
            previous = trigger;
            return duplicates;
        }

        void clear() { next(null); }
    }

    private final AiPacing speed;
    private final AtomicLong revision = new AtomicLong();
    private final Set<Integer> visibleAiStack = new HashSet<>();
    private final TriggerRun arrivals = new TriggerRun();
    private final TriggerRun resolutions = new TriggerRun();
    private volatile Thread waiting;
    private boolean aiBlocks;
    private int resolvingAi = -1;
    private TriggerKey resolvingTrigger;
    private int scheduledDuplicates;

    AiActionPacer(AiPacing speed) { this.speed = speed; }

    long revision() { return revision.get(); }

    void cancelWait() {
        revision.incrementAndGet();
        LockSupport.unpark(waiting);
    }

    Action classify(Game game, GameEvent event, Predicate<SpellAbilityStackInstance> visibleStackItem) {
        scheduledDuplicates = 0;
        if (event instanceof GameEventTurnPhase) {
            aiBlocks = false;
            resolvingAi = -1;
            resolvingTrigger = null;
            arrivals.clear();
            resolutions.clear();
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
                    && ai(game, PlayerView.get(top.getActivatingPlayer()))) {
                resolvingAi = resolved.spell().getId();
                resolvingTrigger = TriggerKey.of(top);
            }
        } else if (event instanceof GameEventSpellRemovedFromStack removed) {
            arrivals.clear();
            if (removed.sa() == null) {
                visibleAiStack.clear();
                resolvingAi = -1;
                resolvingTrigger = null;
                resolutions.clear();
                return null;
            }
            int ability = removed.sa().getId();
            visibleAiStack.remove(ability);
            if (resolvingAi == ability) {
                scheduledDuplicates = resolutions.next(resolvingTrigger);
                if (!Objects.equals(resolvingTrigger, TriggerKey.of(game.getStack().peek()))) resolutions.clear();
                resolvingAi = -1;
                resolvingTrigger = null;
                return Action.RESOLUTION;
            }
            resolutions.clear();
        } else if (event instanceof GameEventSpellAbilityCast cast && cast.si() != null) {
            // A zone update can have already published the entry by the time Forge fires this event.
            for (SpellAbilityStackInstance item : game.getStack()) {
                if (item.getId() != cast.si().getId()) continue;
                if (ai(game, PlayerView.get(item.getActivatingPlayer())) && visibleStackItem.test(item)) {
                    if (!visibleAiStack.add(item.getSpellAbility().getId())) return null;
                    scheduledDuplicates = arrivals.next(TriggerKey.of(item));
                    resolutions.clear();
                    return Action.STACK;
                }
                arrivals.clear();
                resolutions.clear();
                break;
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

    int delayMillis(Action action) {
        int base = speed.duration(action);
        if (action != Action.STACK && action != Action.RESOLUTION || scheduledDuplicates == 0) return base;
        if (scheduledDuplicates >= PACED_COPIES) return 0;
        return (int) Math.round(base * Math.pow(COPY_DELAY_FACTOR, scheduledDuplicates));
    }

    void pause(Action action, long expectedRevision) {
        int milliseconds = delayMillis(action);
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
