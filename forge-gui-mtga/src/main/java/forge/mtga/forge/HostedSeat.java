package forge.mtga.forge;

import com.wizards.mtga.gre.ClientMessageType;
import com.wizards.mtga.gre.ClientToGREMessage;
import com.wizards.mtga.gre.GREToClientMessage;
import com.wizards.mtga.gre.MatchGameRoomStateType;
import com.wizards.mtga.gre.MatchServiceToClientMessage;
import forge.mtga.net.MatchSession;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** A persistent human controller's Match Door session. Each downstream attachment is single-use. */
public final class HostedSeat extends MatchSession {
    private static final System.Logger LOG = System.getLogger(HostedSeat.class.getName());
    private static final int DECISION_STATUS_FIELD = 51095;
    private final ForgeBackend backend;
    private final ScheduledExecutorService timer;
    private final LongSupplier clock;
    private final long grace;
    private MatchSession attachment;
    private ScheduledFuture<?> expiry;
    private long disconnectedAt;
    private boolean started, ready, terminal;
    private GREToClientMessage greeting, prompt;
    private int replied, projectedState;
    private boolean awaitingCombatSettings;
    private int displayStatus = -1;

    public HostedSeat(ForgeBackend backend, ScheduledExecutorService timer, Duration grace, LongSupplier clock) {
        if (grace.isNegative() || grace.isZero()) throw new IllegalArgumentException("Positive reconnect grace required");
        this.backend = backend;
        this.timer = timer;
        this.clock = clock;
        this.grace = grace.toNanos();
        backend.enableHosting(this);
    }

    public synchronized boolean attach(MatchSession connection, ClientToGREMessage connect) {
        expireIfDue();
        if (terminal || attachment != null || !connect.hasConnectReq()) return false;
        if (expiry != null) expiry.cancel(false);
        expiry = null;
        attachment = connection;
        displayStatus = -1;
        LOG.log(System.Logger.Level.INFO, "Private seat {0} {1}", backend.hostedSeatNumber(), started ? "reattached" : "joined");
        if (!started) {
            started = ready = true;
            backend.onConnect(this, connect);
        } else {
            backend.requestReattach();
        }
        return true;
    }

    public synchronized void detach(MatchSession connection) {
        if (attachment != connection) return;
        attachment = null;
        ready = false;
        if (terminal) return;
        LOG.log(System.Logger.Level.INFO, "Private seat {0} disconnected; reconnect grace started", backend.hostedSeatNumber());
        disconnectedAt = clock.getAsLong();
        expiry = timer.schedule(this::expireIfDue, grace, TimeUnit.NANOSECONDS);
        backend.requestDecisionStatus();
    }

    /** Takes the same lock as attach. The deadline wins at equality, including before the timer callback runs. */
    synchronized void expireIfDue() {
        if (expiry == null || attachment != null || terminal || clock.getAsLong() - disconnectedAt < grace) return;
        expiry.cancel(false);
        expiry = null;
        terminal = true;
        LOG.log(System.Logger.Level.INFO, "Private seat {0} reconnect grace expired", backend.hostedSeatNumber());
        backend.hostedConcede();
    }

    public synchronized boolean receive(MatchSession connection, ClientToGREMessage msg) {
        if (terminal || attachment != connection) return false;
        if (!ready && msg.getType() != ClientMessageType.ClientMessageType_ConcedeReq) return false;
        switch (msg.getType()) {
            case ClientMessageType_ConcedeReq -> {
                terminal = true;
                backend.hostedConcede();
            }
            case ClientMessageType_SetSettingsReq -> {
                backend.onClientMessage(this, msg);
                if (awaitingCombatSettings && prompt != null) {
                    awaitingCombatSettings = false;
                    sendGre(prompt.toBuilder().setGameStateId(projectedState));
                }
            }
            default -> {
                // Arena sends Undo with respId zero. Its state ID is unique to this undoable offer.
                boolean nativeUndo = msg.getType() == ClientMessageType.ClientMessageType_UndoReq && msg.getRespId() == 0;
                if (awaitingCombatSettings || prompt == null || replied == prompt.getMsgId()
                        || (!nativeUndo && msg.getRespId() != prompt.getMsgId())
                        || msg.getGameStateId() != prompt.getGameStateId() || !answers(prompt, msg.getType())
                        || !validOfferedAction(prompt, msg)) return false;
                replied = prompt.getMsgId();
                if (nativeUndo) msg = msg.toBuilder().setRespId(replied).build();
                backend.onClientMessage(this, msg);
            }
        }
        return true;
    }

    private static boolean validOfferedAction(GREToClientMessage prompt, ClientToGREMessage reply) {
        if (!prompt.hasActionsAvailableReq() || reply.getType() != ClientMessageType.ClientMessageType_PerformActionResp) return true;
        if (!reply.hasPerformActionResp() || reply.getPerformActionResp().getActionsCount() != 1) return false;
        var requested = reply.getPerformActionResp().getActions(0);
        return prompt.getActionsAvailableReq().getActionsList().stream().anyMatch(offer ->
                offer.getActionType() == requested.getActionType() && offer.getInstanceId() == requested.getInstanceId()
                        && offer.getAbilityGrpId() == requested.getAbilityGrpId());
    }

    private static boolean answers(GREToClientMessage p, ClientMessageType type) {
        if (type == ClientMessageType.ClientMessageType_UndoReq) return p.getAllowUndo();
        if (type == ClientMessageType.ClientMessageType_CancelActionReq) return switch (p.getType()) {
            case GREMessageType_SelectTargetsReq, GREMessageType_GroupReq, GREMessageType_SelectNReq,
                 GREMessageType_OptionalActionMessage, GREMessageType_SelectReplacementReq, GREMessageType_NumericInputReq,
                 GREMessageType_CastingTimeOptionsReq, GREMessageType_PayCostsReq, GREMessageType_DistributionReq,
                 GREMessageType_OrderReq -> true;
            default -> false;
        };
        return switch (p.getType()) {
            case GREMessageType_ActionsAvailableReq -> type == ClientMessageType.ClientMessageType_PerformActionResp;
            case GREMessageType_DeclareAttackersReq -> type == ClientMessageType.ClientMessageType_DeclareAttackersResp
                    || type == ClientMessageType.ClientMessageType_SubmitAttackersReq;
            case GREMessageType_DeclareBlockersReq -> type == ClientMessageType.ClientMessageType_DeclareBlockersResp
                    || type == ClientMessageType.ClientMessageType_SubmitBlockersReq;
            case GREMessageType_SelectTargetsReq -> type == ClientMessageType.ClientMessageType_SelectTargetsResp
                    || type == ClientMessageType.ClientMessageType_SubmitTargetsReq;
            case GREMessageType_PayCostsReq -> type == ClientMessageType.ClientMessageType_EffectCostResp
                    || type == ClientMessageType.ClientMessageType_SelectNResp
                    || type == ClientMessageType.ClientMessageType_PerformActionResp
                    || type == ClientMessageType.ClientMessageType_PerformAutoTapActionsResp;
            case GREMessageType_OptionalActionMessage -> type == ClientMessageType.ClientMessageType_OptionalActionResp;
            default -> p.getType().name().endsWith("Req") && type.name().equals(
                    p.getType().name().replace("GREMessageType_", "ClientMessageType_").replaceFirst("Req$", "Resp"));
        };
    }

    synchronized void terminal() {
        terminal = true;
        decisionFinished();
        if (expiry != null) expiry.cancel(false);
        expiry = null;
    }

    @Override public synchronized void send(MatchServiceToClientMessage.Builder message, int requestId) {
        if (terminal && message.hasGreToClientEvent()) {
            var event = message.getGreToClientEventBuilder();
            var publicFrames = event.getGreToClientMessagesList().stream().filter(gre ->
                    gre.getType() == com.wizards.mtga.gre.GREMessageType.GREMessageType_GameStateMessage
                            || gre.getType() == com.wizards.mtga.gre.GREMessageType.GREMessageType_IntermissionReq
                            || gre.getUnknownFields().hasField(DECISION_STATUS_FIELD)).toList();
            if (publicFrames.isEmpty()) return;
            event.clearGreToClientMessages().addAllGreToClientMessages(publicFrames);
        }
        if (message.hasGreToClientEvent()) {
            for (GREToClientMessage gre : message.getGreToClientEvent().getGreToClientMessagesList()) {
                switch (gre.getType()) {
                    case GREMessageType_ConnectResp -> greeting = gre;
                    case GREMessageType_GameStateMessage -> projectedState = gre.getGameStateId();
                    case GREMessageType_ActionsAvailableReq, GREMessageType_MulliganReq, GREMessageType_DeclareAttackersReq,
                         GREMessageType_DeclareBlockersReq, GREMessageType_AssignDamageReq,
                         GREMessageType_SelectTargetsReq, GREMessageType_GroupReq,
                         GREMessageType_SelectNReq, GREMessageType_OptionalActionMessage, GREMessageType_SelectReplacementReq,
                         GREMessageType_NumericInputReq, GREMessageType_CastingTimeOptionsReq, GREMessageType_PayCostsReq,
                         GREMessageType_DistributionReq, GREMessageType_OrderReq, GREMessageType_ChooseStartingPlayerReq -> {
                        if (!terminal) prompt = gre;
                    }
                    default -> { }
                }
            }
        }
        if (ready && attachment != null) attachment.send(message, requestId);
    }

    /** Called only by Forge's game thread, at a decision boundary or phase transition. */
    synchronized void resync(Supplier<GREToClientMessage.Builder> snapshot) {
        if (attachment == null || ready || terminal || greeting == null) return;
        GREToClientMessage.Builder state = snapshot.get();
        ready = true;
        boolean unanswered = prompt != null && replied != prompt.getMsgId();
        // Arena creates these workflows with the current battlefield holder. Its post-scene
        // settings request follows holder setup, so keep the combat request out of the initial batch.
        awaitingCombatSettings = unanswered && (prompt.hasDeclareAttackersReq() || prompt.hasDeclareBlockersReq()
                || prompt.hasAssignDamageReq());
        if (!unanswered || awaitingCombatSettings) {
            sendGre(greeting.toBuilder(), state);
        } else {
            sendGre(greeting.toBuilder(), state, prompt.toBuilder().setGameStateId(state.getGameStateId()));
        }
        sendRoomState(MatchGameRoomStateType.MatchGameRoomStateType_Playing, backend.hostedMatchId());
    }

    /** A reply may have been queued before the game thread replaced its request. */
    synchronized boolean isCurrentReply(ClientToGREMessage reply) {
        return !terminal && prompt != null && replied == prompt.getMsgId()
                && reply.getRespId() == prompt.getMsgId() && reply.getGameStateId() == prompt.getGameStateId();
    }

    synchronized GREToClientMessage.Builder retryWithoutUndo() {
        return terminal || prompt == null ? null : prompt.toBuilder().setAllowUndo(false);
    }

    synchronized void decisionFinished() {
        prompt = null;
        awaitingCombatSettings = false;
    }

    synchronized boolean hasPendingDecision() { return prompt != null; }

    /** Public presentation only. No request type, payload, or game-state ID is exposed. */
    synchronized int publicDecisionStatus() {
        if (terminal) return 0;
        int choice = prompt == null || replied == prompt.getMsgId() ? 0 : prompt.hasActionsAvailableReq() ? 1 : 2;
        return choice | (expiry == null ? 0 : 4);
    }

    synchronized void sendDecisionStatus(int status) {
        if (!ready || attachment == null || displayStatus == status) return;
        displayStatus = status;
        // A private extension on the envelope cannot be supplied by a player through relayUi.
        sendGre(GREToClientMessage.newBuilder()
                .setType(com.wizards.mtga.gre.GREMessageType.GREMessageType_UIMessage)
                .setUiMessage(com.wizards.mtga.gre.UIMessage.getDefaultInstance())
                .mergeUnknownFields(com.google.protobuf.UnknownFieldSet.newBuilder()
                        .addField(DECISION_STATUS_FIELD, com.google.protobuf.UnknownFieldSet.Field.newBuilder().addVarint(status).build())
                        .build()));
    }

    @Override public synchronized void close() {
        terminal();
        if (attachment != null) attachment.close();
        attachment = null;
        ready = false;
    }
}
