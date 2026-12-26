package forge.mtga.forge;

import com.google.common.eventbus.Subscribe;
import com.wizards.mtga.gre.Action;
import com.wizards.mtga.gre.ActionType;
import com.wizards.mtga.gre.ClientMessageType;
import com.wizards.mtga.gre.ClientToGREMessage;
import com.wizards.mtga.gre.ConnectionStatus;
import com.wizards.mtga.gre.GREMessageType;
import com.wizards.mtga.gre.GREToClientMessage;
import com.wizards.mtga.gre.GameStateMessage;
import com.wizards.mtga.gre.MatchGameRoomStateType;
import com.wizards.mtga.gre.MulliganOption;
import com.wizards.mtga.gre.ParameterType;
import com.wizards.mtga.gre.PromptParameter;
import forge.ai.LobbyPlayerAi;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.card.CardStateName;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.event.GameEvent;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.player.PlayerCollection;
import forge.game.ability.AbilityUtils;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.LobbyPlayer;
import forge.mtga.net.GameBackend;
import forge.mtga.net.MatchSession;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Predicate;

/**
 * One human seat of a Forge game driven through the MTGA Match Door: this client is seat 1, its opponent (Forge AI or
 * the other human's backend of the same {@link ForgeMatch}) is seat 2.
 * The Forge game runs on its own thread; the human's decisions block it until the client answers.
 */
public final class ForgeBackend implements GameBackend {
    private static final String DEFAULT_MATCH_ID = "local-match-1";

    // prompt ids from the client card DB (table Prompts -> Localizations_enUS)
    private static final int PROMPT_MULLIGAN = 34, PROMPT_TARGETS = 1041, PROMPT_DISCARD = 14, PROMPT_CHOOSE_MODES = 83,
            PROMPT_X = 51, PROMPT_ORDER = 42, PROMPT_PAY_2_LIFE = 2233, PROMPT_PAY_N_LIFE = 8167, PROMPT_CHOOSE_CARD = 2428,
            PROMPT_CHOOSE_TWO = 193, PROMPT_SACRIFICE = 1029, PROMPT_EXPLORE = 115,
            PROMPT_RETURN_CREATURE = 1422;

    private final CardDb db;
    private final AbilityMap abilities;
    private final ForgeMatch room;
    private final int index;
    private final ForgeMatch.Seat seat;
    private final String matchId;

    private volatile MatchSession session;
    private HostedSeat hosted;
    private static final ClientToGREMessage REATTACH = ClientToGREMessage.newBuilder().build();
    private static final ClientToGREMessage HOSTED_CONCESSION = ClientToGREMessage.newBuilder()
            .setType(ClientMessageType.ClientMessageType_ConcedeReq).build();
    private static final ClientToGREMessage INVALIDATED_DECISION = ClientToGREMessage.newBuilder().build();

    boolean defersHostedConcession() {
        return hosted != null && castPoint != null && undoable(castPoint);
    }

    void enableHosting(HostedSeat seat) {
        if (session != null || hosted != null || room.roster() == null)
            throw new IllegalStateException("Hosted seats must be bound before the match starts");
        hosted = seat;
    }

    String hostedMatchId() { return matchId; }

    int hostedSeatNumber() { return index + 1; }

    void requestReattach() { room.wakeHostedViews(); }

    void requestDecisionStatus() { room.wakeDecisionStatus(); }

    void wakeHostedView() { if (hosted != null) inbox.offer(REATTACH); }

    void refreshHostedView() {
        if (hosted != null && introSent && !human.hasLost()) hosted.resync(() -> gameState(sync.full(sync.info())));
    }

    boolean isHosted() { return hosted != null; }

    boolean hasPendingHostedDecision() { return hosted != null && hosted.hasPendingDecision(); }

    int publicDecisionStatus() { return hosted == null ? 0 : hosted.publicDecisionStatus(); }

    void sendDecisionStatus(int[] logicalStatus) {
        if (hosted == null || !introSent) return;
        int projected = 0;
        for (int offset = 0; offset < logicalStatus.length; offset++)
            projected |= logicalStatus[(index + offset) % logicalStatus.length] << (offset * 3);
        hosted.sendDecisionStatus(projected);
    }

    void retireHostedSeat() { if (hosted != null) hosted.terminal(); }

    void closeHostedSeat() { if (hosted != null) hosted.close(); }

    void publishHostedLoss() {
        if (human.hasLost()) hosted.terminal();
        if (introSent) sendDiff(false, false);
    }

    void hostedConcede() {
        concedeAsked = true;
        wakeConcede();
        room.conceded(this);
    }

    private boolean hostedPlayerLeft() { return hosted != null && human != null && human.hasLost(); }
    private final ClientSettings settings = new ClientSettings();
    private com.wizards.mtga.gre.ProtoVersion protoVer = com.wizards.mtga.gre.ProtoVersion.forNumber(0);
    private final LinkedBlockingQueue<ClientToGREMessage> inbox = new LinkedBlockingQueue<>();
    private Game game;
    private Player human, opponent;
    /** The client left (set on a Netty thread). */
    private volatile boolean disconnected;
    private StateSync sync;
    /** Card name -> the GrpId this client shows it with (its chosen printings win over the opponent's). */
    private Map<String, Integer> view = Map.of();
    /** The winning team of each game of the match so far (0 = draw). */
    private final List<Integer> gameWinners = new ArrayList<>();
    private boolean introSent, playStageSent;
    private final Runnable publishSettledStaticState = this::publishSettledStaticState;
    /** A game of this match reached this client (unlike introSent, never reset between games): leaving from here on concedes. */
    private volatile boolean played;
    /** This seat's keep/mulligan question is out and unanswered (the second seat's goes out with the opening state). */
    private boolean mulliganAsked;
    /** While Forge redraws a mulligan hand, send one diff at the next prompt instead of one per card move. */
    private boolean batching;
    private int mulligans;
    /** offered action key -> Forge ability, for the last ActionsAvailableReq. */
    private final Map<String, SpellAbility> offered = new HashMap<>();
    /** The mana abilities of each offer's auto-tap preview; the chosen one is tapped for real before Forge pays the rest. */
    private final Map<String, List<SpellAbility>> offeredTaps = new HashMap<>();
    private List<SpellAbility> pendingTaps;
    /** Color each previewed source pays with (dual lands etc. must make that color when pre-tapped). */
    private final Map<String, Map<SpellAbility, String>> offeredTapColors = new HashMap<>();
    private Map<SpellAbility, String> pendingTapColors;
    /** Cards castable from exile/graveyard (instance id -> actions), shown next to the hand via GameStateMessage.actions. */
    private final Map<Integer, List<Action>> otherZoneActions = new LinkedHashMap<>();
    private static final ClientToGREMessage POISON = ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_None).build();
    private static final ClientToGREMessage CONCEDE_WAKE = ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_None).build();
    /** This seat's client sent ConcedeReq (read by the game thread, see ForgeMatch.applyConcessions). */
    private volatile boolean concedeAsked;
    /** The concession asked for the whole match (ConcedeReq scope Match; the client offers it between games), not just this game. */
    private volatile boolean concedeMatchAsked;

    public ForgeBackend(CardDb db, Map<String, Integer> humanDeck, Map<String, Integer> aiDeck) {
        this(db, new forge.mtga.MatchSetup(DEFAULT_MATCH_ID, humanDeck, aiDeck, Map.of(), "Forge AI"));
    }

    /** A human (seat 1) against Forge's AI. */
    public ForgeBackend(CardDb db, forge.mtga.MatchSetup setup) {
        this(db, new ForgeMatch(db, setup.matchId() == null ? DEFAULT_MATCH_ID : setup.matchId()), 0,
                new ForgeMatch.Seat(System.getProperty("mtga.name", "Forge Player"), setup.humanDeck(), setup.grpOverrides(), setup.humanSideboard(), setup.humanCompanion(), setup.humanCommanders()));
        room.setGamesToWin(setup.gamesToWin());
        room.setMomir(setup.momir());
        room.setCommanderGame(setup.commander());
        room.addAi(1, new ForgeMatch.Seat("Opponent", setup.aiDeck(), Map.of(), Map.of(), setup.aiCompanion(), setup.aiCommanders(), setup.aiSchemes(), setup.aiLife()), setup.aiName() == null ? "Forge AI" : setup.aiName());
        this.onResult = setup.onResult();
    }

    /** Told once whether the human won the game (event matches count wins and losses). */
    private java.util.function.Consumer<Boolean> onResult;

    /** Told once how the match ended for this seat: "win", "loss" or "draw" (online matches report it to the coordinator). */
    private volatile java.util.function.Consumer<String> outcomeListener;

    public void setOutcomeListener(java.util.function.Consumer<String> l) { outcomeListener = l; }

    /** This seat's quest counters (QuestMetrics), handed over once when the match ends; by default to the registry the Front Door reads. */
    private final QuestMetrics metrics = new QuestMetrics();
    private volatile java.util.function.Consumer<com.google.gson.JsonObject> metricsListener;

    /** Where this seat's quest counters go when the match ends (the host sends its guest's seat over the peer link). */
    public void setMetricsListener(java.util.function.Consumer<com.google.gson.JsonObject> l) { metricsListener = l; }

    private void tellOutcome(String outcome) {
        java.util.function.Consumer<com.google.gson.JsonObject> ml = metricsListener;
        metricsListener = null;
        if (ml != null) {
            com.google.gson.JsonObject m = metrics.toJson();
            m.addProperty("MatchPlayed", 1);
            if ("win".equals(outcome)) m.addProperty("MatchWon", 1);
            ml.accept(m);
        }
        java.util.function.Consumer<String> l = outcomeListener;
        outcomeListener = null;
        if (l != null) l.accept(outcome);
    }

    /** One human seat of {@code room}; add the other seat (a second backend or {@link ForgeMatch#addAi}) before the clients connect. */
    public ForgeBackend(CardDb db, ForgeMatch room, int index, ForgeMatch.Seat seat) {
        this.db = db;
        this.abilities = new AbilityMap(db);
        this.room = room;
        this.index = index;
        this.seat = seat;
        this.matchId = room.matchId();
        this.metricsListener = m -> QuestMetrics.publish(matchId, m);
        room.addHuman(index, this, seat);
    }

    // ---- transport callbacks (Netty threads) --------------------------------------------------------------------

    @Override
    public synchronized void onConnect(MatchSession s, ClientToGREMessage connectReq) {
        if (session != null) return;       // reconnects are not supported yet
        session = s;
        protoVer = connectReq.getConnectReq().getProtoVer();
        settings.merge(connectReq.getConnectReq().getDefaultSettings());
        System.out.println("[mtga] default settings: " + settings);
        room.ready(this);
    }

    @Override
    public void onClientMessage(MatchSession s, ClientToGREMessage msg) {
        forge.mtga.net.Capture.log("CLIENT -> " + forge.mtga.net.Capture.flat(msg, 1200));
        switch (msg.getType()) {
            case ClientMessageType_ConcedeReq -> {
                if (msg.getConcedeReq().getScope() == com.wizards.mtga.gre.MatchScope.MatchScope_Match) concedeMatchAsked = true;
                concedeAsked = true;            // at once, whoever the game waits for (see ForgeMatch.conceded)
                inbox.add(msg);
                room.conceded(this);
            }
            case ClientMessageType_MulliganResp, ClientMessageType_PerformActionResp,
                 ClientMessageType_DeclareAttackersResp, ClientMessageType_SubmitAttackersReq,
                 ClientMessageType_DeclareBlockersResp, ClientMessageType_SubmitBlockersReq,
                 ClientMessageType_SelectTargetsResp, ClientMessageType_SubmitTargetsReq, ClientMessageType_CancelActionReq,
                 ClientMessageType_GroupResp, ClientMessageType_SelectNResp, ClientMessageType_OptionalActionResp, ClientMessageType_SelectReplacementResp,
                 ClientMessageType_NumericInputResp, ClientMessageType_DistributionResp, ClientMessageType_OrderResp, ClientMessageType_CastingTimeOptionsResp,
                 ClientMessageType_EffectCostResp, ClientMessageType_EnterSideboardingReq, ClientMessageType_SubmitDeckResp,
                 ClientMessageType_ChooseStartingPlayerResp, ClientMessageType_PerformAutoTapActionsResp,
                 ClientMessageType_UndoReq, ClientMessageType_AssignDamageResp -> inbox.add(msg);
            case ClientMessageType_SetSettingsReq -> {
                settings.merge(msg.getSetSettingsReq().getSettings(), msg.getSetSettingsReq().getTurnNumber());
                System.out.println("[mtga] settings now: " + settings);
                sendSettings(s);
            }
            case ClientMessageType_UIMessage -> room.relayUi(this, msg.getUiMessage());
            default -> forge.mtga.net.Capture.log("UNHANDLED client message " + msg.getType());
        }
    }

    /** The current settings to the client (SetSettingsResp; the client also takes it unasked, e.g. when a transient stop is spent). */
    private void sendSettings() {
        MatchSession s = session;
        if (s != null) sendSettings(s);
    }

    private void sendSettings(MatchSession s) {
        GREToClientMessage.Builder resp = GREToClientMessage.newBuilder().setType(GREMessageType.GREMessageType_SetSettingsResp)
                .addSystemSeatIds(StateSync.HUMAN_SEAT).setGameStateId(sync == null ? 0 : sync.lastStateId());
        resp.getSetSettingsRespBuilder().setSettings(settings.toMessage());
        s.sendGre(resp);
    }

    @Override
    public void onDisconnect(MatchSession s) {
        disconnected = true;
        if (played) concedeByLeaving();
        inbox.add(POISON);
        room.seatLeft(this);
    }

    /**
     * This seat's client left a started match that has no result yet: that concedes it. Online, the coordinator only confirms the
     * opponent's win when this seat reports the loss too (otherwise a host that quits leaves its guest's win unconfirmed). Quest
     * counters are dropped: leaving a match does not count as playing one.
     */
    private void concedeByLeaving() {
        java.util.function.Consumer<String> l = outcomeListener;
        outcomeListener = null;
        metricsListener = null;
        if (l == null) return;                 // the match already ended, or this seat reports nothing (a bot match)
        System.out.println("[mtga] match " + matchId + ": this player's client left mid-match, reporting a loss");
        l.accept("loss");
    }

    /** The other seat's client left: a pending decision here must end too. */
    void wake() { inbox.add(POISON); }

    /** The other seat conceded: a pending decision here ends the game now (the concession is applied on the game thread). */
    void wakeConcede() { inbox.add(CONCEDE_WAKE); }

    /** A game concession is spent once the game is over (its message may sit unread when the other seat's turn ended the game): it must not reach the sideboard screen. */
    void clearConcessions() {
        concedeAsked = concedeMatchAsked = false;
        inbox.removeIf(m -> m == CONCEDE_WAKE || m.getType() == ClientMessageType.ClientMessageType_ConcedeReq);
    }

    boolean concedeAsked() { return concedeAsked; }

    /** In a best of three, a game concession only loses that game; this says the seat gave up the match. */
    boolean concedeMatchAsked() { return concedeMatchAsked; }

    Player player() { return human; }

    /** An emote (or pet gesture) the opponent's client sent, passed on to this seat's client; it draws it on the opponent's side. */
    void deliverUi(Player sender, com.wizards.mtga.gre.UIMessage ui) {
        MatchSession s = session;
        if (s == null || sync == null || sender == null) return;
        GREToClientMessage.Builder m = GREToClientMessage.newBuilder().setType(GREMessageType.GREMessageType_UIMessage)
                .addSystemSeatIds(StateSync.HUMAN_SEAT).setGameStateId(sync == null ? 0 : sync.lastStateId());
        m.setUiMessage(ui.toBuilder().clearSeatIds().addSeatIds(sync.seatOf(sender)));
        s.sendGre(m);
    }

    LobbyPlayer newLobbyPlayer() { return new MtgaLobbyPlayer(seat.name()); }

    // ---- game thread -------------------------------------------------------------------------------------------

    /** The shared game exists (game thread, before it starts): this seat plays {@code me} against {@code opp}. */
    /** The companion the deck declared (null: none); set by ForgeMatch before each game. */
    private volatile String declaredCompanion;

    void setDeclaredCompanion(String name) { declaredCompanion = name; }

    void bind(Game g, Player me, List<Player> logicalPlayers, Map<String, Integer> grpByName, StateSync.GameInfoSupplier info) {
        game = g;
        human = me;
        opponent = logicalPlayers.get((logicalPlayers.indexOf(me) + 1) % logicalPlayers.size());
        view = grpByName;
        // a later game of a best-of-three starts from a clean slate, but the client keeps counting message ids
        introSent = playStageSent = batching = mulliganAsked = false;
        // a game concession of the last game is spent (its message may still sit unread when the AI's turn ended the game)
        clearConcessions();
        mulligans = 0;
        offered.clear();
        offeredTaps.clear();
        pendingTaps = null;
        offeredTapColors.clear();
        pendingTapColors = null;
        otherZoneActions.clear();
        StateSync previous = sync;
        settings.setTurnSupplier(() -> Math.max(0, game.getPhaseHandler().getTurn()));      // the client's TurnInfo.turnNumber
        sync = new StateSync(game, human, logicalPlayers, db, grpByName, matchId);
        if (hosted != null && logicalPlayers.size() > 2) sync.enableSpectators();
        sync.setInfo(info);
        if (previous != null) sync.continueFrom(previous);
        // games 2 and 3 start with the earlier games' results: the client rebuilds its win pips from every GameInfo it gets
        List<com.wizards.mtga.gre.ResultSpec> played = new ArrayList<>();
        for (int w : gameWinners) played.add(resultSpec(com.wizards.mtga.gre.MatchScope.MatchScope_Game, w));
        sync.setPlayedResults(played);
        sync.setAbilityResolver(sa -> {
            Card host = sa == null ? null : StateSync.visibleSource(sa.getHostCard());
            return host == null ? 0 : abilities.abilityId(sa, grp(host));
        });
        metrics.bind(me.getView());
        if (!room.usesSharedPresentation()) game.subscribeToEvents(new Object() {
            @Subscribe public void on(GameEvent ev) { publishGameEvent(ev); }
        });
    }

    private int grp(Card c) { return sync != null ? sync.grpIdOf(c) : db.grpId(c.getName()); }

    /** Test/debug aid: Forge card name behind an instance id. */
    /** SelfPlay: may the human look at this library card (Xanathar's top card)? */
    public boolean humanMayLookForTest(int iid) {
        Card c = sync == null ? null : sync.card(iid);
        return c != null && c.isInZone(ZoneType.Library) && c.mayPlayerLook(human);
    }

    /** SelfPlay rigs: what the human controls now. */
    public List<Card> humanBattlefieldForTest() { return human == null ? List.of() : new ArrayList<>(human.getCardsIn(ZoneType.Battlefield)); }

    public String debugName(int iid) {
        Card c = sync == null ? null : sync.card(iid);
        forge.game.spellability.SpellAbilityStackInstance si = c == null && sync != null ? sync.stackItem(iid) : null;
        if (si != null) return "ability of " + si.getSourceCard() + ": " + si.getSpellAbility().getDescription() + " trigger=" + si.isTrigger();
        return c == null ? "?" + iid : c.getName() + (c.isToken() ? " (token)" : "") + " in " + c.getZone();
    }

    private int iid(Card c) { return sync.iid(c); }

    /** The game on the Forge side is over: report it; {@code matchOver} also ends the match, else the sideboarding that follows is {@link #sideboard}. */
    void sendGameEnd(boolean matchOver) {
        boolean draw = game.getOutcome().isDraw();
        int winnerSeat = 0;
        if (!draw) {
            var winner = game.getOutcome().getWinningLobbyPlayer();
            for (int seatId = 1; sync.player(seatId) != null; seatId++) {
                if (sync.player(seatId).getLobbyPlayer() == winner) winnerSeat = seatId;
            }
        }
        gameWinners.add(winnerSeat);
        sendResults(matchOver, true, matchWinner());
        if (!matchOver) return;
        int winner = matchWinner();
        java.util.function.Consumer<Boolean> cb = onResult;
        onResult = null;
        if (cb != null) cb.accept(winner == 0 ? null : winner == StateSync.HUMAN_SEAT);   // null = a draw
        tellOutcome(winner == 0 ? "draw" : winner == StateSync.HUMAN_SEAT ? "win" : "loss");
    }

    /** Team that won the match: the one with enough game wins, else (a concession, a run of draws) the last game's winner; 0 = draw. */
    private int matchWinner() {
        int[] wins = new int[5];
        for (int w : gameWinners) wins[w]++;
        int need = room.gamesToWin();
        for (int seat = 1; sync.player(seat) != null; seat++) if (wins[seat] >= need) return seat;
        return gameWinners.isEmpty() ? 0 : gameWinners.get(gameWinners.size() - 1);
    }

    /** The client conceded while sideboarding: the match is lost now. */
    private void concedeBetweenGames() {
        sendResults(true, false, StateSync.AI_SEAT);
        java.util.function.Consumer<Boolean> cb = onResult;
        onResult = null;
        if (cb != null) cb.accept(false);
        tellOutcome("loss");
    }

    /** The other seat conceded or left while both sideboarded: this seat wins the match. */
    void matchWonByForfeit() {
        if (disconnected || session == null || sync == null) return;
        sendResults(true, false, StateSync.HUMAN_SEAT);
        java.util.function.Consumer<Boolean> cb = onResult;
        onResult = null;
        if (cb != null) cb.accept(true);
        tellOutcome("win");
    }

    /** The game thread died: when the opponent's client left, this seat wins by forfeit; otherwise nothing more can be sent. */
    void matchAborted() {
        if (disconnected || session == null || sync == null || !introSent) return;
        boolean opponentLeft = room.opponentLeft(this);
        if (opponentLeft) {
            gameWinners.add(StateSync.HUMAN_SEAT);
            sendResults(true, false, StateSync.HUMAN_SEAT);
            tellOutcome("win");
        }
    }

    /**
     * Reports the games played so far (and the match with {@code winningTeam} when {@code matchOver}). Between games it ends
     * with an IntermissionReq that offers the sideboard screen; the match's end also closes the room.
     */
    private void sendResults(boolean matchOver, boolean withStateDiff, int winningTeam) {
        List<com.wizards.mtga.gre.ResultSpec> results = new ArrayList<>();
        for (int w : gameWinners) results.add(resultSpec(com.wizards.mtga.gre.MatchScope.MatchScope_Game, w));
        List<com.wizards.mtga.gre.ResultSpec> games = new ArrayList<>(results);
        if (matchOver) results.add(resultSpec(com.wizards.mtga.gre.MatchScope.MatchScope_Match, winningTeam));
        sync.setResults(results, matchOver ? com.wizards.mtga.gre.MatchState.MatchState_MatchComplete : com.wizards.mtga.gre.MatchState.MatchState_GameComplete);
        GameStateMessage.Builder d = withStateDiff ? sync.diff(false) : sync.diff(false, true);
        GREToClientMessage.Builder inter = req(GREMessageType.GREMessageType_IntermissionReq);
        // the end screen shows the winner: the match's (a forfeit after a lost game still wins it), else the game just decided
        inter.getIntermissionReqBuilder().setResult(matchOver ? resultSpec(com.wizards.mtga.gre.MatchScope.MatchScope_Game, winningTeam) : games.get(games.size() - 1));
        if (!matchOver) {
            inter.getIntermissionReqBuilder().addOptions(com.wizards.mtga.gre.UserOption.newBuilder()
                    .setResponseType(ClientMessageType.ClientMessageType_EnterSideboardingReq));
        }
        if (d != null) session.sendGre(gameState(d), inter);
        else session.sendGre(inter);
        if (!matchOver) return;

        com.wizards.mtga.gre.MatchServiceToClientMessage.Builder out = com.wizards.mtga.gre.MatchServiceToClientMessage.newBuilder();
        com.wizards.mtga.gre.MatchGameRoomInfo.Builder info = out.getMatchGameRoomStateChangedEventBuilder().getGameRoomInfoBuilder();
        info.setStateType(MatchGameRoomStateType.MatchGameRoomStateType_MatchCompleted);
        info.getGameRoomConfigBuilder().setMatchId(matchId);
        info.getFinalMatchResultBuilder().setMatchId(matchId)
                .setMatchCompletedReason(com.wizards.mtga.gre.MatchCompletedReasonType.MatchCompletedReasonType_Success).addAllResultList(results);
        session.send(out, 0);
    }

    private static com.wizards.mtga.gre.ResultSpec resultSpec(com.wizards.mtga.gre.MatchScope scope, int winningTeam) {
        return com.wizards.mtga.gre.ResultSpec.newBuilder().setScope(scope)
                .setResult(winningTeam == 0 ? com.wizards.mtga.gre.ResultType.ResultType_Draw : com.wizards.mtga.gre.ResultType.ResultType_WinLoss)
                .setWinningTeamId(winningTeam).setReason(com.wizards.mtga.gre.ResultReason.ResultReason_Game).build();
    }

    /**
     * Between the games of a best-of-three (game thread): waits for the client to enter the sideboard screen, shows it
     * {@code main} and {@code side} (card name -> count) and returns the main deck it submits, or null if the client left
     * or conceded (the match is then over and reported).
     */
    Map<String, Integer> sideboard(Map<String, Integer> main, Map<String, Integer> side) {
        List<com.wizards.mtga.gre.ResultSpec> gameResults = new ArrayList<>();
        for (int w : gameWinners) gameResults.add(resultSpec(com.wizards.mtga.gre.MatchScope.MatchScope_Game, w));
        try {
            ClientToGREMessage in = await(m -> is(m, ClientMessageType.ClientMessageType_EnterSideboardingReq, ClientMessageType.ClientMessageType_ConcedeReq));
            if (in.getType() == ClientMessageType.ClientMessageType_ConcedeReq) { concedeBetweenGames(); return null; }
            GREToClientMessage.Builder reqMsg = GREToClientMessage.newBuilder().setType(GREMessageType.GREMessageType_SubmitDeckReq)
                    .addSystemSeatIds(StateSync.HUMAN_SEAT);
            com.wizards.mtga.gre.DeckMessage.Builder deck = reqMsg.getSubmitDeckReqBuilder().getDeckBuilder();
            addGrps(deck::addDeckCards, main);
            addGrps(deck::addSideboardCards, side);
            GameStateMessage.Builder state = sync.matchStateDiff(com.wizards.mtga.gre.MatchState.MatchState_Sideboarding, gameResults);
            reqMsg.setGameStateId(sync.lastStateId());
            session.sendGre(gameState(state), reqMsg);

            ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SubmitDeckResp, ClientMessageType.ClientMessageType_ConcedeReq));
            if (r.getType() == ClientMessageType.ClientMessageType_ConcedeReq) { concedeBetweenGames(); return null; }
            Map<String, Integer> chosen = new LinkedHashMap<>();
            for (int grp : r.getSubmitDeckResp().getDeck().getDeckCardsList()) {
                String name = db.name(grp);
                if (name != null) chosen.merge(name, 1, Integer::sum);
            }
            if (!legalSideboarding(chosen, main, side)) {
                System.out.println("[mtga] sideboard: submitted deck uses cards outside deck + sideboard, keeping the old main deck");
                chosen = main;
            }
            session.sendGre(req(GREMessageType.GREMessageType_SubmitDeckConfirmation));
            return chosen;
        } catch (IllegalStateException e) {
            System.out.println("[mtga] sideboarding ended: " + e.getMessage());      // this client or the other seat left
            return null;
        }
    }

    private void addGrps(java.util.function.IntConsumer into, Map<String, Integer> cards) {
        for (Map.Entry<String, Integer> e : cards.entrySet()) {
            int grp = view.getOrDefault(e.getKey(), db.grpId(e.getKey()));
            for (int i = 0; i < e.getValue(); i++) into.accept(grp);
        }
    }

    /** The submitted main deck draws only on the cards of main deck + sideboard (no more copies than the player has). */
    private static boolean legalSideboarding(Map<String, Integer> chosen, Map<String, Integer> main, Map<String, Integer> side) {
        for (Map.Entry<String, Integer> e : chosen.entrySet()) {
            if (e.getValue() > main.getOrDefault(e.getKey(), 0) + side.getOrDefault(e.getKey(), 0)) return false;
        }
        return !chosen.isEmpty();
    }

    boolean hasVisibleStackItem(forge.game.spellability.SpellAbilityStackInstance item) {
        return sync != null && sync.hasVisibleStackItem(item);
    }

    void publishGameEvent(GameEvent ev) {
        metrics.on(ev);
        if (hosted != null && human != null && human.hasLost()) hosted.terminal();
        if (hosted != null && ev instanceof forge.game.event.GameEventTurnPhase) room.refreshHostedViews();
        room.applyConcessions();       // game thread: a concession while nobody is asked (the AI's turn) ends the game here
        if (!introSent) return;
        sync.onEvent(ev);
        // Forge removes each departing player's objects separately. Publish the complete loss when
        // the player is out of the active list so no observer sees a half-removed board.
        if (hosted != null && game.getPlayers().stream().anyMatch(Player::hasLost)) return;
        if (batching && mulligans > 0 && ev instanceof forge.game.event.GameEventShuffle sh && human.getView().equals(sh.player())) {
            // a mulligan: the old hand is in the library now and the new one is not drawn yet. It goes out as a state of its own: a card
            // that comes straight back needs its library id in the first state, else the client leaves it in the hand (seen in the fan)
            sendDiff(false);
            return;
        }
        if (ev instanceof forge.game.event.GameEventTurnBegan || ev instanceof forge.game.event.GameEventTurnPhase) batching = false;
        if (batching) return; // collected into the next decision-time diff
        // All combat damage of a step must reach the client in ONE diff: the client builds one combat frame (attack
        // lunge + hits) per run of consecutive DamageDealt events, so one diff per creature showed two separate hits.
        // The held annotations go out with the next diff (deaths, next step or the next request).
        // The deaths that follow (and life changes, counters...) belong to the same frame; mass moves out of the graveyard
        // or into exile during a resolving effect ("exile all graveyards") are one diff too, not one per card.
        if (sync.holdForBatch(ev)) return;
        // Several layer operations fire change notifications while other effects are still cleared.
        // Keep the event hints above, but read the board only once the outer real-board pass settles.
        if (game.getAction().isStaticAbilityStateUnsettled()) {
            game.getAction().afterStaticAbilities(publishSettledStaticState);
            return;
        }
        if (Boolean.getBoolean("mtga.debugEv")) System.out.println("[mtga] DEBUG event " + ev.getClass().getSimpleName() + " resolving=" + game.getStack().isResolving());
        if (ev instanceof forge.game.event.GameEventSpellAbilityCast && !game.getStack().isEmpty()) {
            // a trigger of the combat damage (Ragavan) must not appear together with the damage animation
            GameStateMessage.Builder dmg = sync.diffHeldCombatWithoutStack();
            if (dmg != null) {
                session.sendGre(gameState(dmg));
                if (!room.usesSharedPresentation()) {
                    try { Thread.sleep(TRIGGER_AFTER_COMBAT_MS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
            }
        }
        GameStateMessage.Builder d = sync.diff(false, false);
        if (d == null) return;
        session.sendGre(gameState(d));
        if (!room.usesSharedPresentation() && STEP_DELAY_MS > 0 && index == 0 && hasStepChange(d)) {
            // Forge runs steps without pause when nobody stops; give the client's phase ladder time to show each step.
            try { Thread.sleep(STEP_DELAY_MS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
    }

    private void publishSettledStaticState() {
        if (!introSent || batching || hosted != null && game.getPlayers().stream().anyMatch(Player::hasLost)) return;
        sendDiff(false, false);
    }

    /** Pause after each step change the client did not stop at (-Dmtga.stepdelay=ms, ForgeMtgaMain default 150). */
    /** Time for the combat damage frame to play before a trigger of it appears on the stack. */
    static final int TRIGGER_AFTER_COMBAT_MS = Integer.getInteger("mtga.triggerdelay", 1500);

    static final int STEP_DELAY_MS = Integer.getInteger("mtga.stepdelay", 0);

    private static boolean hasStepChange(GameStateMessage.Builder d) {
        for (com.wizards.mtga.gre.AnnotationInfo a : d.getAnnotationsList()) {
            if (a.getTypeList().contains(com.wizards.mtga.gre.AnnotationType.AnnotationType_PhaseOrStepModified)) return true;
        }
        return false;
    }

    /** Send a Diff for whatever changed since the last message (game thread only). */
    private void sendDiff(boolean forcePlayStage) { sendDiff(forcePlayStage, true); }

    private void sendDiff(boolean forcePlayStage, boolean force) {
        boolean play = forcePlayStage && !playStageSent;
        GameStateMessage.Builder d = sync.diff(play, force || play);
        if (d == null) return;
        if (play) playStageSent = true;
        session.sendGre(gameState(d));
    }

    /** Diff (if any) + the request in one batch, with the human shown as deciding player. */
    private void sendRequest(GREToClientMessage.Builder request) {
        if (hosted != null) {
            if (hostedPlayerLeft()) throw new forge.game.player.PlayerDecisionCancelled(human);
            hostedDecisionLosses = game.getLostPlayers().size();
        }
        batching = false;
        if (castPoint != null && CAST_PROMPTS.contains(request.getType()) && undoable(castPoint)) request.setAllowUndo(true);
        sync.setDecisionPlayer(human);
        GameStateMessage.Builder d = sync.diff(!playStageSent && introSent, true, hosted != null && request.getAllowUndo());
        if (d != null && !playStageSent) playStageSent = true;
        request.setGameStateId(sync.lastStateId());
        if (d != null) session.sendGre(gameState(d), request);
        else session.sendGre(request);
    }

    /** Called once the human answered: decisions go back to whoever Forge says has priority. */
    private void decided() {
        sync.setDecisionPlayer(null);
        if (hosted != null) {
            hosted.decisionFinished();
            room.publishDecisionStatus();
        }
    }

    private GREToClientMessage.Builder gameState(GameStateMessage.Builder gs) {
        return GREToClientMessage.newBuilder().setType(GREMessageType.GREMessageType_GameStateMessage)
                .addSystemSeatIds(StateSync.HUMAN_SEAT).setGameStateId(gs.getGameStateId()).setGameStateMessage(gs);
    }

    private GREToClientMessage.Builder req(GREMessageType type) {
        return GREToClientMessage.newBuilder().setType(type).addSystemSeatIds(StateSync.HUMAN_SEAT).setGameStateId(sync.lastStateId());
    }

    // ---- undo (the client's Undo button) ----------------------------------------------------------------------------
    // As on Arena: mana tapped at a priority prompt, and a cast that is still being chosen or paid. Each point is the
    // game as it was before that step; anything random or a library change (a draw, a search) closes the window.

    private record UndoPoint(forge.game.undo.GameMemento memento, long random, int libraries, int losses, List<Card> tokens) {}

    /** Thrown out of a cast's prompt when the client asks to undo it; MtgaController.playChosenSpellAbility restores the game. */
    private static final class UndoCast extends RuntimeException {
        UndoCast() { super(null, null, false, false); }
    }

    private static final ClientToGREMessage CANCEL_PROBE = ClientToGREMessage.newBuilder().setType(ClientMessageType.ClientMessageType_CancelActionReq).build();

    /** Points before each mana tap at the current priority prompt, newest first. */
    private final java.util.ArrayDeque<UndoPoint> undoPoints = new java.util.ArrayDeque<>();
    /** The next priority prompt continues the same undo window (it follows a tap or an undo). */
    private boolean keepUndo;
    /** The game before the cast being chosen/paid now, else null. */
    private UndoPoint castPoint;

    private UndoPoint undoPoint() {
        List<Card> tokens = new ArrayList<>();
        for (Card c : game.getCardsIn(ZoneType.Battlefield)) if (c.isToken()) tokens.add(c);
        return new UndoPoint(forge.game.undo.GameMemento.capture(game), forge.util.MyRandom.callCount(), librarySizes(), game.getLostPlayers().size(), tokens);
    }

    private int librarySizes() {
        int n = 0;
        for (Player p : game.getPlayers()) n = n * 31 + p.getCardsIn(ZoneType.Library).size();
        return n;
    }

    /**
     * Nothing random happened and no library changed since the point (going back reveals nothing), and no token left
     * the battlefield (a sacrificed Treasure is gone for the client: it cannot come back).
     */
    private boolean undoable(UndoPoint p) {
        if (p == null || p.random() != forge.util.MyRandom.callCount() || p.libraries() != librarySizes()
                || p.losses() != game.getLostPlayers().size()) return false;
        for (Card t : p.tokens()) {
            Card now = game.getCardState(t);
            if (now == null || !now.isInZone(ZoneType.Battlefield)) return false;
        }
        return true;
    }

    private void restore(UndoPoint p, boolean clientUndo) {
        // the card id counters are game fields the snapshot rewinds: a card made later would reuse an id StateSync has
        // already bound to another object (the client got an action on an object it never saw). Keep them moving forward.
        int cardIds = game.nextCardId(), hiddenIds = game.nextHiddenCardId();
        p.memento().restore();
        while (game.nextCardId() < cardIds) { }
        while (game.nextHiddenCardId() < hiddenIds) { }
        if (!p.memento().problems.isEmpty()) System.out.println("[mtga] undo problems: " + p.memento().problems);
        game.getTriggerHandler().resetActiveTriggers();
        for (Player pl : game.getPlayers()) { pl.updateAllZonesForView(); pl.updateManaForView(); }
        game.updateStackForView(); game.updatePhaseForView(); game.updatePlayerTurnForView();
        game.updateTurnForView(); game.updateCombatForView();
        // the restored state goes out now: a cast card back in hand gets its new instance id before the next prompt's
        // actions are built (they named the id it had on the stack, which the client had already dropped)
        if (clientUndo) {
            // Arena treats Undo as a distinct state update and uses it to end the old workflow.
            session.sendGre(gameState(sync.diff(false, true, true)
                    .setUpdate(com.wizards.mtga.gre.GameStateUpdate.GameStateUpdate_Undo)));
        } else {
            sendDiff(true);
        }
        if (hosted != null) room.refreshOthers(this);
    }

    /** A request of the cast in progress offers Undo when going back is still safe. */
    private static final java.util.Set<GREMessageType> CAST_PROMPTS = java.util.EnumSet.of(GREMessageType.GREMessageType_SelectTargetsReq,
            GREMessageType.GREMessageType_PayCostsReq, GREMessageType.GREMessageType_CastingTimeOptionsReq, GREMessageType.GREMessageType_NumericInputReq);

    private static final ClientToGREMessage SUBMIT_ATTACKERS = ClientToGREMessage.newBuilder()
            .setType(ClientMessageType.ClientMessageType_SubmitAttackersReq).build();
    private static final ClientToGREMessage SUBMIT_BLOCKERS = ClientToGREMessage.newBuilder()
            .setType(ClientMessageType.ClientMessageType_SubmitBlockersReq).build();
    private int hostedDecisionLosses;

    private ClientToGREMessage await(Predicate<ClientToGREMessage> want) {
        return await(want, null);
    }

    /** Refreshes an outstanding offer after Forge has finished removing a player. */
    private ClientToGREMessage await(Predicate<ClientToGREMessage> want, java.util.function.BooleanSupplier refresh) {
        if (hosted != null) room.publishDecisionStatus();
        int losses = hosted == null ? 0 : hostedDecisionLosses;
        try {
            while (true) {
                ClientToGREMessage m = inbox.take();
                if (m == POISON) throw new IllegalStateException("client disconnected");
                if (hosted != null) {
                    if (concedeAsked && defersHostedConcession()) {
                        decided();
                        throw new UndoCast(); // roll back before Forge removes the player
                    }
                    if (room.applyConcessions() || game.isGameOver()) throw new ForgeMatch.Conceded();
                    if (hostedPlayerLeft()) {
                        decided();
                        sync.clearRevealed();
                        inbox.clear();
                        if (want.test(HOSTED_CONCESSION) || want.test(SUBMIT_ATTACKERS) || want.test(SUBMIT_BLOCKERS))
                            return HOSTED_CONCESSION;
                        throw new forge.game.player.PlayerDecisionCancelled(human);
                    }
                    int currentLosses = game.getLostPlayers().size();
                    if (refresh != null && currentLosses != losses) {
                        losses = currentLosses;
                        if (!refresh.getAsBoolean()) {
                            decided();
                            return INVALIDATED_DECISION;
                        }
                    }
                    if (m == REATTACH) room.refreshHostedViews();
                    if (m == REATTACH || m == CONCEDE_WAKE || !hosted.isCurrentReply(m)) continue;
                } else if (m == CONCEDE_WAKE) {
                    if (room.applyConcessions()) throw new ForgeMatch.Conceded();
                    continue;
                }
                // Undo inside a cast (a prompt that could be cancelled): back out the whole cast
                if (m.getType() == ClientMessageType.ClientMessageType_UndoReq && !want.test(m) && castPoint != null
                        && want.test(CANCEL_PROBE)) {
                    if (undoable(castPoint)) {
                        decided();
                        throw new UndoCast();
                    }
                    // The client already consumed its submit callback. Restore the decision if
                    // the checkpoint became unsafe while its originally legal Undo was in flight.
                    if (hosted != null) {
                        var retry = hosted.retryWithoutUndo();
                        if (retry != null) sendRequest(retry);
                        continue;
                    }
                }
                if (want.test(m)) {
                    decided();
                    return m;
                }
                if (m.getType() == ClientMessageType.ClientMessageType_ConcedeReq) {   // conceded while asked something else
                    room.applyConcessions();
                    throw new ForgeMatch.Conceded();
                }
                System.out.println("[mtga] ignoring out-of-turn client message " + m.getType());
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean is(ClientToGREMessage m, ClientMessageType... types) {
        for (ClientMessageType t : types) if (m.getType() == t) return true;
        return false;
    }

    /** Client prompt id for a Forge question: exact text match in the client DB, else a few known phrasings. */
    private int promptFor(String forgeText) {
        int id = db.promptId(forgeText);
        if (id != 0 || forgeText == null) return id;
        String t = forgeText.toLowerCase();
        if (t.contains("shuffle")) return 7221;          // "Shuffle?"
        if (t.contains("draw a card")) return 1001;      // "Draw a card?"
        return 0;
    }

    /** Prompt for "move N cards from origin to destination" choices (Brainstorm put-back, searches...). */
    private int zoneChangePrompt(String forgeText, ZoneType destination, List<ZoneType> origin, int n) {
        int id = promptFor(forgeText);
        if (id != 0) return id;
        return n == 2 ? PROMPT_CHOOSE_TWO : PROMPT_CHOOSE_CARD;
    }

    private static PromptParameter numberParam(String name, int v) {
        return PromptParameter.newBuilder().setParameterName(name).setType(ParameterType.ParameterType_Number).setNumberValue(v).build();
    }

    private static PromptParameter textParam(String name, String v) {
        return PromptParameter.newBuilder().setParameterName(name).setType(ParameterType.ParameterType_NonLocalizedString).setStringValue(manaSprites(v)).build();
    }

    private static final java.util.regex.Pattern MANA_SYMBOL = java.util.regex.Pattern.compile("\\{([0-9]{1,2}|[WUBRGCXTES]|[WUBRG2]/[WUBRGCP]|[WUBRG]/[WUBRG]/P)\\}");
    private static final java.util.Set<String> MANA_PAIRS = java.util.Set.of("WU", "WB", "UB", "UR", "RG", "RW", "GU", "GW", "BG", "BR");

    /**
     * Forge's mana symbols ({3}, {W/U}, {T}) as the client's mana icons. The client shows a NonLocalizedString as it is (no mana
     * conversion in the choice buttons or Forge-worded prompts), but the text is rich text, so the sprite tag ManaUtilities.ConvertManaSymbols
     * would make goes in directly. Symbols the icon sheet lacks stay as text.
     */
    static String manaSprites(String text) {
        if (text == null || text.indexOf('{') < 0) return text;
        java.util.regex.Matcher m = MANA_SYMBOL.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String s = m.group(1), name;
            String[] p = s.split("/");
            if (p.length == 1) name = "S".equals(s) ? "xS" : "x" + s;
            else if (p.length == 2 && "P".equals(p[1])) name = "2".equals(p[0]) ? null : "xP" + p[0];
            else if ("2".equals(p[0])) name = "x2" + p[1];
            else {
                String pair = MANA_PAIRS.contains(p[0] + p[1]) ? p[0] + p[1] : p[1] + p[0];
                name = MANA_PAIRS.contains(pair) ? "x" + pair + (p.length == 3 ? "P" : "") : null;
            }
            if (s.matches("[0-9]+") && Integer.parseInt(s) > 20) name = null;
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(name == null ? m.group()
                    : "<sprite=\"SpriteSheet_ManaIcons\" name=\"" + name + "\" color=\"#FFFFFF\">"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * A prompt id the client's Prompts table lacks: the patched client (ForgeBridge.PromptText, hooked into PromptEngine.GetPromptText(Prompt, ...))
     * shows its "Text" string parameter as is. For Forge's own wording, e.g. "Choose a card from this Kaladesh booster pack".
     */
    static final int PROMPT_FORGE_TEXT = 9_000_001;

    // ---- mulligan ----------------------------------------------------------------------------------------------

    /**
     * London mulligan as MTGA shows it: keep/mulligan is always asked on a full 7, and only when keeping after N
     * mulligans does the client pick the N cards for the bottom (Forge would tuck right after each redraw).
     */
    boolean askMulligan(int toBottom) {
        if (hostedPlayerLeft()) return true;
        sync.setMulliganCount(human, mulligans);
        CardCollectionView drawn = human.getCardsIn(ZoneType.Hand);
        if (introSent && toBottom > 0 && toBottom >= drawn.size()) {
            // mulliganed down to zero: nothing left to keep or mulligan, the whole hand goes back and the game starts with no cards
            for (Card c : new CardCollection(drawn)) game.getAction().moveToLibrary(c, -1, null);
            mulliganAsked = false;
            room.setMulliganPending(human, false, false);
            sendDiff(false);
            room.refreshOthers(this);
            return true;
        }
        if (!introSent) {
            if (System.getProperty("mtga.rig") != null) rigHand(human);
            room.introduceOthers(this);      // a second human gets its ConnectResp, opening state and question too: both decide at once
            sendIntro(true);
        } else {
            room.introduceOthers(this);      // no-op unless the opening state went out early (play/draw choice)
            if (!mulliganAsked) {
                batching = false;
                sync.setDecisionPlayer(human);
                sendDiff(false);
                session.sendGre(mulliganReq());
                mulliganAsked = true;
                room.refreshOthers(this);      // the opponent sees this seat's new hand size
            }
        }       // else: the question went out with the opening state and may be answered already
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_MulliganResp, ClientMessageType.ClientMessageType_ConcedeReq));
        mulliganAsked = false;
        if (r.getType() == ClientMessageType.ClientMessageType_ConcedeReq) {
            human.concede();
            room.setMulliganPending(human, false, true);
            return true;
        }
        boolean keep = r.getMulliganResp().getDecision() == MulliganOption.MulliganOption_AcceptHand;
        System.out.println("[mtga] mulligan decision keep=" + keep + " (mulligans so far " + mulligans + ")");
        if (!keep) {
            batching = true;
            mulligans++;
            sync.setMulliganCount(human, mulligans);
            return false;
        }
        room.setMulliganPending(human, false, true);      // kept: the opponent's client stops waiting on this seat
        if (toBottom > 0) {
            CardCollectionView hand = human.getCardsIn(ZoneType.Hand);
            CardCollectionView bottom;
            try {
                bottom = askTuck(hand, toBottom);
            } catch (forge.game.player.PlayerDecisionCancelled left) {
                if (left.player() != human) throw left;
                return true;
            }
            if (bottom.size() != toBottom) bottom = ((PlayerControllerAi) human.getController()).getAi().getCardsToDiscard(toBottom, null, null);
            for (Card c : bottom) game.getAction().moveToLibrary(c, -1, null);
            sendDiff(false);
        }
        return true;
    }

    /** ConnectResp + the opening state (+ the mulligan question when this seat decides first). Game thread only. */
    void sendIntro(boolean withMulliganReq) {
        if (introSent) {
            // already shown the opening state (waiting for the other seat's play/draw choice): the question follows now
            if (withMulliganReq && !mulliganAsked && !gameWinners.isEmpty()) {
                batching = false;
                sync.setDecisionPlayer(human);
                sendDiff(false);
                session.sendGre(mulliganReq());
                mulliganAsked = true;
                batching = true;
            }
            return;
        }
        boolean firstGame = gameWinners.isEmpty();
        GREToClientMessage.Builder connect = GREToClientMessage.newBuilder().setType(GREMessageType.GREMessageType_ConnectResp)
                .addSystemSeatIds(StateSync.HUMAN_SEAT);
        connect.getConnectRespBuilder().setStatus(ConnectionStatus.ConnectionStatus_Success).setProtoVer(protoVer).setSettings(settings.toMessage());
        for (Card c : human.getCardsIn(List.of(ZoneType.Hand, ZoneType.Library))) {
            connect.getConnectRespBuilder().getDeckMessageBuilder().addDeckCards(db.grpId(c.getName()));
        }
        for (Card c : human.getCommanders()) connect.getConnectRespBuilder().getDeckMessageBuilder().addCommanderCards(db.grpId(c.getName()));
        sync.setDecisionPlayer(withMulliganReq ? human : null);
        mulliganAsked = withMulliganReq;
        // a later game of the match: no new connection, just the opening state of the new game
        GREToClientMessage.Builder opening = gameState(sync.full(sync.info()));
        if (firstGame) {
            if (withMulliganReq) session.sendGre(connect, opening, mulliganReq());
            else session.sendGre(connect, opening);
            session.sendRoomState(MatchGameRoomStateType.MatchGameRoomStateType_Playing, matchId);
        } else if (withMulliganReq) session.sendGre(opening, mulliganReq());
        else session.sendGre(opening);
        introSent = played = true;
        batching = true;       // mulligan stage: one diff per prompt (the opponent's mulligans included), like the real GRE
    }

    /**
     * Game thread, a later game of a best-of-three: this seat lost the last game and chooses who plays first. Its client gets the
     * opening state and the question, the other human seat's client the state with "waiting" ({@link ForgeMatch#startChoiceOpened}).
     * Returns the player who goes first.
     */
    Player askStartingPlayer() {
        if (session == null || sync == null || disconnected || introSent) return human;
        room.startChoiceOpened(this);
        sync.setDecisionPlayer(human);
        GREToClientMessage.Builder opening = gameState(sync.full(sync.info()));
        GREToClientMessage.Builder question = req(GREMessageType.GREMessageType_ChooseStartingPlayerReq);
        question.getChooseStartingPlayerReqBuilder().setTeamType(com.wizards.mtga.gre.TeamType.TeamType_Individual)
                .addSystemSeatIds(StateSync.HUMAN_SEAT).addSystemSeatIds(StateSync.AI_SEAT);
        session.sendGre(opening, question);
        introSent = played = true;
        batching = true;
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_ChooseStartingPlayerResp, ClientMessageType.ClientMessageType_ConcedeReq));
        room.startChoiceClosed(this);
        if (r.getType() == ClientMessageType.ClientMessageType_ConcedeReq) {
            human.concede();
            return human;
        }
        boolean play = r.getChooseStartingPlayerResp().getSystemSeatId() != StateSync.AI_SEAT;
        System.out.println("[mtga] starting player choice: " + (play ? "play" : "draw"));
        return play ? human : opponent;
    }

    /** Game thread: the other seat chooses who plays first; this client gets the opening state and shows "waiting for opponent". */
    void sendWaitingOpening(Player chooser) {
        if (introSent || session == null || sync == null || disconnected) return;
        sync.setDecisionPlayer(chooser);
        session.sendGre(gameState(sync.full(sync.info())));
        introSent = played = true;
        batching = true;
    }

    void setStartPending(Player chooser) {
        if (sync != null) sync.setStartPending(chooser, true);
    }

    void clearStartPending(Player chooser) {
        if (sync == null) return;
        sync.setStartPending(chooser, false);
        if (this.human != chooser) pushDiff();      // the chooser itself is sent the game's next message anyway
    }

    boolean isDisconnected() { return disconnected; }

    /** Game thread: another seat's (or this seat's) mulligan question opened or closed; {@code push} also tells this client now. */
    void setMulliganPending(Player p, boolean on, boolean push) {
        if (sync == null || p == null) return;
        sync.setMulliganPending(p, on);
        if (push) pushDiff();
    }

    /**
     * Game thread: send whatever changed to this client now (nothing before its opening state, nothing while it is deciding
     * keep or mulligan). The client opens its display-only opening-hand overlay on every state it gets during the opening-hand
     * stage, which replaces the keep/mulligan prompt: the opponent's decision reaches this client with its own answer.
     */
    void pushDiff() {
        if (!introSent || session == null || sync == null || mulliganAsked) return;
        GameStateMessage.Builder d = sync.diff(false, true);
        if (d != null) session.sendGre(gameState(d));
    }

    private GREToClientMessage.Builder mulliganReq() {
        GREToClientMessage.Builder m = req(GREMessageType.GREMessageType_MulliganReq);
        m.getMulliganReqBuilder().setMulliganType(com.wizards.mtga.gre.MulliganType.MulliganType_London).setFreeMulliganCount(sync.freeMulliganCount()).setMulliganCount(mulligans);
        m.getPromptBuilder().setPromptId(PROMPT_MULLIGAN).addParameters(numberParam("NumberOfCards", 7));
        return m;
    }

    /** London mulligan: the client picks which cards go to the bottom of the library. */
    CardCollectionView askTuck(CardCollectionView hand, int count) {
        Map<Integer, Card> byId = new HashMap<>();
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_GroupReq);
        com.wizards.mtga.gre.GroupReq.Builder gr = req.getGroupReqBuilder().setGroupType(com.wizards.mtga.gre.GroupType.GroupType_Ordered)
                .setContext(com.wizards.mtga.gre.GroupingContext.GroupingContext_LondonMulligan);
        for (Card c : hand) {
            byId.put(iid(c), c);
            gr.addInstanceIds(iid(c));
        }
        gr.addGroupSpecs(com.wizards.mtga.gre.GroupSpecification.newBuilder().setLowerBound(hand.size() - count).setUpperBound(hand.size() - count)
                .setZoneType(com.wizards.mtga.gre.ZoneType.ZoneType_Hand).setSubZoneType(com.wizards.mtga.gre.SubZoneType.SubZoneType_Top));
        gr.addGroupSpecs(com.wizards.mtga.gre.GroupSpecification.newBuilder().setLowerBound(count).setUpperBound(count)
                .setZoneType(com.wizards.mtga.gre.ZoneType.ZoneType_Library).setSubZoneType(com.wizards.mtga.gre.SubZoneType.SubZoneType_Bottom));
        System.out.println("[mtga] asking London mulligan bottom " + count + " of " + byId.keySet());
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_GroupResp));
        System.out.println("[mtga] client group reply " + r.getGroupResp().toString().replace("\n", " "));
        CardCollection bottom = new CardCollection();
        for (com.wizards.mtga.gre.Group g : r.getGroupResp().getGroupsList()) {
            if (g.getZoneType() != com.wizards.mtga.gre.ZoneType.ZoneType_Library) continue;
            for (int id : g.getIdsList()) {
                Card c = byId.get(id);
                if (c != null) bottom.add(c);
            }
        }
        return bottom;
    }

    /** Ability ids the client reads as "unlock the left / right door" on a Room's Special action (it picks the half to show from them). */
    private static final int ROOM_UNLOCK_LEFT = 349, ROOM_UNLOCK_RIGHT = 350;

    /**
     * The door a Room ability is about: the half a spell in hand casts, or the locked door an unlock ability opens.
     * Null for anything else (so the Room's own triggers and the like are offered as usual).
     */
    private static CardStateName roomDoor(SpellAbility sa) {
        Card host = sa.getHostCard();
        if (host == null || !host.isRoom() || !(sa.isSpell() || sa.isUnlock())) return null;
        CardStateName s = sa.getCardStateName();
        return s == CardStateName.LeftSplit || s == CardStateName.RightSplit ? s : null;
    }

    /** Rig helper: a fresh copy of a card by name straight into a zone (planeswalkers get the given loyalty), not taken from the deck. */
    private Card rigAdd(Player p, String name, ZoneType zone, int loyalty) {
        forge.item.PaperCard pc = forge.StaticData.instance().getCommonCards().getUniqueByName(name);
        if (pc == null) { System.out.println("[mtga] rig: no card " + name); return null; }
        Card c = Card.fromPaperCard(pc, p);
        c.setGameTimestamp(game.getNextTimestamp());
        if (zone == ZoneType.Battlefield) {
            game.getAction().moveTo(zone, c, null, forge.game.ability.AbilityKey.newMap());
            if (loyalty > 0) c.setCounters(forge.game.card.CounterEnumType.LOYALTY, loyalty);
            if (c.isBattle()) {      // a hand-placed battle skips its ETB replacements: no defense counters (it would die at once) and no protector
                c.setCounters(forge.game.card.CounterEnumType.DEFENSE, Integer.parseInt(c.getCurrentState().getBaseDefense()));
                c.setProtectingPlayer(p == opponent ? human : opponent);
            }
            c.setSickness(false);
        } else {
            p.getZone(zone).add(c);
        }
        System.out.println("[mtga] rig: " + name + " instance " + iid(c));
        return c;
    }

    /** Test aid (-Dmtga.rig=...): deterministic opening setups for the scripted regression recipes. */
    private void rigHand(Player p) {
        if ("dv".equals(System.getProperty("mtga.rig"))) {      // devourer deck: Wastes x7 in play, Devourer of Destiny in hand,
                                                                 // the AI's Grizzly Bears in play (a target for the cast trigger)
            List<String> mine = new ArrayList<>(java.util.Collections.nCopies(7, "Wastes"));
            mine.add("Devourer of Destiny");
            Player ai = opponent;
            for (String name : mine) {
                Card pick = null;
                for (Card c : p.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals(name) && (pick == null || c.getId() < pick.getId())) pick = c;
                }
                if (pick == null) continue;
                if (name.startsWith("Devourer")) game.getAction().moveToHand(pick, null);
                else game.getAction().moveTo(ZoneType.Battlefield, pick, null, null);
                System.out.println("[mtga] rig: " + name + " instance " + iid(pick));
            }
            for (Card c : ai.getCardsIn(ZoneType.Library)) {
                if (!c.getName().equals("Grizzly Bears")) continue;
                game.getAction().moveTo(ZoneType.Battlefield, c, null, null);
                System.out.println("[mtga] rig: AI Grizzly Bears instance " + iid(c));
                break;
            }
            return;
        }
        if ("ascend".equals(System.getProperty("mtga.rig"))) {      // Ascend + emblems: you hold 9 Plains, Ocelot Pride (hand) and two 99-loyalty planeswalkers; the AI has 9 Plains + Ocelot Pride in play
            for (int i = 0; i < 9; i++) rigAdd(p, "Plains", ZoneType.Battlefield, 0);
            rigAdd(p, "Ocelot Pride", ZoneType.Hand, 0);
            rigAdd(p, "Ajani, Sleeper Agent", ZoneType.Battlefield, 99);        // DMU: -6 emblem
            rigAdd(p, "Sarkhan, the Dragonspeaker", ZoneType.Battlefield, 99);  // KTK: -6 emblem
            for (int i = 0; i < 9; i++) rigAdd(opponent, "Plains", ZoneType.Battlefield, 0);
            rigAdd(opponent, "Ocelot Pride", ZoneType.Battlefield, 0);
            return;
        }
        if ("vorinclex".equals(System.getProperty("mtga.rig"))) {      // trigger burst: you hold 15 Forests (untapped) + Worldspine Wurm {11} in hand; the AI has Vorinclex, Voice of Hunger in play (a trigger per land you tap)
            for (int i = 0; i < 15; i++) rigAdd(p, "Forest", ZoneType.Battlefield, 0);
            rigAdd(p, "Worldspine Wurm", ZoneType.Hand, 0);
            rigAdd(opponent, "Vorinclex, Voice of Hunger", ZoneType.Battlefield, 0);
            return;
        }
        if ("menace".equals(System.getProperty("mtga.rig"))) {      // my 2 Bears vs the AI's Moonshadow (full 7/7 menace, ready to attack)
            for (Player pl : game.getPlayers()) {
                String name = pl == p ? "Grizzly Bears" : "Moonshadow";
                int n = pl == p ? 2 : 1;
                for (Card c : new ArrayList<>(pl.getCardsIn(ZoneType.Library))) {
                    if (n == 0) break;
                    if (!c.getName().equals(name)) continue;
                    n--;
                    game.getAction().moveToPlay(c, null, forge.game.ability.AbilityKey.newMap());
                    c.setSickness(false);
                    if (pl != p) c.clearCounters();
                    System.out.println("[mtga] rig: battlefield " + name + " instance " + iid(c));
                }
            }
            return;
        }
        if ("block".equals(System.getProperty("mtga.rig"))) {      // my Elves vs the AI's Bears, both already in play
            for (Player pl : game.getPlayers()) {
                String name = pl == p ? "Llanowar Elves" : "Grizzly Bears";
                Card pick = null;
                for (Card c : pl.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals(name) && (pick == null || c.getId() < pick.getId())) pick = c;
                }
                if (pick != null) {
                    game.getAction().moveToPlay(pick, null, forge.game.ability.AbilityKey.newMap());
                    System.out.println("[mtga] rig: battlefield " + name + " instance " + iid(pick));
                }
            }
            return;
        }
        for (Card c : new ArrayList<>(p.getCardsIn(ZoneType.Hand))) game.getAction().moveToLibrary(c, -1, null);
        String rig = System.getProperty("mtga.rig");
        if ("passage".equals(rig)) {      // Multiversal Passage x3 in hand: playing one asks for a basic land type (then offers the 2 life)
            int n = 3;
            for (Card c : new ArrayList<>(p.getCardsIn(ZoneType.Library))) {
                if (n == 0) break;
                if (!c.getName().equals("Multiversal Passage")) continue;
                game.getAction().moveToHand(c, null);
                n--;
                System.out.println("[mtga] rig: Multiversal Passage instance " + iid(c));
            }
            return;
        }
        if ("color".equals(rig)) {      // Room of Refuge alone in hand: playing it asks for a color
            for (Card c : p.getCardsIn(ZoneType.Library)) {
                if (c.getName().equals("Room of Refuge")) {
                    game.getAction().moveToHand(c, null);
                    System.out.println("[mtga] rig: Room of Refuge instance " + iid(c));
                    break;
                }
            }
            return;
        }
        if ("sami".equals(rig)) {      // Sami, Wildcat Captain + 3 Ornithopter + 3 Plains in play, Wurmcoil Engine {6} in hand: affinity for artifacts makes it {3}
            for (int i = 0; i < 3; i++) rigAdd(p, "Plains", ZoneType.Battlefield, 0);
            for (int i = 0; i < 3; i++) rigAdd(p, "Ornithopter", ZoneType.Battlefield, 0);
            rigAdd(p, "Sami, Wildcat Captain", ZoneType.Battlefield, 0);
            rigAdd(p, "Wurmcoil Engine", ZoneType.Hand, 0);
            return;
        }
        if ("mill".equals(rig)) {      // Island x5 + Swamp x3 in play; Doomsday (exiles the whole library) and Traumatize (mills half the target's library) in hand
            for (int i = 0; i < 5; i++) rigAdd(p, "Island", ZoneType.Battlefield, 0);
            for (int i = 0; i < 3; i++) rigAdd(p, "Swamp", ZoneType.Battlefield, 0);
            rigAdd(p, "Doomsday", ZoneType.Hand, 0);
            rigAdd(p, "Traumatize", ZoneType.Hand, 0);
            return;
        }
        if ("phasing".equals(rig)) {      // Island x2 + Swamp x2 in play, Kaito Shizuki in hand: cast, it phases out at the end step and back in at the next untap
            for (int i = 0; i < 2; i++) { rigAdd(p, "Island", ZoneType.Battlefield, 0); rigAdd(p, "Swamp", ZoneType.Battlefield, 0); }
            rigAdd(p, "Kaito Shizuki", ZoneType.Hand, 0);
            return;
        }
        if ("arrow".equals(rig)) {      // 3 Mountain + 3 Island and Prodigal Sorcerer (tap: 1 damage to any target) in play; Lightning Bolt, Shock, Sleep of the Dead
                                        // in hand; the AI has two Grizzly Bears and a Hill Giant: every cast or activation shows an arrow to its target
            for (int i = 0; i < 3; i++) { rigAdd(p, "Mountain", ZoneType.Battlefield, 0); rigAdd(p, "Island", ZoneType.Battlefield, 0); }
            rigAdd(p, "Prodigal Sorcerer", ZoneType.Battlefield, 0);
            for (String name : List.of("Lightning Bolt", "Shock", "Sleep of the Dead")) rigAdd(p, name, ZoneType.Hand, 0);
            for (String name : List.of("Grizzly Bears", "Grizzly Bears", "Hill Giant")) rigAdd(opponent, name, ZoneType.Battlefield, 0);
            return;
        }
        if ("flail".equals(rig)) {      // Bloodthorn Flail ("Equip—Pay {3} or discard a card") + Grizzly Bears + 3 Swamps in play, two Hill Giants in hand to discard:
                                        // activating equip must ask which cost; with the Swamps tapped the discard cost alone must still be offered
            for (int i = 0; i < 3; i++) rigAdd(p, "Swamp", ZoneType.Battlefield, 0);
            for (String name : List.of("Bloodthorn Flail", "Grizzly Bears")) rigAdd(p, name, ZoneType.Battlefield, 0);
            for (String name : List.of("Hill Giant", "Hill Giant")) rigAdd(p, name, ZoneType.Hand, 0);
            return;
        }
        if ("butcher".equals(rig)) {      // Butcher of the Horde + 2 Grizzly Bears in play: sacrificing a Bear must ask vigilance, lifelink or haste
            for (String name : List.of("Mountain", "Plains", "Swamp", "Butcher of the Horde", "Grizzly Bears", "Grizzly Bears")) rigAdd(p, name, ZoneType.Battlefield, 0);
            return;
        }
        if ("gemstone".equals(rig)) {      // you are on the draw (chooseStartingPlayer) with Gemstone Caverns in the opening hand: you must be asked to start
                                           // with it on the battlefield (luck counter), then pick a card to exile from your hand
            for (String name : List.of("Gemstone Caverns", "Lightning Bolt", "Grizzly Bears")) rigAdd(p, name, ZoneType.Hand, 0);
            return;
        }
        if ("wish".equals(rig)) {      // 7 Mountains in play; Wish, Burning Wish and Igneous Inspiration (learn) in hand; sideboard: Lightning Bolt, Fireball, Lava Spike,
                                       // a Mountain, Environmental Sciences and Introduction to Annihilation (Lessons). Wish must let you play one of them this turn,
                                       // Burning Wish fetch a sorcery, learn a Lesson (or discard and draw)
            for (int i = 0; i < 7; i++) rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            for (String name : List.of("Wish", "Burning Wish", "Igneous Inspiration")) rigAdd(p, name, ZoneType.Hand, 0);
            for (String name : List.of("Lightning Bolt", "Fireball", "Lava Spike", "Mountain", "Environmental Sciences", "Introduction to Annihilation")) rigAdd(p, name, ZoneType.Sideboard, 0);
            rigAdd(opponent, "Grizzly Bears", ZoneType.Battlefield, 0);
            return;
        }
        if ("xanathar".equals(rig)) {      // Xanathar, Guild Kingpin + 6 Swamps in play; 12 Grizzly Bears on top of the opponent's library: from your next upkeep you must be
                                           // able to cast the top card of their library with your Swamps (mana of any color)
            for (int i = 0; i < 6; i++) rigAdd(p, "Swamp", ZoneType.Battlefield, 0);
            rigAdd(p, "Xanathar, Guild Kingpin", ZoneType.Battlefield, 0);
            forge.item.PaperCard bears = forge.StaticData.instance().getCommonCards().getUniqueByName("Grizzly Bears");
            for (int i = 0; i < 12; i++) opponent.getZone(ZoneType.Library).add(Card.fromPaperCard(bears, opponent), 0, null);      // on top: green spells to pay with black mana
            return;
        }
        if ("addcost".equals(rig)) {      // 3 Swamps in play; Bitter Triumph (discard a card or pay 3 life) and Iridescent Vinelasher (offspring {2}) in hand with two Grizzly Bears to discard; the AI has a Grizzly Bears
            for (int i = 0; i < 3; i++) rigAdd(p, "Swamp", ZoneType.Battlefield, 0);
            for (String name : List.of("Bitter Triumph", "Iridescent Vinelasher", "Grizzly Bears", "Grizzly Bears")) rigAdd(p, name, ZoneType.Hand, 0);
            rigAdd(opponent, "Grizzly Bears", ZoneType.Battlefield, 0);
            return;
        }
        if ("station".equals(rig)) {      // Pinnacle Kill-Ship (Station 7) in play with Grizzly Bears (2), Hill Giant (3) and Craw Wurm (6) to tap for it: the player must pick the creature and the charge counters must show
            for (String name : List.of("Pinnacle Kill-Ship", "Grizzly Bears", "Hill Giant", "Craw Wurm")) rigAdd(p, name, ZoneType.Battlefield, 0);
            return;
        }
        if ("relic".equals(rig)) {      // Relic of Legends in play with Isamaru, Akroma, Angel of Fury, Grizzly Bears and Hill Giant; Searing Spear ({1}{R}) and Impulse ({1}{U}, an instant) in hand: the player must pick which legendary creature to tap for mana
            for (String name : List.of("Relic of Legends", "Isamaru, Hound of Konda", "Akroma, Angel of Fury", "Grizzly Bears", "Hill Giant")) rigAdd(p, name, ZoneType.Battlefield, 0);
            for (String name : List.of("Searing Spear", "Impulse")) rigAdd(p, name, ZoneType.Hand, 0);
            return;
        }
        if ("topreveal".equals(rig)) {      // Oracle of Mul Daya + 4 Forests in play, Lantern of Insight ({3}: both players play with their top card revealed) in hand: the top card of a library must show face-up while an effect lets us look at it
            for (String name : List.of("Oracle of Mul Daya", "Forest", "Forest", "Forest", "Forest")) rigAdd(p, name, ZoneType.Battlefield, 0);
            rigAdd(p, "Lantern of Insight", ZoneType.Hand, 0);
            return;
        }
        if ("battle".equals(rig)) {      // battles as attack targets: you hold Invasion of Zendikar (the AI protects it) and two Grizzly Bears that can attack it; the AI holds Invasion of Ikoria (you protect it) and a Hill Giant that may attack it
            for (int i = 0; i < 3; i++) rigAdd(p, "Forest", ZoneType.Battlefield, 0);
            for (int i = 0; i < 2; i++) rigAdd(p, "Grizzly Bears", ZoneType.Battlefield, 0);
            rigAdd(p, "Invasion of Zendikar", ZoneType.Battlefield, 0);
            rigAdd(opponent, "Invasion of Ikoria", ZoneType.Battlefield, 0);
            rigAdd(opponent, "Hill Giant", ZoneType.Battlefield, 0);
            return;
        }
        if ("reflect".equals(rig)) {      // Reflecting Pool, Island, Plains and Mountain in play; Lightning Bolt, Wrath of God and Counterspell in hand: the Pool is a mana ability that makes what the other lands could, so it must be offered for a manual tap and pay for spells
            for (String name : List.of("Reflecting Pool", "Island", "Plains", "Mountain")) rigAdd(p, name, ZoneType.Battlefield, 0);
            for (String name : List.of("Lightning Bolt", "Wrath of God", "Counterspell")) rigAdd(p, name, ZoneType.Hand, 0);
            return;
        }
        if ("reduce".equals(rig)) {      // Goblin Anarchomancer, 3 Mountains and an Island in play; Hill Giant ({3}{R}, red: costs {2}{R}) and Lightning Bolt in hand: the reduced cost must be shown and auto-tapped, leaving the spare land untapped
            for (int i = 0; i < 3; i++) rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            rigAdd(p, "Island", ZoneType.Battlefield, 0);
            rigAdd(p, "Goblin Anarchomancer", ZoneType.Battlefield, 0);
            for (String name : List.of("Hill Giant", "Lightning Bolt")) rigAdd(p, name, ZoneType.Hand, 0);
            return;
        }
        if ("sprawl".equals(rig)) {      // 3 Forests in play; Utopia Sprawl (choose a color), Wild Growth, Lightning Bolt ({R}) and Hill Giant ({3}{R}) in hand: the Auras' extra mana must count for what is castable and auto-tapped
            for (int i = 0; i < 3; i++) rigAdd(p, "Forest", ZoneType.Battlefield, 0);
            for (String name : List.of("Utopia Sprawl", "Wild Growth", "Lightning Bolt", "Hill Giant")) rigAdd(p, name, ZoneType.Hand, 0);
            return;
        }
        if ("divide".equals(rig)) {      // 6 Mountains + 6 Forests, The Earth Crystal and Grizzly Bears x2 in play; Fury (hard cast {3}{R}{R} or evoke), Pyrokinesis in hand; the AI has Grizzly Bears, Hill Giant, Craw Wurm and Mortician Beetle: the damage / counters must be divided (one target takes all, several ask the distribution spinners)
            for (int i = 0; i < 6; i++) { rigAdd(p, "Mountain", ZoneType.Battlefield, 0); rigAdd(p, "Forest", ZoneType.Battlefield, 0); }
            for (String name : List.of("The Earth Crystal", "Grizzly Bears", "Grizzly Bears")) rigAdd(p, name, ZoneType.Battlefield, 0);
            for (String name : List.of("Fury", "Pyrokinesis")) rigAdd(p, name, ZoneType.Hand, 0);
            for (String name : List.of("Grizzly Bears", "Hill Giant", "Craw Wurm", "Mortician Beetle")) rigAdd(opponent, name, ZoneType.Battlefield, 0);
            return;
        }
        if ("emrakul".equals(rig)) {      // 13 Wastes + Eldrazi Temple in play, Emrakul, the Promised End and Kozilek's Command in hand: cast Emrakul targeting the opponent and play its next turn yourself; Kozilek's Command must ask X before any mana is tapped
            for (int i = 0; i < 13; i++) rigAdd(p, "Wastes", ZoneType.Battlefield, 0);
            rigAdd(p, "Eldrazi Temple", ZoneType.Battlefield, 0);
            for (String name : List.of("Emrakul, the Promised End", "Kozilek's Command")) rigAdd(p, name, ZoneType.Hand, 0);
            // the controlled player's whole kit: every color of land, a creature with a tap ability, and spells of each kind (targeted, X, modal, instant, sorcery, land drop)
            for (String land : List.of("Mountain", "Island", "Swamp", "Forest", "Plains")) for (int i = 0; i < 2; i++) rigAdd(opponent, land, ZoneType.Battlefield, 0);
            for (String name : List.of("Prodigal Sorcerer", "Grizzly Bears")) rigAdd(opponent, name, ZoneType.Battlefield, 0);
            for (String name : List.of("Hill Giant", "Lightning Bolt", "Fireball", "Counterspell", "Divination", "Giant Growth", "Serra Angel", "Mountain")) rigAdd(opponent, name, ZoneType.Hand, 0);
            return;
        }
        if ("azcanta".equals(rig)) {      // Search for Azcanta + 3 Islands in play, 6 cards in the graveyard: the first upkeep's surveil can put a 7th there and transform it;
                                          // a second Azcanta in hand to cast. The client must show it as double-faced (othersideGrpId), not "Can't Transform"
            for (int i = 0; i < 3; i++) rigAdd(p, "Island", ZoneType.Battlefield, 0);
            rigAdd(p, "Search for Azcanta", ZoneType.Battlefield, 0);
            for (int i = 0; i < 6; i++) rigAdd(p, "Grizzly Bears", ZoneType.Graveyard, 0);
            rigAdd(p, "Search for Azcanta", ZoneType.Hand, 0);
            return;
        }
        if ("coverup".equals(rig)) {      // Deadly Cover-Up ({3}{B}{B}) with 5 Swamps and evidence to collect (Hill Giant + Grizzly Bears in my graveyard = 6): the AI has Sheoldred,
                                          // the Apocalypse in play, in hand and in its graveyard. After the wrath, "exile a card from an opponent's graveyard" must let me
                                          // pick the Sheoldred that just died (it was offered under her battlefield id), then every copy goes
            for (int i = 0; i < 5; i++) rigAdd(p, "Swamp", ZoneType.Battlefield, 0);
            rigAdd(p, "Deadly Cover-Up", ZoneType.Hand, 0);
            rigAdd(p, "Hill Giant", ZoneType.Graveyard, 0);
            rigAdd(p, "Grizzly Bears", ZoneType.Graveyard, 0);
            rigAdd(opponent, "Sheoldred, the Apocalypse", ZoneType.Battlefield, 0);
            rigAdd(opponent, "Grizzly Bears", ZoneType.Battlefield, 0);
            rigAdd(opponent, "Sheoldred, the Apocalypse", ZoneType.Hand, 0);
            rigAdd(opponent, "Sheoldred, the Apocalypse", ZoneType.Graveyard, 0);
            rigAdd(opponent, "Lightning Bolt", ZoneType.Graveyard, 0);
            return;
        }
        if ("mdfc".equals(rig)) {      // modal double-faced cards in hand: Clearwater Pathway // Murkwater Pathway (land // land), Shatterskull Smashing (spell // land,
                                       // {X}{R}{R}) and Valakut Awakening (spell // land): each must offer both faces (the client's Back Side chooser) instead of playing the front
            for (int i = 0; i < 4; i++) rigAdd(p, "Island", ZoneType.Battlefield, 0);
            for (int i = 0; i < 3; i++) rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            for (int i = 0; i < 2; i++) rigAdd(p, "Forest", ZoneType.Battlefield, 0);      // {G}{G} for Augmenter Pugilist
            rigAdd(p, "Grizzly Bears", ZoneType.Battlefield, 0);      // Echoing Equation ({3}{U}{U}) needs a creature of mine to target
            rigAdd(p, "Clearwater Pathway", ZoneType.Hand, 0);
            rigAdd(p, "Shatterskull Smashing", ZoneType.Hand, 0);
            rigAdd(p, "Valakut Awakening", ZoneType.Hand, 0);
            rigAdd(p, "Hydroelectric Specimen", ZoneType.Hand, 0);      // creature // land
            rigAdd(p, "Hydroelectric Specimen", ZoneType.Hand, 0);
            rigAdd(p, "Augmenter Pugilist", ZoneType.Hand, 0);      // creature // sorcery: the back face is a CastMDFC action
            rigAdd(opponent, "Grizzly Bears", ZoneType.Battlefield, 0);
            return;
        }
        if ("bo3pips".equals(rig)) {      // best of three: 3 Mountains in play and 2 Lightning Bolts in hand, the AI at 3 life: bolt it, the game is won in one turn.
                                          // After game 1 my win pip must be lit (also during game 2), after game 2 both
            for (int i = 0; i < 3; i++) rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            rigAdd(p, "Lightning Bolt", ZoneType.Hand, 0);
            rigAdd(p, "Lightning Bolt", ZoneType.Hand, 0);
            opponent.setLife(3, null);
            return;
        }
        if ("gollum".equals(rig)) {      // Swamp x3 in play, Gollum, Riddle Master in hand: casting it must ask odd or even (client parity buttons)
            for (int i = 0; i < 3; i++) rigAdd(p, "Swamp", ZoneType.Battlefield, 0);
            rigAdd(p, "Gollum, Riddle Master", ZoneType.Hand, 0);
            return;
        }
        if ("xantcha".equals(rig)) {      // Xantcha, Sleeper Agent under the AI's control ("{3}: Xantcha's controller loses 2 life and you draw a card. Any player may
                                          // activate this ability."), 4 Swamps + 4 Mountains, a second Xantcha in hand: the ability must be offered on the AI's Xantcha, on
                                          // my turn and on the AI's; casting mine gives it to the AI (one opponent: no question)
            for (int i = 0; i < 4; i++) { rigAdd(p, "Swamp", ZoneType.Battlefield, 0); rigAdd(p, "Mountain", ZoneType.Battlefield, 0); }
            rigAdd(p, "Xantcha, Sleeper Agent", ZoneType.Hand, 0);
            rigAdd(p, "Xantcha, Sleeper Agent", ZoneType.Battlefield, 0);      // mine, entering under the AI's control (its replacement)
            for (Card c : game.getCardsIn(ZoneType.Battlefield)) {
                if (!c.getName().startsWith("Xantcha")) continue;
                if (c.getController() != opponent) {      // a hand-placed card may skip the replacement
                    c.setController(opponent, game.getNextTimestamp());
                    game.getAction().controllerChangeZoneCorrection(c);
                }
                System.out.println("[mtga] rig: Xantcha controlled by " + c.getController() + ", owned by " + c.getOwner());
            }
            return;
        }
        if ("rollick".equals(rig)) {      // Deadly Rollick ("if you control a commander, you may cast this spell without paying its mana cost") with 4 Swamps
                                          // untapped and a commander (Isamaru) in play: both casts must be offered, the free one too. The AI has creatures to exile
            for (int i = 0; i < 4; i++) rigAdd(p, "Swamp", ZoneType.Battlefield, 0);
            Card cmdr = rigAdd(p, "Isamaru, Hound of Konda", ZoneType.Battlefield, 0);
            if (cmdr != null) cmdr.setCommander(true);
            for (int i = 0; i < 2; i++) rigAdd(p, "Deadly Rollick", ZoneType.Hand, 0);
            rigAdd(opponent, "Grizzly Bears", ZoneType.Battlefield, 0);
            rigAdd(opponent, "Hill Giant", ZoneType.Battlefield, 0);
            return;
        }
        if ("mutate".equals(rig)) {      // Parcelbeast and Gemrazer (mutate) + 3 Forests and 3 Islands, Grizzly Bears to mutate onto: the over/under choice
                                         // and the merged card's text (all abilities, the names of the cards under it). The AI has an artifact for Gemrazer
            for (int i = 0; i < 3; i++) { rigAdd(p, "Forest", ZoneType.Battlefield, 0); rigAdd(p, "Island", ZoneType.Battlefield, 0); }
            rigAdd(p, "Grizzly Bears", ZoneType.Battlefield, 0);
            rigAdd(p, "Parcelbeast", ZoneType.Hand, 0);
            rigAdd(p, "Gemrazer", ZoneType.Hand, 0);
            rigAdd(opponent, "Ornithopter", ZoneType.Battlefield, 0);
            return;
        }
        if ("foretell".equals(rig)) {      // Saw It Coming, Doomskar and Behold the Multiverse (foretell, {2}) + 3 Plains and 3 Islands: a foretold card must stay
                                           // visible to me (face down for the opponent), shown as foretold, and castable for its foretell cost on a later turn
            for (int i = 0; i < 3; i++) { rigAdd(p, "Plains", ZoneType.Battlefield, 0); rigAdd(p, "Island", ZoneType.Battlefield, 0); }
            for (String n : List.of("Saw It Coming", "Doomskar", "Behold the Multiverse")) rigAdd(p, n, ZoneType.Hand, 0);
            rigAdd(opponent, "Grizzly Bears", ZoneType.Battlefield, 0);
            return;
        }
        if ("suspend".equals(rig)) {      // Ancestral Vision (suspend 4) and Rift Bolt (suspend 1) + 2 Islands and a Mountain: the time counters must show on the
                                          // suspended cards in exile and count down at each upkeep
            for (int i = 0; i < 2; i++) rigAdd(p, "Island", ZoneType.Battlefield, 0);
            rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            rigAdd(p, "Ancestral Vision", ZoneType.Hand, 0);
            rigAdd(p, "Rift Bolt", ZoneType.Hand, 0);
            return;
        }
        if ("snapback".equals(rig)) {      // Snapcaster Mage in hand + 3 Islands and a Mountain, Lightning Bolt and Rift Bolt in the graveyard: the card given
                                           // flashback until end of turn is kept by the hand while it lasts, then goes back to the graveyard pile
            for (int i = 0; i < 3; i++) rigAdd(p, "Island", ZoneType.Battlefield, 0);
            rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            rigAdd(p, "Snapcaster Mage", ZoneType.Hand, 0);
            rigAdd(p, "Lightning Bolt", ZoneType.Graveyard, 0);
            rigAdd(p, "Rift Bolt", ZoneType.Graveyard, 0);
            return;
        }
        if ("anor".equals(rig)) {      // Flame of Anor (choose one; two with a Wizard) + 3 Mountains and 3 Islands and Snapcaster Mage (a Wizard): every mode must be
                                       // offered, the AI has an artifact (Ornithopter) and a creature (Grizzly Bears)
            for (int i = 0; i < 3; i++) { rigAdd(p, "Mountain", ZoneType.Battlefield, 0); rigAdd(p, "Island", ZoneType.Battlefield, 0); }
            rigAdd(p, "Snapcaster Mage", ZoneType.Battlefield, 0);
            for (int i = 0; i < 2; i++) rigAdd(p, "Flame of Anor", ZoneType.Hand, 0);
            rigAdd(opponent, "Ornithopter", ZoneType.Battlefield, 0);
            rigAdd(opponent, "Grizzly Bears", ZoneType.Battlefield, 0);
            return;
        }
        if ("telepathy".equals(rig)) {      // Telepathy (opponents play with their hands revealed) + an Island; the AI holds Hill Giant and Lightning Bolt besides its lands
            rigAdd(p, "Island", ZoneType.Battlefield, 0);
            rigAdd(p, "Telepathy", ZoneType.Hand, 0);
            rigAdd(opponent, "Hill Giant", ZoneType.Hand, 0);
            rigAdd(opponent, "Lightning Bolt", ZoneType.Hand, 0);
            return;
        }
        if ("trigorder".equals(rig)) {      // Biogenic Ooze and Alert Heedbonder (both "at the beginning of your end step") in play: the player orders the two triggers
            rigAdd(p, "Forest", ZoneType.Battlefield, 0);
            rigAdd(p, "Biogenic Ooze", ZoneType.Battlefield, 0);
            rigAdd(p, "Alert Heedbonder", ZoneType.Battlefield, 0);
            return;
        }
        if ("theend".equals(rig)) {      // The End (exile target creature; search its controller's graveyard, hand and library for cards with that name) +
                                         // 2 Swamps; the AI has Grizzly Bears in play, two in its library and one in hand: the searched library must not stay visible
            for (int i = 0; i < 2; i++) rigAdd(p, "Swamp", ZoneType.Battlefield, 0);
            rigAdd(p, "The End", ZoneType.Hand, 0);
            rigAdd(opponent, "Grizzly Bears", ZoneType.Battlefield, 0);
            for (int i = 0; i < 2; i++) rigAdd(opponent, "Grizzly Bears", ZoneType.Library, 0);
            rigAdd(opponent, "Grizzly Bears", ZoneType.Hand, 0);
            return;
        }
        if ("unlesssac".equals(rig)) {      // "unless that player sacrifices": the AI's Rottenmouth Viper (attacks: lose 4 life unless you sacrifice a nonland permanent or
                                            // discard) and my Way of the Deathbringer (its Jace's -2: "you may sacrifice a creature"). 4 Swamps, 2 Grizzly Bears and a Mind
                                            // Stone in play: paying must ask which permanent, not pick one for the player
            for (int i = 0; i < 4; i++) rigAdd(p, "Swamp", ZoneType.Battlefield, 0);
            for (int i = 0; i < 2; i++) rigAdd(p, "Grizzly Bears", ZoneType.Battlefield, 0);
            rigAdd(p, "Mind Stone", ZoneType.Battlefield, 0);
            rigAdd(p, "Way of the Deathbringer", ZoneType.Hand, 0);
            rigAdd(opponent, "Rottenmouth Viper", ZoneType.Battlefield, 0);
            return;
        }
        if ("tablet".equals(rig)) {      // Tablet of Discovery ("mill a card. You may play that card this turn") x2 + 6 Mountains; a Lightning Bolt on top of my library,
                                         // Mountains under it: the milled Bolt is castable from the graveyard this turn only (then it leaves the hand area), the milled
                                         // Mountain is playable as the land drop and listed by the hand even once the land drop is spent (a Mountain in hand to spend it)
            for (int i = 0; i < 6; i++) rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            for (int i = 0; i < 2; i++) rigAdd(p, "Tablet of Discovery", ZoneType.Hand, 0);
            rigAdd(p, "Mountain", ZoneType.Hand, 0);      // played first, the milled Mountain waits by the hand with the land drop spent
            forge.item.PaperCard bolt = forge.StaticData.instance().getCommonCards().getUniqueByName("Lightning Bolt");
            if (bolt != null) {
                Card c = Card.fromPaperCard(bolt, p);
                c.setGameTimestamp(game.getNextTimestamp());
                p.getZone(ZoneType.Library).add(c, 0);
                System.out.println("[mtga] rig: Lightning Bolt on top of the library, instance " + iid(c));
            }
            return;
        }
        if ("duress".equals(rig)) {      // Duress + a Swamp; the AI holds Hill Giant, Lightning Bolt and Shock besides its lands: the revealed hand stays known while
                                         // those cards stay there, the cards the AI draws later stay hidden
            rigAdd(p, "Swamp", ZoneType.Battlefield, 0);
            rigAdd(p, "Duress", ZoneType.Hand, 0);
            for (String n : List.of("Hill Giant", "Lightning Bolt", "Shock")) rigAdd(opponent, n, ZoneType.Hand, 0);
            return;
        }
        if ("flunkies".equals(rig)) {      // Mogg Flunkies ("can't attack alone") is my only creature; the AI is passive: declaring it alone must be refused
                                           // (the client's CannotAttackAlone warning keeps Submit off), and taking it back must end the declaration
            for (int i = 0; i < 3; i++) rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            rigAdd(p, "Mogg Flunkies", ZoneType.Battlefield, 0);
            return;
        }
        if ("dmgassign".equals(rig)) {      // Prized Unicorn (all creatures able to block it do so) + a Forest; the AI has two Ornithopters (0/2, they never attack, so they are
                                            // untapped on my turn): attacking, the Unicorn is blocked by both and I divide its 2 damage in the assign-damage browser
                                            // (both on one, or one each)
            rigAdd(p, "Forest", ZoneType.Battlefield, 0);
            rigAdd(p, "Prized Unicorn", ZoneType.Battlefield, 0);
            for (int i = 0; i < 2; i++) rigAdd(opponent, "Ornithopter", ZoneType.Battlefield, 0);
            return;
        }
        if ("conjure".equals(rig)) {      // Toralf's Disciple (haste; attacking conjures four Lightning Bolts into my library) + 2 Mountains: the made cards
                                          // must be announced (CardCreated), not appear in the library without a word
            for (int i = 0; i < 2; i++) rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            rigAdd(p, "Toralf's Disciple", ZoneType.Battlefield, 0);
            return;
        }
        if ("xtargets".equals(rig)) {      // Indomitable Creativity ({X}{R}{R}: destroy X target artifacts and/or creatures) + 6 Mountains; the AI has one
                                           // Grizzly Bears: X goes up to the legal targets (1), not the mana (4); more would leave the targets unanswerable
            for (int i = 0; i < 6; i++) rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            rigAdd(p, "Indomitable Creativity", ZoneType.Hand, 0);
            rigAdd(opponent, "Grizzly Bears", ZoneType.Battlefield, 0);
            return;
        }
        if ("minusx".equals(rig)) {      // Chandra, Chill of Compliance (loyalty 3, [-X]: tap target artifact or creature, X stun counters) + 3 Islands; the AI has
                                         // Ornithopter and Wall of Stone: the -X must ask for X, 0 up to her loyalty (the AI's cost payment picked it before)
            for (int i = 0; i < 3; i++) rigAdd(p, "Island", ZoneType.Battlefield, 0);
            rigAdd(p, "Chandra, Chill of Compliance", ZoneType.Battlefield, 3);
            for (String name : List.of("Ornithopter", "Wall of Stone")) rigAdd(opponent, name, ZoneType.Battlefield, 0);      // targets that can't hurt her
            return;
        }
        if ("pandemonium".equals(rig)) {      // Pandemonium in play, 4 Mountains + 2 Goblin Piker in hand; the AI has 3 Mountains + 3 Goblin Piker in hand. When the AI's
                                              // creature enters, the AI (that creature's controller) picks the target, not Pandemonium's controller; mine ask me
            for (int i = 0; i < 4; i++) rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            rigAdd(p, "Pandemonium", ZoneType.Battlefield, 0);
            for (int i = 0; i < 2; i++) rigAdd(p, "Goblin Piker", ZoneType.Hand, 0);
            for (int i = 0; i < 3; i++) rigAdd(opponent, "Mountain", ZoneType.Battlefield, 0);
            for (int i = 0; i < 3; i++) rigAdd(opponent, "Goblin Piker", ZoneType.Hand, 0);
            return;
        }
        if ("chimes".equals(rig)) {      // Victory Chimes ("{T}: A player of your choice adds {C}") + 3 Mountains in play, Hill Giant in hand: tapping the Chimes must ask
                                         // which player (the avatars light up); it untaps in the AI's untap step, so it can feed the AI too
            for (int i = 0; i < 3; i++) rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            rigAdd(p, "Victory Chimes", ZoneType.Battlefield, 0);
            rigAdd(p, "Hill Giant", ZoneType.Hand, 0);
            return;
        }
        if ("exert".equals(rig)) {      // Ahn-Crop Crasher and Glorybringer ("You may exert ... as it attacks") + Grizzly Bears in play; the AI has Grizzly Bears and Hill Giant:
                                        // clicking an exerter to attack must offer Attack / Exert; exerting fires the "when you do" trigger and the creature stays tapped next untap
            for (int i = 0; i < 5; i++) rigAdd(p, "Mountain", ZoneType.Battlefield, 0);
            for (String name : List.of("Ahn-Crop Crasher", "Glorybringer", "Grizzly Bears")) rigAdd(p, name, ZoneType.Battlefield, 0);
            for (String name : List.of("Grizzly Bears", "Hill Giant")) rigAdd(opponent, name, ZoneType.Battlefield, 0);
            return;
        }
        if ("charm".equals(rig)) {      // 3 Islands + 3 Swamps, 2 Vision Charm + 2 Funeral Charm in hand (cards our generated database holds, without client modal
                                        // abilities); the AI has Ornithopter (an artifact to phase out) and Grizzly Bears: each charm must ask its mode
            for (int i = 0; i < 3; i++) { rigAdd(p, "Island", ZoneType.Battlefield, 0); rigAdd(p, "Swamp", ZoneType.Battlefield, 0); }
            for (String name : List.of("Vision Charm", "Vision Charm", "Funeral Charm", "Funeral Charm")) rigAdd(p, name, ZoneType.Hand, 0);
            for (String name : List.of("Ornithopter", "Grizzly Bears")) rigAdd(opponent, name, ZoneType.Battlefield, 0);
            return;
        }
        if ("cam".equals(rig)) {      // Sewer-veillance Cam + 4 Islands in hand/play, my tapped Grizzly Bears and an untapped Hill Giant; the AI has an untapped Craw Wurm and a tapped Grizzly Bears:
                                      // the enters trigger must ask tap or untap for any of them (it only ever tapped the opponent's / untapped mine), and so must the sacrifice-free leave trigger
            for (int i = 0; i < 5; i++) rigAdd(p, "Island", ZoneType.Battlefield, 0);
            rigAdd(p, "Sewer-veillance Cam", ZoneType.Hand, 0);
            rigAdd(p, "Sewer-veillance Cam", ZoneType.Hand, 0);
            rigAdd(p, "Grizzly Bears", ZoneType.Battlefield, 0);
            for (Card c : p.getCardsIn(ZoneType.Battlefield)) if (c.getName().equals("Grizzly Bears")) c.setTapped(true);
            rigAdd(p, "Hill Giant", ZoneType.Battlefield, 0);
            rigAdd(opponent, "Craw Wurm", ZoneType.Battlefield, 0);
            rigAdd(opponent, "Grizzly Bears", ZoneType.Battlefield, 0);
            for (Card c : opponent.getCardsIn(ZoneType.Battlefield)) if (c.getName().equals("Grizzly Bears")) c.setTapped(true);
            return;
        }
        if ("ghast".equals(rig)) {      // 2 Shambling Ghast (dies: choose one, -1/-1 on an opponent's creature or a Treasure) + Carrion Feeder and Bloodthrone Vampire
                                        // (sacrifice a creature, free / {B}) in play; the AI has two Grizzly Bears, a Hill Giant and a Mortician Beetle to target
            for (int i = 0; i < 4; i++) rigAdd(p, "Swamp", ZoneType.Battlefield, 0);
            for (String name : List.of("Shambling Ghast", "Shambling Ghast", "Carrion Feeder", "Bloodthrone Vampire")) rigAdd(p, name, ZoneType.Battlefield, 0);
            for (String name : List.of("Grizzly Bears", "Grizzly Bears", "Hill Giant", "Mortician Beetle")) rigAdd(opponent, name, ZoneType.Battlefield, 0);
            return;
        }
        if ("venture".equals(rig)) {      // Forest x8 + Nadaar, Selfless Paladin (venture when it attacks) in play, Avenging Hunter (take the initiative)
                                          // the first venture enters Undercity's Secret Entrance, the next one (Nadaar attacking, or the next upkeep) must ask which room: Forge or Lost Well
            for (int i = 0; i < 8; i++) rigAdd(p, "Forest", ZoneType.Battlefield, 0);
            rigAdd(p, "Nadaar, Selfless Paladin", ZoneType.Battlefield, 0);
            rigAdd(p, "Avenging Hunter", ZoneType.Hand, 0);
            return;
        }
        if ("room".equals(rig)) {      // Plains x6 in play, Surgical Suite (Room) in hand, a Grizzly Bears in the graveyard (the unlock trigger's target)
            for (int i = 0; i < 6; i++) rigAdd(p, "Plains", ZoneType.Battlefield, 0);
            rigAdd(p, "Grizzly Bears", ZoneType.Graveyard, 0);
            rigAdd(p, "Surgical Suite", ZoneType.Hand, 0);
            return;
        }
        if ("evoke".equals(rig)) {      // Island x6 in play; Mulldrifter x2 in hand (evoke one, hard-cast the other: the stack must name the evoke trigger "Evoke")
            for (int i = 0; i < 6; i++) rigAdd(p, "Island", ZoneType.Battlefield, 0);
            for (int i = 0; i < 2; i++) rigAdd(p, "Mulldrifter", ZoneType.Hand, 0);
            return;
        }
        if ("scepter".equals(rig)) {      // Plains x5 in play; Isochron Scepter, Orim's Chant, Wrath of the Skies in hand
            // made by name (rigAdd): the default playtest deck replaces the rig's deck, so taking them from the library found nothing
            for (int i = 0; i < 5; i++) rigAdd(p, "Plains", ZoneType.Battlefield, 0);
            for (String name : List.of("Isochron Scepter", "Orim's Chant", "Wrath of the Skies")) rigAdd(p, name, ZoneType.Hand, 0);
            return;
        }
        if ("bos".equals(rig)) {      // Forest x3 in play, Boseiju in hand, the AI's Command Tower in play: play the land or channel it
            for (String name : List.of("Forest", "Forest", "Forest", "Boseiju, Who Endures", "Cavern of Souls", "Unholy Annex // Ritual Chamber")) {
                Card pick = null;
                for (Card c : p.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals(name) && (pick == null || c.getId() < pick.getId())) pick = c;
                }
                if (pick == null) continue;
                if (name.startsWith("Boseiju") || name.startsWith("Cavern") || name.startsWith("Unholy")) game.getAction().moveToHand(pick, null);
                else game.getAction().moveToPlay(pick, null, forge.game.ability.AbilityKey.newMap());
                System.out.println("[mtga] rig: " + name + " instance " + iid(pick));
            }
            for (Card c : opponent.getCardsIn(ZoneType.Library)) {
                if (!c.getName().equals("Command Tower")) continue;
                game.getAction().moveToPlay(c, null, forge.game.ability.AbilityKey.newMap());
                break;
            }
            return;
        }
        if ("pt".equals(rig) || "ptk".equals(rig)) {      // playtest deck: Island + Mountain in play (ptk: 5 lands, kicker); shockland, Wilds, Brainstorm, Elves, Bonecrusher, Burst Lightning in hand
            List<String> names = new ArrayList<>(List.of("Island", "Mountain", "Breeding Pool", "Evolving Wilds", "Brainstorm", "Llanowar Elves", "Bonecrusher Giant", "Burst Lightning"));
            if ("ptk".equals(rig)) {
                names.addAll(0, List.of("Island", "Mountain", "Forest", "Command Tower"));
                names.add("Cultivate");
            }
            for (String name : names) {
                Card pick = null;
                for (Card c : p.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals(name) && (pick == null || c.getId() < pick.getId())) pick = c;
                }
                if (pick == null) continue;
                if (List.of("Island", "Mountain", "Forest", "Command Tower").contains(name)) game.getAction().moveToPlay(pick, null, forge.game.ability.AbilityKey.newMap());
                else game.getAction().moveToHand(pick, null);
                System.out.println("[mtga] rig: " + name + " instance " + iid(pick));
            }
            return;
        }
        if ("ptn".equals(rig)) {      // playtest deck: ninjutsu + dual-land colors. In play: Spirebluff Canal, Island, Mountain, Llanowar Elves, Birds (no sickness); hand: Ninja of the Deep Hours, Stormchaser's Talent
            for (String name : List.of("Spirebluff Canal", "Island", "Mountain", "Llanowar Elves", "Birds of Paradise", "Ninja of the Deep Hours", "Stormchaser's Talent")) {
                Card pick = null;
                for (Card c : p.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals(name) && (pick == null || c.getId() < pick.getId())) pick = c;
                }
                if (pick == null) continue;
                if (name.startsWith("Ninja") || name.startsWith("Stormchaser")) game.getAction().moveToHand(pick, null);
                else {
                    game.getAction().moveToPlay(pick, null, forge.game.ability.AbilityKey.newMap());
                    pick.setSickness(false);
                }
                System.out.println("[mtga] rig: " + name + " instance " + iid(pick));
            }
            return;
        }
        if ("nc".equals(rig)) {      // newcards deck: Swamp, Forest, Grizzly Bears (no sickness) in play; Blade of the Bloodchief in hand
            for (String name : List.of("Swamp", "Forest", "Grizzly Bears", "Blade of the Bloodchief")) {
                Card pick = null;
                for (Card c : p.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals(name) && (pick == null || c.getId() < pick.getId())) pick = c;
                }
                if (pick == null) continue;
                if (name.startsWith("Blade")) game.getAction().moveToHand(pick, null);
                else {
                    game.getAction().moveToPlay(pick, null, forge.game.ability.AbilityKey.newMap());
                    pick.setSickness(false);
                }
                System.out.println("[mtga] rig: " + name + " instance " + iid(pick));
            }
            return;
        }
        if ("nf".equals(rig)) {      // newfaces deck: Island x2, Forest, Mountain, Aberrant Researcher + Akki Lavarunner (no sickness) in
                                     // play; Beck // Call in hand; Lightning Bolt on top (upkeep mill -> Researcher transforms)
            // (a second Akki Lavarunner goes to the hand: the mulligan browser shows its rules text full size)
            for (String name : List.of("Island", "Island", "Forest", "Mountain", "Aberrant Researcher", "Akki Lavarunner", "Beck // Call", "Lightning Bolt", "Akki Lavarunner")) {
                Card pick = null;
                for (Card c : p.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals(name) && (pick == null || c.getId() < pick.getId())) pick = c;
                }
                if (pick == null) continue;
                if (name.startsWith("Beck") || p.getCardsIn(ZoneType.Battlefield).anyMatch(c -> c.getName().equals(name) && name.startsWith("Akki"))) {
                    game.getAction().moveToHand(pick, null);
                }
                else if (name.equals("Lightning Bolt")) game.getAction().moveToLibrary(pick, 0, null);
                else {
                    game.getAction().moveToPlay(pick, null, forge.game.ability.AbilityKey.newMap());
                    pick.setSickness(false);
                }
                System.out.println("[mtga] rig: " + name + " instance " + iid(pick));
            }
            return;
        }
        if ("et".equals(rig)) {      // eldrazi deck: Eldrazi Temple, Wastes, Swamp in play; Kozilek's Command, Thought-Knot Seer, Dismember,
                                     // Ugin's Labyrinth (imprint) and Ulamog's Crusher (a card it can exile) in hand
            for (String name : List.of("Eldrazi Temple", "Wastes", "Swamp", "Kozilek's Command", "Thought-Knot Seer", "Dismember",
                    "Ugin's Labyrinth", "Ulamog's Crusher")) {
                Card pick = null;
                for (Card c : p.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals(name) && (pick == null || c.getId() < pick.getId())) pick = c;
                }
                if (pick == null) continue;
                if (List.of("Eldrazi Temple", "Wastes", "Swamp").contains(name)) game.getAction().moveToPlay(pick, null, forge.game.ability.AbilityKey.newMap());
                else game.getAction().moveToHand(pick, null);
                System.out.println("[mtga] rig: " + name + " instance " + iid(pick));
            }
            return;
        }
        if ("sire".equals(rig)) {      // sire deck: Eldrazi Temple x2, Forest, Ugin's Labyrinth (Emrakul exiled with it) in play,
                                       // Sire of Seven Deaths in hand: {7} from 2+2+2+1 with auto payment
            Card lab = null;
            for (String name : List.of("Eldrazi Temple", "Eldrazi Temple", "Forest", "Ugin's Labyrinth", "Emrakul, the Aeons Torn", "Sire of Seven Deaths")) {
                Card pick = null;
                for (Card c : p.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals(name) && (pick == null || c.getId() < pick.getId())) pick = c;
                }
                if (pick == null) continue;
                if (name.startsWith("Sire")) game.getAction().moveToHand(pick, null);
                else if (name.startsWith("Emrakul")) {
                    Card exiled = game.getAction().exile(pick, null, null);
                    exiled.setExiledWith(lab);
                    exiled.setExiledBy(p);
                    lab.addExiledCard(exiled);
                }
                else {
                    // no ETB triggers: the imprint is set up by hand above
                    Card in = game.getAction().moveTo(ZoneType.Battlefield, pick, null, null);
                    if (name.equals("Ugin's Labyrinth")) lab = in;
                }
                System.out.println("[mtga] rig: " + name + " instance " + iid(pick));
            }
            return;
        }
        if ("fc".equals(rig)) {
            // Playtest for the phase ladder, Full Control, the "Pay" prompt and Undo. You go first.
            //  - phase-ladder click on the opponent's Upkeep -> priority there (Isochron Scepter + Orim's Chant, Silence)
            //  - Full Control (Ctrl, then Shift) -> priority in every step; payment by hand with an Auto Pay button
            //  - Undo: tap a land by hand; or start Swords (targets), Sphinx's Revelation (X), Scepter's imprint, and undo
            //  - Hallowed Fountain paying generic mana with Auto Pay: no color question
            //  - Wrath of the Skies ({X}{W}{W}): X energy, then "pay any amount of {E}?" (destroys the AI's Bears at 2+, and your Scepter too)
            for (String name : List.of("Plains", "Plains", "Plains", "Plains", "Island", "Island", "Hallowed Fountain")) rigAdd(p, name, ZoneType.Battlefield, 0);
            for (String name : List.of("Isochron Scepter", "Orim's Chant", "Orim's Chant", "Silence", "Swords to Plowshares", "Counterspell", "Sphinx's Revelation",
                    "Wrath of the Skies")) {
                rigAdd(p, name, ZoneType.Hand, 0);
            }
            for (String name : List.of("Forest", "Forest", "Forest", "Grizzly Bears", "Grizzly Bears")) rigAdd(opponent, name, ZoneType.Battlefield, 0);
            p.setLife(50, null);      // room to test for many turns against the attacking Bears
            return;
        }
        if ("nyk".equals(rig)) {      // Nykthos autotap: in play Nykthos, Forest x3, Plains, Gigantosaurus x2 (devotion to green 10); hand: Craterhoof Behemoth ({5}{G}{G}{G}: only affordable through Nykthos)
            for (String name : List.of("Nykthos, Shrine to Nyx", "Forest", "Forest", "Forest", "Plains", "Gigantosaurus", "Gigantosaurus")) rigAdd(p, name, ZoneType.Battlefield, 0);
            rigAdd(p, "Craterhoof Behemoth", ZoneType.Hand, 0);
            return;
        }
        if ("bt".equals(rig)) {      // Booster Tutor: Swamp x2 in play, Booster Tutor x2 in hand -> the pack shows in the card browser
            for (String name : List.of("Swamp", "Swamp")) rigAdd(p, name, ZoneType.Battlefield, 0);
            for (String name : List.of("Booster Tutor", "Booster Tutor")) rigAdd(p, name, ZoneType.Hand, 0);
            return;
        }
        if ("pte".equals(rig)) {      // playtest deck: explore + blight. In play: Forest x2, Overgrown Tomb, Watery Grave, Llanowar Elves; hand: Jadelight Ranger, Requiting Hex
            for (String name : List.of("Forest", "Forest", "Overgrown Tomb", "Watery Grave", "Llanowar Elves", "Jadelight Ranger", "Requiting Hex")) {
                Card pick = null;
                for (Card c : p.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals(name) && (pick == null || c.getId() < pick.getId())) pick = c;
                }
                if (pick == null) continue;
                boolean inPlay = !name.equals("Jadelight Ranger") && !name.equals("Requiting Hex");
                if (inPlay) game.getAction().moveToPlay(pick, null, forge.game.ability.AbilityKey.newMap());
                else game.getAction().moveToHand(pick, null);
                System.out.println("[mtga] rig: " + name + " instance " + iid(pick));
            }
            return;
        }
        boolean bolt = "bolt".equals(rig);
        String land = bolt ? "Mountain" : "Forest";
        if ("bf".equals(rig)) opponent.setLife(2, null);      // one Bears hit ends the game
        if ("bf".equals(rig) || bolt) {      // two untapped lands already in play
            for (int i = 0; i < 2; i++) {
                Card f = null;
                for (Card c : p.getCardsIn(ZoneType.Library)) {
                    if (c.getName().equals(land) && (f == null || c.getId() < f.getId())) f = c;
                }
                game.getAction().moveToPlay(f, null, forge.game.ability.AbilityKey.newMap());
                System.out.println("[mtga] rig: battlefield Forest instance " + iid(f));
            }
        }
        for (String name : bolt ? new String[] {"Lightning Bolt", "Lightning Bolt", "Mountain", "Lightning Bolt", "Lightning Bolt", "Lightning Bolt", "Lightning Bolt", "Lightning Bolt", "Lightning Bolt"} : new String[] {"Forest", "Llanowar Elves", "Forest", "Grizzly Bears", "Grizzly Bears", "Forest", "Grizzly Bears"}) {
            Card pick = null;
            for (Card c : p.getCardsIn(ZoneType.Library)) {
                if (c.getName().equals(name) && (pick == null || c.getId() < pick.getId())) pick = c;
            }
            if (pick != null) {
                game.getAction().moveToHand(pick, null);
                System.out.println("[mtga] rig: " + name + " instance " + iid(pick));
            }
        }
    }

    // ---- generic choices ---------------------------------------------------------------------------------------

    /** Generic "select N of these cards" prompt (discard, search, choose); returns the chosen cards (may be fewer than min on error). */
    CardCollection askSelectCards(List<Card> options, int min, int max, com.wizards.mtga.gre.SelectionContext context,
                                  int promptId, String promptParam, Card source) {
        return askSelectCards(options, List.of(), min, max, context, promptId, promptParam, source);
    }

    /** As above; {@code shownOnly} cards (the rest of a looked-at set) are listed in the browser as unfiltered ids: visible, not selectable. */
    CardCollection askSelectCards(List<Card> options, List<Card> shownOnly, int min, int max, com.wizards.mtga.gre.SelectionContext context,
                                  int promptId, String promptParam, Card source) {
        Map<Integer, Card> byId = new HashMap<>();
        List<Card> hidden = new ArrayList<>();
        // a library search, a look at the opponent's hand, or a card from outside the game (Burning Wish, Learn: the Sideboard zone)
        for (Card c : options) if (c.isInZone(ZoneType.Library) || c.isInZone(ZoneType.Sideboard) || (c.isInZone(ZoneType.Hand) && c.getOwner() != human)) hidden.add(c);
        for (Card c : shownOnly) if (c.isInZone(ZoneType.Library) || c.isInZone(ZoneType.Sideboard) || (c.isInZone(ZoneType.Hand) && c.getOwner() != human)) hidden.add(c);
        sync.reveal(hidden);
        // a card that changed zones since the last diff (the creature a Deadly Cover-Up just destroyed) only gets its new instance id when
        // the diff is built: send it first, or the request would name the old id and the client could not select the card
        batching = false;
        sync.setDecisionPlayer(human);
        sendDiff(false);
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        com.wizards.mtga.gre.SelectNReq.Builder sn = req.getSelectNReqBuilder().setMinSel(min).setMaxSel(max).setContext(context)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_Static)
                .setIdType(com.wizards.mtga.gre.IdType.IdType_InstanceId);
        if (source != null) sn.setSourceId(iid(source));
        for (Card c : options) {
            byId.put(iid(c), c);
            sn.addIds(iid(c));
        }
        for (Card c : shownOnly) if (!byId.containsKey(iid(c))) sn.addUnfilteredIds(iid(c));
        if (promptId == 0) promptId = max == 2 ? PROMPT_CHOOSE_TWO : PROMPT_CHOOSE_CARD;      // the client NREs on a SelectNReq without prompt
        {
            com.wizards.mtga.gre.Prompt.Builder pb = sn.getPromptBuilder().setPromptId(promptId);
            req.getPromptBuilder().setPromptId(promptId);
            if (promptParam != null) {
                pb.addParameters(numberParam(promptParam, max));
                req.getPromptBuilder().addParameters(numberParam(promptParam, max));
            }
        }
        System.out.println("[mtga] asking select " + min + ".." + max + " of " + byId.keySet() + " ctx=" + context);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        System.out.println("[mtga] client select reply " + r.toString().replace("\n", " "));
        CardCollection chosen = new CardCollection();
        for (int id : r.getSelectNResp().getIdsList()) {
            Card c = byId.get(id);
            if (c != null && !chosen.contains(c)) chosen.add(c);
        }
        sync.clearRevealed();
        // a card chosen from outside the game stays shown until the effect moves it (Burning Wish, Learn: into the hand), so the
        // client sees it go there instead of a new card appearing in the hand
        List<Card> fromSideboard = new ArrayList<>();
        for (Card c : chosen) if (c.isInZone(ZoneType.Sideboard)) fromSideboard.add(c);
        sync.reveal(fromSideboard);
        return chosen;
    }

    /**
     * Non-mana cost choice ("return an unblocked attacker", "sacrifice a creature"...) the way the GRE asks it:
     * PayCostsReq{effectCostReq{Select, costSelection=SelectNReq(NonMana_Payment, OptionContext_Payment)}}, answered by
     * EffectCostResp{costSelection=SelectNResp} (or CancelActionReq). Empty result = cancelled.
     */
    CardCollection askCostSelection(List<Card> options, int amount, int promptId, Card source) {
        return askCostSelection(options, amount, amount, promptId, source, null, 0);
    }

    /**
     * Weighted picks use a point range in SelectNReq's selection bounds. Arena's in-place
     * weighted workflow compares the sum against MinSel and MaxSel, even when MinWeight is present.
     */
    CardCollection askCostSelection(List<Card> options, int min, int max, int promptId, Card source, List<Integer> weights, int minWeight) {
        COST_SELECTIONS.incrementAndGet();
        int amount = max;
        Map<Integer, Card> byId = new HashMap<>();
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_PayCostsReq);
        com.wizards.mtga.gre.EffectCostReq.Builder ec = req.getPayCostsReqBuilder().getEffectCostReqBuilder()
                .setEffectCostType(com.wizards.mtga.gre.EffectCostType.EffectCostType_Select);
        com.wizards.mtga.gre.SelectNReq.Builder sn = ec.getCostSelectionBuilder().setMinSel(min).setMaxSel(max)
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_NonMana_Payment)
                .setOptionContext(com.wizards.mtga.gre.OptionContext.OptionContext_Payment)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_Static)
                .setIdType(com.wizards.mtga.gre.IdType.IdType_InstanceId);
        if (source != null) sn.setSourceId(iid(source));
        for (Card c : options) {
            byId.put(iid(c), c);
            sn.addIds(iid(c));
        }
        if (weights != null) sn.addAllWeights(weights).setMinSel(minWeight).setMaxSel(-1)
                .setMinWeight(minWeight).setMaxWeight(Integer.MAX_VALUE);
        if (promptId == 0) promptId = amount == 2 ? PROMPT_CHOOSE_TWO : PROMPT_CHOOSE_CARD;
        sn.getPromptBuilder().setPromptId(promptId);
        req.getPromptBuilder().setPromptId(promptId);
        System.out.println("[mtga] asking cost selection " + amount + " of " + byId.keySet() + " for " + source);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_EffectCostResp, ClientMessageType.ClientMessageType_SelectNResp,
                ClientMessageType.ClientMessageType_CancelActionReq));
        System.out.println("[mtga] client cost selection " + r.toString().replace('\n', ' '));
        List<Integer> ids = r.getType() == ClientMessageType.ClientMessageType_EffectCostResp ? r.getEffectCostResp().getCostSelection().getIdsList()
                : r.getType() == ClientMessageType.ClientMessageType_SelectNResp ? r.getSelectNResp().getIdsList() : List.of();
        CardCollection chosen = new CardCollection();
        for (int id : ids) {
            Card c = byId.get(id);
            if (c != null && !chosen.contains(c)) chosen.add(c);
        }
        return chosen;
    }

    /** Yes/no question (OptionalActionMessage: "Take action" / "Decline"). */
    boolean askOptional(Card source, int promptId, List<PromptParameter> params, String what) {
        return askOptional(source, promptId, params, what, 0);
    }

    /**
     * Yes/no question; replacementAbility (client ability id, e.g. a shockland's 90846) is published as a ReplacementEffect
     * persistent annotation on the source while asking, which makes the client use its special layouts
     * ("Pay 2 Life" / "Enters Tapped": ALT_Browser.OptionalAction.SpecialBrowserLayout is keyed by that ability id).
     */
    boolean askOptional(Card source, int promptId, List<PromptParameter> params, String what, int replacementAbility) {
        String reKey = null;
        if (replacementAbility != 0 && source != null) {
            reKey = "re:" + iid(source);
            sync.putPersistent(reKey, com.wizards.mtga.gre.AnnotationInfo.newBuilder().setAffectorId(iid(source)).addAffectedIds(iid(source))
                    .addType(com.wizards.mtga.gre.AnnotationType.AnnotationType_ReplacementEffect)
                    .addDetails(com.wizards.mtga.gre.KeyValuePairInfo.newBuilder().setKey("grpid")
                            .setType(com.wizards.mtga.gre.KeyValuePairValueType.KeyValuePairValueType_int32).addValueInt32(replacementAbility)));
        }
        try {
            return askOptionalNow(source, promptId, params, what);
        } finally {
            if (reKey != null) sync.removePersistent(reKey);
        }
    }

    private boolean askOptionalNow(Card source, int promptId, List<PromptParameter> params, String what) {
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_OptionalActionMessage);
        com.wizards.mtga.gre.OptionalActionMessage.Builder oa = req.getOptionalActionMessageBuilder();
        if (source != null) {
            oa.setSourceId(iid(source)).addHighlightIds(iid(source)).setHighlight(com.wizards.mtga.gre.HighlightType.HighlightType_Hot);
        }
        // "you may transform X": without the Transform mechanic the client picks a browser by the source's abilities and opens a surveil
        // screen for Search for Azcanta (no actions, Done answers "no"); with it, it uses the plain yes/no prompt
        if (source != null && source.isTransformable() && what != null && what.toLowerCase().startsWith("transform")) {
            oa.addOptionalActionTypes(com.wizards.mtga.gre.CardMechanicType.CardMechanicType_Transform);
        }
        if (promptId != 0) {
            oa.getPromptBuilder().setPromptId(promptId).addAllParameters(params);
            req.getPromptBuilder().setPromptId(promptId).addAllParameters(params);
        }
        System.out.println("[mtga] asking optional (" + what + ") prompt " + promptId);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_OptionalActionResp, ClientMessageType.ClientMessageType_CancelActionReq));
        boolean yes = r.getType() == ClientMessageType.ClientMessageType_OptionalActionResp
                && r.getOptionalResp().getResponse() == com.wizards.mtga.gre.OptionResponse.OptionResponse_Allow_Yes;
        System.out.println("[mtga] optional answer " + yes);
        return yes;
    }

    /**
     * Explore with a nonland card: the client's Explore browser (drag to graveyard or keep on top). It is an
     * OptionalActionMessage tagged with CardMechanicType_Explore whose recipient is the revealed card (shown to the human
     * while asking); "Yes" = graveyard. Prompt 115 "Select whether to place {CardId} into your graveyard or back on top...".
     */
    /**
     * Mutate resolving: over or under the target? Arena's mutate browser (OptionalActionWorkflow_Mutate: the two cards, "Over" = yes,
     * "Under" = no) is an OptionalActionMessage with the Mutate mechanic, the mutating spell as source and both cards as recipients.
     * Before, Forge's "choose the creature to be on top" went out as a plain "Choose a card". Null if the client cancelled.
     */
    Boolean askMutate(Card mutating, Card target) {
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_OptionalActionMessage);
        com.wizards.mtga.gre.OptionalActionMessage.Builder oa = req.getOptionalActionMessageBuilder()
                .addOptionalActionTypes(com.wizards.mtga.gre.CardMechanicType.CardMechanicType_Mutate)
                .setSourceId(iid(mutating)).addRecipientIds(iid(mutating)).addRecipientIds(iid(target));
        oa.getPromptBuilder().setPromptId(PROMPT_MUTATE);
        req.getPromptBuilder().setPromptId(PROMPT_MUTATE);
        System.out.println("[mtga] asking mutate: " + mutating + " over or under " + target);
        MUTATE_ASKED.incrementAndGet();
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_OptionalActionResp, ClientMessageType.ClientMessageType_CancelActionReq));
        if (r.getType() != ClientMessageType.ClientMessageType_OptionalActionResp) return null;
        boolean over = r.getOptionalResp().getResponse() == com.wizards.mtga.gre.OptionResponse.OptionResponse_Allow_Yes;
        System.out.println("[mtga] mutate answer: " + (over ? "over" : "under"));
        return over;
    }

    private static final int PROMPT_MUTATE = 143;      // "Select whether to mutate this card under or over the targeted creature..."

    /** Times the mutate over/under question was asked (SelfPlay asserts it for the mutate rig). */
    public static final java.util.concurrent.atomic.AtomicInteger MUTATE_ASKED = new java.util.concurrent.atomic.AtomicInteger();

    boolean askExplore(Card explorer, Card revealed) {
        sync.reveal(List.of(revealed));     // sendRequest's diff shows the card to the human
        try {
            GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_OptionalActionMessage);
            com.wizards.mtga.gre.OptionalActionMessage.Builder oa = req.getOptionalActionMessageBuilder()
                    .addOptionalActionTypes(com.wizards.mtga.gre.CardMechanicType.CardMechanicType_Explore)
                    .addRecipientIds(iid(revealed));
            if (explorer != null) oa.setSourceId(iid(explorer));
            List<PromptParameter> params = List.of(numberParam("CardId", iid(revealed)));
            oa.getPromptBuilder().setPromptId(PROMPT_EXPLORE).addAllParameters(params);
            req.getPromptBuilder().setPromptId(PROMPT_EXPLORE).addAllParameters(params);
            System.out.println("[mtga] asking explore: " + revealed + " to graveyard?");
            sendRequest(req);
            ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_OptionalActionResp, ClientMessageType.ClientMessageType_CancelActionReq));
            boolean yes = r.getType() == ClientMessageType.ClientMessageType_OptionalActionResp
                    && r.getOptionalResp().getResponse() == com.wizards.mtga.gre.OptionResponse.OptionResponse_Allow_Yes;
            System.out.println("[mtga] explore answer: graveyard=" + yes);
            return yes;
        } finally {
            sync.clearRevealed();
        }
    }

    /**
     * Dredge as MTGA shows it: SelectReplacementReq (AllDredge) offering the dredging card as an ability card in the
     * browser (click it to dredge), with a "Draw" button to decline. Picking the card = yes.
     */
    boolean askDredge(Card dredger, int abilityGrpId) {
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectReplacementReq);
        req.getSelectReplacementReqBuilder().setIsOptional(true)
                .setReplacementsType(com.wizards.mtga.gre.SelectReplacementsType.SelectReplacementsType_AllDredge)
                .addReplacements(com.wizards.mtga.gre.ReplacementEffect.newBuilder().setObjectInstance(iid(dredger))
                        .setAbilityGrpId(abilityGrpId).setAffectedObject(iid(dredger)).setReplacementEffectId(iid(dredger))
                        .setConferringObjectZcid(iid(dredger)));
        System.out.println("[mtga] asking dredge: " + dredger);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectReplacementResp, ClientMessageType.ClientMessageType_CancelActionReq));
        boolean yes = r.getType() == ClientMessageType.ClientMessageType_SelectReplacementResp
                && r.getSelectReplacementResp().getReplacement().getObjectInstance() != 0;
        System.out.println("[mtga] dredge answer " + yes);
        return yes;
    }

    /** Numeric choice (X costs, "choose a number"). */
    int askNumber(Card source, int min, int max) {
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_NumericInputReq);
        req.getNumericInputReqBuilder().setMinValue(Math.max(0, min)).setMaxValue(Math.max(min, max)).setStepSize(1)
                .setNumericInputType(com.wizards.mtga.gre.NumericInputType.NumericInputType_ChooseX);
        if (source != null) req.getNumericInputReqBuilder().setSourceId(iid(source));
        req.getPromptBuilder().setPromptId(PROMPT_X);
        System.out.println("[mtga] asking number " + min + ".." + max);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_NumericInputResp, ClientMessageType.ClientMessageType_CancelActionReq));
        if (r.getType() != ClientMessageType.ClientMessageType_NumericInputResp) return min;
        return Math.max(min, Math.min(max, r.getNumericInputResp().getNumericInputValue()));
    }

    /** Modal spells: the client shows the modes (ability grpIds) and returns the chosen ones. */
    List<AbilitySub> askModes(SpellAbility sa, List<AbilitySub> possible, int min, int num) {
        Card host = sa.getHostCard();
        int cardGrp = grp(host);
        List<Integer> childIds = new ArrayList<>();
        int modalAbility = 0;
        for (CardDb.Ability a : db.abilities(cardGrp)) {
            if (a.modalChildIds() == null || a.modalChildIds().isBlank()) continue;
            if (modalAbility == 0) modalAbility = a.id();
            for (String id : a.modalChildIds().split(",")) childIds.add(Integer.parseInt(id.trim()));
        }
        if (childIds.isEmpty()) return askModesByText(sa, possible, min, num);
        Map<Integer, AbilitySub> byGrp = new LinkedHashMap<>();
        for (AbilitySub sub : possible) {
            int best = 0;
            double bestScore = -1;
            for (int id : childIds) {
                CardDb.Ability a = db.ability(id);
                if (a == null || byGrp.containsKey(id)) continue;
                double s = textOverlap(sub.getDescription(), a.text(), host.getName());
                if (s > bestScore) { bestScore = s; best = id; }
            }
            if (best != 0) byGrp.put(best, sub);
        }
        if (byGrp.size() != possible.size()) return askModesByText(sa, possible, min, num);
        if (num > 1) {
            // "Choose two" (Kozilek's Command, ...): only the Modal casting-time option opens the client's multi-select
            // browser (ModalWorkflow: toggle modes, Done). A SelectNReq of ability ids opens SelectNWorkflow_Ability,
            // which submits the first mode clicked.
            GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_CastingTimeOptionsReq);
            com.wizards.mtga.gre.CastingTimeOptionReq.Builder o = com.wizards.mtga.gre.CastingTimeOptionReq.newBuilder().setCtoId(1)
                    .setCastingTimeOptionType(com.wizards.mtga.gre.CastingTimeOptionType.CastingTimeOptionType_Modal)
                    .setAffectorId(iid(host)).setAffectedId(iid(host)).setGrpId(cardGrp).setIsRequired(min > 0);
            o.getPromptBuilder().setPromptId(PROMPT_CHOOSE_MODES);
            com.wizards.mtga.gre.ModalReq.Builder modal = o.getModalReqBuilder().setAbilityGrpId(modalAbility).setMinSel(min).setMaxSel(num);
            for (int id : byGrp.keySet()) modal.addModalOptions(com.wizards.mtga.gre.ModalOption.newBuilder().setGrpId(id));
            // modes Forge rules out right now (no legal target...) are shown greyed out, as on Arena
            for (int id : childIds) if (!byGrp.containsKey(id)) modal.addExcludedOptions(com.wizards.mtga.gre.ModalOption.newBuilder().setGrpId(id));
            req.getCastingTimeOptionsReqBuilder().addCastingTimeOptionReq(o);
            System.out.println("[mtga] asking modes (" + min + "-" + num + ") " + byGrp.keySet() + " for " + host);
            sendRequest(req);
            ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_CastingTimeOptionsResp, ClientMessageType.ClientMessageType_CancelActionReq));
            if (r.getType() != ClientMessageType.ClientMessageType_CastingTimeOptionsResp) return new ArrayList<>();
            List<com.wizards.mtga.gre.CastingTimeOptionResp> resps = new ArrayList<>(r.getCastingTimeOptionsResp().getCastingTimeOptionRespsList());
            if (r.getCastingTimeOptionsResp().hasCastingTimeOptionResp()) resps.add(r.getCastingTimeOptionsResp().getCastingTimeOptionResp());
            List<AbilitySub> out = new ArrayList<>();
            for (com.wizards.mtga.gre.CastingTimeOptionResp resp : resps) {
                for (int id : resp.getChooseModalResp().getGrpIdsList()) {
                    AbilitySub sub = byGrp.get(id);
                    if (sub != null && !out.contains(sub)) out.add(sub);
                }
            }
            return out;
        }
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        com.wizards.mtga.gre.SelectNReq.Builder sn = req.getSelectNReqBuilder().setMinSel(min).setMaxSel(num)
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_Modal)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_Dynamic)
                .setIdType(com.wizards.mtga.gre.IdType.IdType_AbilityGrpId).setSourceId(iid(host)).addAllIds(byGrp.keySet());
        sn.getPromptBuilder().setPromptId(PROMPT_CHOOSE_MODES);
        req.getPromptBuilder().setPromptId(PROMPT_CHOOSE_MODES);
        System.out.println("[mtga] asking modes " + byGrp.keySet() + " for " + host);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        if (r.getType() != ClientMessageType.ClientMessageType_SelectNResp) return new ArrayList<>();
        List<AbilitySub> out = new ArrayList<>();
        for (int id : r.getSelectNResp().getIdsList()) {
            AbilitySub sub = byGrp.get(id);
            if (sub != null) out.add(sub);
        }
        return out;
    }

    /**
     * Modes the client cannot show as its modal browser: a card from our generated card database (Vision Charm, Funeral Charm: no
     * ModalChildIds), or modes whose text did not match the client's. Each mode is a choice button with Forge's text, one pick at a time
     * ("choose two" asks again among the rest; past the minimum a Done button ends it). Forge's AI picked the mode here before.
     */
    List<AbilitySub> askModesByText(SpellAbility sa, List<AbilitySub> possible, int min, int num) {
        Card host = sa.getHostCard();
        List<AbilitySub> left = new ArrayList<>(possible), out = new ArrayList<>();
        while (out.size() < num && !left.isEmpty()) {
            List<String> labels = new ArrayList<>();
            for (AbilitySub sub : left) labels.add(modeText(sub, host));
            boolean optional = out.size() >= min;
            if (optional) labels.add("Done");
            String heading = num == 1 ? "Choose one" : "Choose " + (out.isEmpty() ? "a mode" : "another mode") + " (" + out.size() + " of " + num + ")";
            System.out.println("[mtga] asking modes by text " + labels + " for " + host);
            int pick = askTextChoice(host, labels, heading + " — " + host.getName());
            if (pick < 0 || pick >= left.size()) break;      // cancelled or Done
            out.add(left.remove(pick));
        }
        return out;
    }

    private static String modeText(AbilitySub sub, Card host) {
        String d = sub.getDescription();
        if (d == null || d.isBlank()) d = sub.toString();
        d = d.replace("CARDNAME", host.getName()).replace("NICKNAME", host.getName()).trim();
        int paren = d.indexOf(" (");      // reminder text: too long for a button
        if (paren > 0 && d.endsWith(")")) d = d.substring(0, paren).trim();
        if (d.endsWith(".")) d = d.substring(0, d.length() - 1);
        return shortLabel(d, MODE_LABEL_MAX);
    }

    /** A choice button holds two lines of about 20 characters; longer text spills over its neighbours. The full text is on the card. */
    static final int MODE_LABEL_MAX = 36;

    static String shortLabel(String s, int max) {
        if (s.length() <= max) return s;
        int cut = s.lastIndexOf(' ', max - 1);
        if (cut < max / 2) cut = max - 1;
        return s.substring(0, cut).replaceAll("[\\s,;:.—-]+$", "") + "…";
    }

    /**
     * "Choose a player" (Victory Chimes: a player of your choice adds {C}; ChoosePlayer effects). A SelectNReq over the players' seat ids
     * (a player's instance id on the client) has no zone, so the client opens its in-world selection: the avatars are highlighted and
     * clicked like targets. Null if cancelled.
     */
    Player askSelectPlayer(List<Player> players, boolean optional, String title, Card source) {
        Map<Integer, Player> byId = new LinkedHashMap<>();
        for (Player p : players) byId.put(sync.seatOf(p), p);
        batching = false;
        sync.setDecisionPlayer(human);
        sendDiff(false);
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        com.wizards.mtga.gre.SelectNReq.Builder sn = req.getSelectNReqBuilder().setMinSel(optional ? 0 : 1).setMaxSel(1)
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_Static)
                .setIdType(com.wizards.mtga.gre.IdType.IdType_InstanceId).addAllIds(byId.keySet());
        if (source != null) sn.setSourceId(iid(source));
        String text = title == null || title.isBlank() ? "Choose a player" : title;
        for (com.wizards.mtga.gre.Prompt.Builder pb : List.of(sn.getPromptBuilder(), req.getPromptBuilder())) {
            pb.setPromptId(PROMPT_FORGE_TEXT).addParameters(textParam("Text", text));
        }
        System.out.println("[mtga] asking player " + byId.keySet() + " (" + text + ")");
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        System.out.println("[mtga] client player reply " + r.toString().replace("\n", " "));
        if (r.getType() != ClientMessageType.ClientMessageType_SelectNResp) return null;
        for (int id : r.getSelectNResp().getIdsList()) if (byId.containsKey(id)) return byId.get(id);
        return null;
    }

    /**
     * "Venture into the dungeon" outside a dungeon: which one to enter. A SelectNReq over the dungeons' card grpIds opens the client's
     * dungeon browser (DungeonSelectWorkflow: the dungeon cards, flipped to their map on hover, Done). Null if a dungeon is not in the
     * client's card database, or the client cancelled (the AI's pick is used then).
     */
    forge.card.ICardFace askDungeon(SpellAbility sa, List<forge.card.ICardFace> faces) {
        Map<Integer, forge.card.ICardFace> byGrp = new LinkedHashMap<>();
        for (forge.card.ICardFace f : faces) {
            int grp = db.grpId(f.getName());
            if (grp == 0) return null;
            byGrp.put(grp, f);
        }
        Card host = sa.getHostCard();
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        com.wizards.mtga.gre.SelectNReq.Builder sn = req.getSelectNReqBuilder().setMinSel(1).setMaxSel(1)
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_Dynamic)
                .setIdType(com.wizards.mtga.gre.IdType.IdType_CardGrpId).addAllIds(byGrp.keySet());
        if (host != null) sn.setSourceId(iid(host));
        sn.getPromptBuilder().setPromptId(PROMPT_CHOOSE_OPTIONS);
        req.getPromptBuilder().setPromptId(PROMPT_CHOOSE_OPTIONS);
        System.out.println("[mtga] asking dungeon " + byGrp.keySet() + " for " + host);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        if (r.getType() != ClientMessageType.ClientMessageType_SelectNResp) return null;
        for (int id : r.getSelectNResp().getIdsList()) {
            forge.card.ICardFace f = byGrp.get(id);
            if (f != null) return f;
        }
        return null;
    }

    /**
     * "Venture into the dungeon": which room to enter next. The client lists the dungeon's room abilities (a SelectNReq over their ability
     * grpIds, answered by the one clicked); each room's ability text starts with its name. Null if the dungeon or a room is not in the
     * client's card database, or the client cancelled (the AI's pick is used then).
     */
    SpellAbility askRoom(List<SpellAbility> rooms) {
        Card dungeon = rooms.get(0).getHostCard();
        int dungeonGrp = db.grpId(dungeon.getName());
        if (dungeonGrp == 0) return null;
        Map<Integer, SpellAbility> byAbility = new LinkedHashMap<>();
        for (SpellAbility room : rooms) {
            int id = db.roomAbility(dungeonGrp, room.getParam("RoomName"));
            if (id != 0) byAbility.put(id, room);
        }
        if (byAbility.size() != rooms.size()) return null;
        // Arena renders the room choices from the dungeon card in the command zone.
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        com.wizards.mtga.gre.SelectNReq.Builder sn = req.getSelectNReqBuilder().setMinSel(1).setMaxSel(1)
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_Dynamic)
                .setIdType(com.wizards.mtga.gre.IdType.IdType_AbilityGrpId).setSourceId(iid(dungeon)).addAllIds(byAbility.keySet());
        sn.getPromptBuilder().setPromptId(PROMPT_CHOOSE_OPTIONS);
        req.getPromptBuilder().setPromptId(PROMPT_CHOOSE_OPTIONS);
        System.out.println("[mtga] asking dungeon room " + byAbility.keySet() + " for " + dungeon);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        if (r.getType() != ClientMessageType.ClientMessageType_SelectNResp) return null;
        for (int id : r.getSelectNResp().getIdsList()) {
            SpellAbility room = byAbility.get(id);
            if (room != null) return room;
        }
        return null;
    }

    /** The client's "Choose options." prompt (Prompts table). */
    private static final int PROMPT_CHOOSE_OPTIONS = 23;

    /** The client's "Choose a color." prompt (Prompts table). */
    private static final int PROMPT_CHOOSE_COLOR = 118;

    /**
     * "Choose a color" (Room of Refuge, Thriving lands, Painter's Servant...): the client's color picker, a SelectNReq over the
     * static Colors list (always StaticSubset with the allowed CardColor values: plain Static shows Colorless as well), answered with CardColor values (Colorless 0,
     * White 1 .. Green 5). Returns Forge color masks (MagicColor.WHITE..., COLORLESS); empty if cancelled.
     */
    List<Byte> askColors(Card source, forge.card.ColorSet options, boolean colorless, int min, int max) {
        List<Byte> allowed = new ArrayList<>();
        for (byte c : forge.card.MagicColor.WUBRG) if (options.hasAnyColor(c)) allowed.add(c);
        if (colorless) allowed.add(forge.card.MagicColor.COLORLESS);
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        com.wizards.mtga.gre.SelectNReq.Builder sn = req.getSelectNReqBuilder().setMinSel(min).setMaxSel(max)
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_StaticSubset)   // Static would offer Colorless too
                .setStaticList(com.wizards.mtga.gre.StaticList.StaticList_Colors);
        if (source != null) sn.setSourceId(iid(source));
        for (byte c : allowed) sn.addIds(cardColor(c));
        sn.getPromptBuilder().setPromptId(PROMPT_CHOOSE_COLOR);
        req.getPromptBuilder().setPromptId(PROMPT_CHOOSE_COLOR);
        System.out.println("[mtga] asking color " + min + ".." + max + " of " + sn.getIdsList() + " for " + source);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        List<Byte> out = new ArrayList<>();
        if (r.getType() != ClientMessageType.ClientMessageType_SelectNResp) return out;
        for (int id : r.getSelectNResp().getIdsList()) {
            for (byte c : allowed) if (cardColor(c) == id && !out.contains(c)) out.add(c);
        }
        System.out.println("[mtga] client chose color " + r.getSelectNResp().getIdsList());
        return out;
    }

    /**
     * "Choose a creature type" (Cavern of Souls, Cover of Darkness, Metallic Mimic...): the client's type picker, a SelectNReq over
     * the static SubTypes list answered with the SubType value. Returns the Forge type name; null if the client cancelled or sent
     * something unknown (the AI's pick is used then).
     */
    String askCreatureType(Card source, java.util.Collection<String> validTypes, boolean optional) {
        return askSubType(source, validTypes, optional, "creature");
    }

    /**
     * "Choose a basic land type" (Multiversal Passage, Illusionary Terrain, Thran Portal...): the client's basic-land-subtype workflow, a
     * SelectNReq over the SubTypes subset of the five basic land subtypes (the client matches exactly those five ids).
     */
    String askSubType(Card source, java.util.Collection<String> validTypes, boolean optional, String what) {
        Map<Integer, String> byId = new LinkedHashMap<>();
        for (String t : validTypes) {
            com.wizards.mtga.gre.SubType st = StateSync.subTypeOf(t);
            if (st != null) byId.put(st.getNumber(), t);
        }
        if (byId.size() < 2) return null;
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        com.wizards.mtga.gre.SelectNReq.Builder sn = req.getSelectNReqBuilder().setMinSel(optional ? 0 : 1).setMaxSel(1)
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_StaticSubset)
                .setStaticList(com.wizards.mtga.gre.StaticList.StaticList_SubTypes)
                .addAllIds(byId.keySet());
        if (source != null) sn.setSourceId(iid(source));
        sn.getPromptBuilder().setPromptId(PROMPT_CHOOSE_OPTIONS);      // the client has no "choose a creature type" prompt, and a SelectNReq without one NREs
        req.getPromptBuilder().setPromptId(PROMPT_CHOOSE_OPTIONS);
        System.out.println("[mtga] asking " + what + " type among " + byId.size() + " for " + source);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        if (r.getType() != ClientMessageType.ClientMessageType_SelectNResp) return null;
        for (int id : r.getSelectNResp().getIdsList()) {
            String t = byId.get(id);
            if (t != null) {
                System.out.println("[mtga] client chose " + what + " type " + t);
                return t;
            }
        }
        return null;
    }

    /**
     * A choice among a few words Forge names itself (Butcher of the Horde's "vigilance, lifelink, or haste"): a SelectNReq over a Dynamic
     * list of prompt-parameter indexes, each option a NonLocalizedString parameter. The client turns it into its choice buttons
     * (ChoiceButtonsWorkflow, up to six options; a list browser beyond that). Option N is Parameters[N - 1], so the heading text goes last.
     * Returns the chosen index, or -1 if cancelled.
     */
    int askTextChoice(Card source, List<String> options, String heading) {
        if (options.isEmpty()) return -1;
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        com.wizards.mtga.gre.SelectNReq.Builder sn = req.getSelectNReqBuilder().setMinSel(1).setMaxSel(1)
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_Dynamic)
                .setIdType(com.wizards.mtga.gre.IdType.IdType_PromptParameterIndex);
        if (source != null) sn.setSourceId(iid(source));
        for (com.wizards.mtga.gre.Prompt.Builder pb : List.of(sn.getPromptBuilder(), req.getPromptBuilder())) {
            pb.setPromptId(PROMPT_FORGE_TEXT);
            for (int i = 0; i < options.size(); i++) pb.addParameters(textParam("Option" + (i + 1), options.get(i)));
            pb.addParameters(textParam("Text", heading));
        }
        for (int i = 0; i < options.size(); i++) sn.addIds(i + 1);
        System.out.println("[mtga] asking a choice among " + options + " for " + source);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        System.out.println("[mtga] client choice reply " + r.toString().replace("\n", " "));
        if (r.getType() != ClientMessageType.ClientMessageType_SelectNResp || r.getSelectNResp().getIdsCount() == 0) return -1;
        int pick = (int) r.getSelectNResp().getIds(0) - 1;
        return pick >= 0 && pick < options.size() ? pick : -1;
    }

    /**
     * "Choose odd or even" (Gollum, Riddle Master; Dwarven Hammer-style parity cards): the client's parity workflow, a SelectNReq over the
     * static Parities list with NonRepeatable validation, answered with the Parity value (Even 0, Odd 1). Returns true for odd; null if cancelled.
     */
    Boolean askParity(Card source) {
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        com.wizards.mtga.gre.SelectNReq.Builder sn = req.getSelectNReqBuilder().setMinSel(1).setMaxSel(1)
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_Static)
                .setStaticList(com.wizards.mtga.gre.StaticList.StaticList_Parities)
                .setValidationType(com.wizards.mtga.gre.SelectionValidationType.SelectionValidationType_NonRepeatable)
                .addIds(0).addIds(1);
        if (source != null) sn.setSourceId(iid(source));
        sn.getPromptBuilder().setPromptId(PROMPT_CHOOSE_OPTIONS);
        req.getPromptBuilder().setPromptId(PROMPT_CHOOSE_OPTIONS);
        System.out.println("[mtga] asking odd or even for " + source);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        if (r.getType() != ClientMessageType.ClientMessageType_SelectNResp || r.getSelectNResp().getIdsCount() == 0) return null;
        System.out.println("[mtga] client chose parity " + r.getSelectNResp().getIdsList());
        return r.getSelectNResp().getIds(0) == 1;
    }

    // client prompt ids "Tap or untap target creature?" / "... artifact or creature?" / "... nonland permanent?" / "... permanent?"
    private static final int PROMPT_TAP_UNTAP_CREATURE = 1349, PROMPT_TAP_UNTAP_ARTIFACT_CREATURE = 1503,
            PROMPT_TAP_UNTAP_NONLAND = 5384, PROMPT_TAP_UNTAP_PERMANENT = 2621;

    /**
     * "Tap or untap target creature" (Sewer-veillance Cam, Aphetto Alchemist, Cryptic Coat...). Forge's default answer taps the
     * opponent's permanents and untaps your own, so the player never got to choose. The client's yes/no question
     * (OptionalActionMessage, prompt "Tap or untap target ...?") answers true = tap, false = untap. The question is only asked when
     * there is a target; without one it taps.
     */
    boolean askTapOrUntap(SpellAbility sa) {
        Card target = null;
        if (sa.usesTargeting()) for (Card c : sa.getTargets().getTargetCards()) { target = c; break; }
        if (target == null) return true;
        boolean creature = target.isCreature(), artifact = target.isArtifact(), land = target.isLand();
        int prompt = creature && !artifact ? PROMPT_TAP_UNTAP_CREATURE : creature ? PROMPT_TAP_UNTAP_ARTIFACT_CREATURE
                : !land ? PROMPT_TAP_UNTAP_NONLAND : PROMPT_TAP_UNTAP_PERMANENT;
        return askOptional(sa.getHostCard(), prompt, List.of(), "tap or untap " + target);
    }

    /** GRE CardColor value of a Forge color mask (Colorless 0, White 1, Blue 2, Black 3, Red 4, Green 5). */
    private static int cardColor(byte mask) {
        for (int i = 0; i < forge.card.MagicColor.WUBRG.length; i++) if (forge.card.MagicColor.WUBRG[i] == mask) return i + 1;
        return 0;
    }

    private static double textOverlap(String a, String b, String cardName) {
        java.util.Set<String> x = words(a, cardName), y = words(b, cardName);
        if (x.isEmpty() || y.isEmpty()) return 0;
        int common = 0;
        for (String w : x) if (y.contains(w)) common++;
        return (double) common / (x.size() + y.size() - common);
    }

    private static java.util.Set<String> words(String s, String cardName) {
        if (s == null) return java.util.Set.of();
        String t = s.toLowerCase().replace("cardname", " ").replace(cardName.toLowerCase(), " ").replaceAll("\\{o([a-z0-9]+)\\}", "{$1}");
        java.util.Set<String> out = new java.util.HashSet<>(java.util.Arrays.asList(t.split("[^a-z0-9{}+/-]+")));
        out.remove("");
        return out;
    }

    /** Scry: GroupReq with top/bottom groups. */
    org.apache.commons.lang3.tuple.ImmutablePair<CardCollection, CardCollection> askScry(CardCollection topN) {
        sync.reveal(topN);
        Map<Integer, Card> byId = new LinkedHashMap<>();
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_GroupReq);
        com.wizards.mtga.gre.GroupReq.Builder gr = req.getGroupReqBuilder().setGroupType(com.wizards.mtga.gre.GroupType.GroupType_Ordered)
                .setContext(com.wizards.mtga.gre.GroupingContext.GroupingContext_Scry);
        for (Card c : topN) {
            byId.put(iid(c), c);
            gr.addInstanceIds(iid(c));
        }
        gr.addGroupSpecs(com.wizards.mtga.gre.GroupSpecification.newBuilder().setLowerBound(0).setUpperBound(topN.size())
                .setZoneType(com.wizards.mtga.gre.ZoneType.ZoneType_Library).setSubZoneType(com.wizards.mtga.gre.SubZoneType.SubZoneType_Top));
        gr.addGroupSpecs(com.wizards.mtga.gre.GroupSpecification.newBuilder().setLowerBound(0).setUpperBound(topN.size())
                .setZoneType(com.wizards.mtga.gre.ZoneType.ZoneType_Library).setSubZoneType(com.wizards.mtga.gre.SubZoneType.SubZoneType_Bottom));
        System.out.println("[mtga] asking scry " + byId.keySet());
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_GroupResp));
        System.out.println("[mtga] client scry reply " + r.getGroupResp().toString().replace("\n", " "));
        CardCollection top = new CardCollection(), bottom = new CardCollection();
        for (com.wizards.mtga.gre.Group g : r.getGroupResp().getGroupsList()) {
            boolean toBottom = g.getSubZoneType() == com.wizards.mtga.gre.SubZoneType.SubZoneType_Bottom;
            for (int id : g.getIdsList()) {
                Card c = byId.remove(id);
                if (c != null) (toBottom ? bottom : top).add(c);
            }
        }
        top.addAll(byId.values());      // anything the client did not place stays on top
        sync.clearRevealed();
        return org.apache.commons.lang3.tuple.ImmutablePair.of(top, bottom);
    }

    /** Surveil: GroupReq (Surveil context) with a Library/Top and a Graveyard group; the client answers [top, graveyard]. */
    org.apache.commons.lang3.tuple.ImmutablePair<CardCollection, CardCollection> askSurveil(CardCollection topN) {
        sync.reveal(topN);
        Map<Integer, Card> byId = new LinkedHashMap<>();
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_GroupReq);
        com.wizards.mtga.gre.GroupReq.Builder gr = req.getGroupReqBuilder().setGroupType(com.wizards.mtga.gre.GroupType.GroupType_Ordered)
                .setContext(com.wizards.mtga.gre.GroupingContext.GroupingContext_Surveil);
        for (Card c : topN) {
            byId.put(iid(c), c);
            gr.addInstanceIds(iid(c));
        }
        gr.addGroupSpecs(com.wizards.mtga.gre.GroupSpecification.newBuilder().setLowerBound(0).setUpperBound(topN.size())
                .setZoneType(com.wizards.mtga.gre.ZoneType.ZoneType_Library).setSubZoneType(com.wizards.mtga.gre.SubZoneType.SubZoneType_Top));
        gr.addGroupSpecs(com.wizards.mtga.gre.GroupSpecification.newBuilder().setLowerBound(0).setUpperBound(topN.size())
                .setZoneType(com.wizards.mtga.gre.ZoneType.ZoneType_Graveyard).setSubZoneType(com.wizards.mtga.gre.SubZoneType.SubZoneType_None));
        System.out.println("[mtga] asking surveil " + byId.keySet());
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_GroupResp));
        System.out.println("[mtga] client surveil reply " + r.getGroupResp().toString().replace("\n", " "));
        CardCollection top = new CardCollection(), grave = new CardCollection();
        for (com.wizards.mtga.gre.Group g : r.getGroupResp().getGroupsList()) {
            boolean toGrave = g.getZoneType() == com.wizards.mtga.gre.ZoneType.ZoneType_Graveyard;
            for (int id : g.getIdsList()) {
                Card c = byId.remove(id);
                if (c != null) (toGrave ? grave : top).add(c);
            }
        }
        top.addAll(byId.values());      // anything the client did not place stays on top
        sync.clearRevealed();
        return org.apache.commons.lang3.tuple.ImmutablePair.of(top, grave);
    }

    /**
     * "Look at" effects (Mishra's Bauble, ...): the human sees hidden cards in a selection browser, nothing is chosen.
     */
    void askLookAt(List<Card> cards, Card source) {
        askSelectCards(cards, 0, 0, com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution, 0, null, source);      // min = max = 0 and no unfiltered ids: the client's view-and-dismiss browser
    }

    private Map<Integer, String> titleNames;

    /**
     * "Choose a card name" (Pithing Needle, Meddling Mage...): the client's own name selector (SelectN, static list CardNames; an empty id
     * list offers every card, {@code only} restricts it to those names). The answer is the title id of the chosen card. Null = no answer.
     */
    String askCardName(Card source, java.util.Collection<String> only, String message) {
        if (titleNames == null) {
            Map<Integer, String> m = new HashMap<>();
            for (Map.Entry<Integer, String> e : db.namesByGrp().entrySet()) {
                int t = db.titleId(e.getKey());
                if (t != 0) m.putIfAbsent(t, e.getValue());
            }
            titleNames = m;
        }
        String text = message == null ? "" : message.toLowerCase();
        int prompt = text.contains("nonartifact") ? 5208 : text.contains("nonbasic land") ? 5250 : text.contains("artifact") ? 5216 : text.contains("any card") ? 5245 : 5209;
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        com.wizards.mtga.gre.SelectNReq.Builder sn = req.getSelectNReqBuilder().setMinSel(1).setMaxSel(1)
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution)
                .setOptionContext(com.wizards.mtga.gre.OptionContext.OptionContext_Resolution)
                .setListType(only == null ? com.wizards.mtga.gre.SelectionListType.SelectionListType_Static : com.wizards.mtga.gre.SelectionListType.SelectionListType_StaticSubset)
                .setStaticList(com.wizards.mtga.gre.StaticList.StaticList_CardNames);
        if (only != null) for (String n : only) { int t = db.titleId(db.grpId(n)); if (t != 0) sn.addIds(t); }
        if (source != null) sn.setSourceId(iid(source));
        com.wizards.mtga.gre.Prompt.Builder pb = sn.getPromptBuilder().setPromptId(prompt);
        req.getPromptBuilder().setPromptId(prompt);
        if (source != null) {
            pb.addParameters(numberParam("CardId", iid(source)));
            req.getPromptBuilder().addParameters(numberParam("CardId", iid(source)));
        }
        System.out.println("[mtga] asking a card name for " + source + (only == null ? "" : " among " + only.size()));
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        System.out.println("[mtga] client card name reply " + r.toString().replace("\n", " "));
        for (int id : r.getSelectNResp().getIdsList()) {
            String name = titleNames.get(id);
            if (name != null) return name;
        }
        return null;
    }

    /**
     * "Choose one of these cards" for cards that exist nowhere in the game yet (Booster Tutor's pack, conjure-one-of choices):
     * the client's card browser (SelectNReq, Dynamic list of CardGrpIds -> SelectNWorkflow_Printing), which shows each option as a
     * card and answers the chosen GrpId. The client names each browser card after its GrpId, so duplicates must go, and it reads the
     * source instance unconditionally, so a source is required. Null = no answer (or no source).
     */
    String askCardChoice(Card source, java.util.Collection<String> names, String message) {
        if (source == null) return null;
        Map<Integer, String> byGrp = new LinkedHashMap<>();
        for (String n : names) { int g = db.grpId(n); if (g != 0) byGrp.putIfAbsent(g, n); }
        if (byGrp.isEmpty()) return null;
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        com.wizards.mtga.gre.SelectNReq.Builder sn = req.getSelectNReqBuilder().setMinSel(1).setMaxSel(1)
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution)
                .setOptionContext(com.wizards.mtga.gre.OptionContext.OptionContext_Resolution)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_Dynamic)
                .setIdType(com.wizards.mtga.gre.IdType.IdType_CardGrpId)
                .setSourceId(iid(source)).addAllIds(byGrp.keySet());
        // Forge's own message names the choice ("Choose a card from this <set> booster pack"); without one, the client's "Choose a card"
        boolean text = message != null && !message.isBlank();
        for (com.wizards.mtga.gre.Prompt.Builder pb : List.of(sn.getPromptBuilder(), req.getPromptBuilder())) {
            pb.setPromptId(text ? PROMPT_FORGE_TEXT : PROMPT_CHOOSE_CARD).addParameters(numberParam("CardId", iid(source)));
            if (text) pb.addParameters(textParam("Text", message));
        }
        System.out.println("[mtga] asking a card choice for " + source + " (\"" + message + "\") among " + byGrp.values());
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        System.out.println("[mtga] client card choice reply " + r.toString().replace("\n", " "));
        for (int id : r.getSelectNResp().getIdsList()) {
            String name = byGrp.get(id);
            if (name != null) return name;
        }
        return null;
    }

    /** Cards of a looked-at set (Forge's DelayedReveal) that are not among the valid choices. */
    private List<Card> notChoosable(forge.game.player.DelayedReveal dr, java.util.Collection<Card> valid) {
        List<Card> out = new ArrayList<>();
        if (dr == null) return out;
        for (forge.game.card.CardView cv : dr.getCards()) {
            Card c = game.findById(cv.getId());
            if (c != null && !valid.contains(c)) out.add(c);
        }
        return out;
    }

    /**
     * Order cards (e.g. put back on top of the library in any order). The client answers nearest-the-end first (top first
     * for OrderingForTop); Forge moves the returned list in order, so the card that must end nearest the end goes last.
     */
    CardCollectionView askOrder(CardCollectionView cards, boolean forTop) {
        sync.reveal(cards);
        Map<Integer, Card> byId = new LinkedHashMap<>();
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_OrderReq);
        for (Card c : cards) {
            byId.put(iid(c), c);
            req.getOrderReqBuilder().addIds(iid(c));
        }
        req.getOrderReqBuilder().setOrderingContext(forTop ? com.wizards.mtga.gre.OrderingContext.OrderingContext_OrderingForTop
                : com.wizards.mtga.gre.OrderingContext.OrderingContext_OrderingForBottom);
        req.getPromptBuilder().setPromptId(PROMPT_ORDER);
        System.out.println("[mtga] asking order " + byId.keySet());
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_OrderResp, ClientMessageType.ClientMessageType_CancelActionReq));
        sync.clearRevealed();
        if (r.getType() != ClientMessageType.ClientMessageType_OrderResp) return cards;
        CardCollection out = new CardCollection();
        for (int id : r.getOrderResp().getIdsList()) {
            Card c = byId.remove(id);
            if (c != null) out.add(c);
        }
        out.addAll(byId.values());
        java.util.Collections.reverse(out);
        return out;
    }

    /**
     * Simultaneous triggers of one player, already on the stack (top first): ask their order. Arena's trigger-order browser is a SelectNReq
     * with OptionContext Stacking and context TriggeredAbility over the ability objects; the client answers with all of them, the one
     * to resolve last first (OrderAsIndicated), or with UseArbitrary (its Auto Order Triggers setting), which keeps Forge's order.
     */
    void askTriggerOrder(List<SpellAbilityStackInstance> topFirst) {
        batching = false;
        sync.setDecisionPlayer(human);
        sendDiff(false);
        Map<Integer, SpellAbilityStackInstance> byId = new LinkedHashMap<>();
        for (int i = topFirst.size() - 1; i >= 0; i--) {
            int sid = sync.stackIid(topFirst.get(i));
            if (sid == 0) return;
            byId.put(sid, topFirst.get(i));
        }
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectNReq);
        req.getSelectNReqBuilder().setMinSel(byId.size()).setMaxSel(byId.size())
                .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_TriggeredAbility)
                .setOptionContext(com.wizards.mtga.gre.OptionContext.OptionContext_Stacking)
                .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_Static)
                .setIdType(com.wizards.mtga.gre.IdType.IdType_InstanceId).addAllIds(byId.keySet());
        req.getPromptBuilder().setPromptId(PROMPT_ORDER);
        System.out.println("[mtga] asking trigger order " + byId.keySet());
        TRIGGER_ORDER_ASKED.incrementAndGet();
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectNResp, ClientMessageType.ClientMessageType_CancelActionReq));
        decided();
        if (r.getType() != ClientMessageType.ClientMessageType_SelectNResp
                || r.getSelectNResp().getUseArbitrary() != com.wizards.mtga.gre.OrderingType.OrderingType_OrderAsIndicated) return;
        List<SpellAbilityStackInstance> bottomToTop = new ArrayList<>();
        for (int id : r.getSelectNResp().getIdsList()) {
            SpellAbilityStackInstance si = byId.remove(id);
            if (si != null) bottomToTop.add(si);
        }
        if (!byId.isEmpty()) return;      // not every trigger named: keep Forge's order
        System.out.println("[mtga] trigger order (last to resolve first) " + r.getSelectNResp().getIdsList());
        game.getStack().reorderTop(bottomToTop);
    }

    /** Times a trigger order was asked (SelfPlay asserts it for the trigorder rig). */
    public static final java.util.concurrent.atomic.AtomicInteger TRIGGER_ORDER_ASKED = new java.util.concurrent.atomic.AtomicInteger();

    // ---- priority ----------------------------------------------------------------------------------------------

    private static Card topOfLibrary(Player p) {
        CardCollectionView lib = p.getCardsIn(ZoneType.Library);
        return lib.isEmpty() ? null : lib.get(0);
    }

    /** The printed ability behind a card's own alternative cost (a StaticAbility "Mode$ AlternativeCost"); never 0, so the cast keeps its own action key. */
    private int altCostAbility(SpellAbility sa, Card host) {
        for (forge.game.staticability.StaticAbility st : host.getStaticAbilities()) {
            if (!st.checkMode(forge.game.staticability.StaticAbilityMode.AlternativeCost) || !st.hasParam("Description")) continue;
            int id = abilities.abilityByText(grp(host), st.getParam("Description"), host);
            if (id != 0) return id;
        }
        int id = abilities.abilityId(sa, grp(host));
        return id;
    }

    /** Graveyard cards dropped from beside the hand once their permission ended (SelfPlay asserts it for the snapback rig). */
    public static final java.util.concurrent.atomic.AtomicInteger GRAVEYARD_DROPPED = new java.util.concurrent.atomic.AtomicInteger();
    /** Lands with a one-off play permission listed by the hand while they cannot be played now (land drop spent; the tablet rig). */
    public static final java.util.concurrent.atomic.AtomicInteger LAND_LISTED_UNPLAYABLE = new java.util.concurrent.atomic.AtomicInteger();

    /** Has this graveyard card any way to be cast or activated from there now or on a later turn (timing and mana aside)? */
    private static boolean usableFromGraveyard(Card c, Player me) {
        if (!c.mayPlay(me).isEmpty()) return true;
        for (SpellAbility sa : c.getAllPossibleAbilities(me, false)) {
            if (sa.isManaAbility()) continue;
            forge.game.spellability.AlternativeCost alt = sa.getAlternativeCost();
            if (alt == forge.game.spellability.AlternativeCost.Flashback || alt == forge.game.spellability.AlternativeCost.Escape
                    || alt == forge.game.spellability.AlternativeCost.Disturb || alt == forge.game.spellability.AlternativeCost.Harmonize
                    || alt == forge.game.spellability.AlternativeCost.Mayhem) return true;      // cast from the graveyard
            if (sa.getRestrictions() != null && sa.getRestrictions().getZone() == ZoneType.Graveyard) return true;      // unearth, embalm, scavenge...
        }
        return false;
    }

    private static boolean anyPlayerMayActivate(Card c) {
        for (SpellAbility sa : c.getSpellAbilities()) {
            if (!sa.isActivatedAbility()) continue;
            String who = sa.getRestrictions() == null ? null : sa.getRestrictions().getActivator();
            if (who != null && !"You".equals(who)) return true;
        }
        return false;
    }

    /** Priority for the human: returns the chosen ability, or null to pass. */
    List<SpellAbility> askPriority(Player me) {
        // A hosted concession can be applied by the priority event after Forge checked the
        // player was still active. Leave this priority boundary without opening a new request.
        if (hostedPlayerLeft()) return null;
        batching = false;
        if (!keepUndo || (!undoPoints.isEmpty() && !undoable(undoPoints.peek()))) undoPoints.clear();
        keepUndo = false;
        PhaseType phase = game.getPhaseHandler().getPhase();
        boolean myTurn = game.getPhaseHandler().isPlayerTurn(me);
        boolean full = settings.fullControl();
        boolean stop = settings.stopAt(phase, myTurn) && game.getStack().isEmpty();
        boolean respond = !game.getStack().isEmpty();
        // a stop clicked on the phase ladder (transient): priority there even with nothing to cast, then it is spent
        boolean transientStop = settings.transientStopAt(phase, myTurn, game.getPhaseHandler().getTurn());
        if (settings.transientSpent()) sendSettings();
        List<SpellAbility> playable = new ArrayList<>();
        List<Card> candidates = new ArrayList<>(me.getCardsIn(List.of(ZoneType.Hand, ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command)));
        for (Card c : me.getCardsIn(ZoneType.Sideboard)) if (!c.mayPlay(me).isEmpty()) candidates.add(c);      // Wish: a card from outside the game
        for (Player other : game.getPlayers()) {      // Ragavan / Gonti: the card is in the opponent's exile but we may cast it
            if (other != me) candidates.addAll(other.getCardsIn(ZoneType.Exile));
        }
        // "Any player may activate this ability" (Activator$ Player: Xantcha, Sleeper Agent; Lethal Vapors...) on a permanent we don't
        // control; Forge's restriction check leaves only those abilities
        for (Player other : game.getPlayers()) {
            if (other == me) continue;
            for (Card c : other.getCardsIn(ZoneType.Battlefield)) if (anyPlayerMayActivate(c)) candidates.add(c);
        }
        for (Player p : game.getPlayers()) {      // the top card of a library we may play (Xanathar: the opponent's; Future Sight, Courser of Kruphix: our own)
            Card top = topOfLibrary(p);
            if (top != null && !top.mayPlay(me).isEmpty()) candidates.add(top);
        }
        for (Card c : candidates) {
            for (SpellAbility sa : c.getAllPossibleAbilities(me, true)) {
                if (!sa.isManaAbility()) playable.add(sa);
            }
        }
        offered.clear();
        offeredTaps.clear();
        offeredTapColors.clear();
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_ActionsAvailableReq);
        List<Action> fromOtherZones = new ArrayList<>();
        for (SpellAbility sa : playable) {
            Card host = sa.getHostCard();
            boolean canAfford = sa.isLandAbility() || affordable(sa, me);
            // "Equip—Pay {3} or discard a card" (AlternateCost$): offered when either cost can be paid; without the mana, the action
            // shows the other cost (the client treats a costed action with no auto-tap solution as unaffordable)
            SpellAbility shownCost = sa;
            if (!canAfford && sa.isActivatedAbility() && sa.hasParam("AlternateCost")) {
                for (SpellAbility v : alternateCostVariants(sa, me)) { canAfford = true; shownCost = v; break; }
            }
            if (!canAfford && sa.getPayCosts() != null && sa.getPayCosts().hasManaCost() && hasDevotionSource(me)) {
                autoTap(sa, me, new ArrayList<>(), new java.util.IdentityHashMap<>());      // Forge's payer does not know Nykthos' devotion mana
                canAfford = lastAutoTapDevotion;
            }
            boolean companion = sync.isCompanionMove(sa);
            boolean elsewhere = !companion && !host.isInZone(ZoneType.Hand) && !host.isInZone(ZoneType.Battlefield) && !host.getType().isVanguard();      // an avatar's ability is always on offer, never a "castable from there" card
            if (!canAfford && !elsewhere) continue;
            if (!elsewhere && !sa.isLandAbility() && !hasLegalTargets(sa)) continue;      // Dismember with no creature around
            CardStateName door = roomDoor(sa);      // a Room: the half being cast from hand, or the locked door being unlocked on the battlefield
            boolean unlockDoor = door != null && sa.isUnlock();
            // a modal double-faced card in hand: the back face is its own action (PlayMDFC / CastMDFC, the client shows both faces to pick from)
            boolean mdfcBack = host.isModal() && !host.isInZone(ZoneType.Battlefield) && sa.getCardStateName() == CardStateName.Backside && (sa.isLandAbility() || sa.isSpell());
            ActionType at = mdfcBack ? (sa.isLandAbility() ? ActionType.ActionType_PlayMDFC : ActionType.ActionType_CastMDFC)
                    : companion || unlockDoor ? ActionType.ActionType_Special : sa.isLandAbility() ? ActionType.ActionType_Play : sa.isAdventure() ? ActionType.ActionType_CastAdventure
                    : door != null && sa.isSpell() ? (door == CardStateName.LeftSplit ? ActionType.ActionType_CastLeftRoom : ActionType.ActionType_CastRightRoom)
                    : sa.isSpell() ? ActionType.ActionType_Cast : ActionType.ActionType_Activate;
            int iid = iid(host);
            int abilityGrp = 0;
            if (unlockDoor) {
                abilityGrp = door == CardStateName.LeftSplit ? ROOM_UNLOCK_LEFT : ROOM_UNLOCK_RIGHT;      // the client builds its "Unlock <room>" confirm from these two ids
            } else if (at == ActionType.ActionType_Cast && sa.isOptionalCostPaid(forge.game.spellability.OptionalCost.AltCost)) {
                // "If you control a commander, you may cast this spell without paying its mana cost" (Deadly Rollick, Fierce Guardianship):
                // a second cast of the same card, named by its printed static ability; with ability 0 it collided with the normal cast's key
                // and was offered only when the normal cast could not be paid
                abilityGrp = altCostAbility(sa, host);
            } else if (at == ActionType.ActionType_Activate || (at == ActionType.ActionType_Cast && sa.getAlternativeCost() != null)) {
                abilityGrp = abilities.abilityId(sa, grp(host));
            } else if (companion) {
                abilityGrp = sync.companionAbilityId(host);      // "Companion — {3}: put it into your hand" is a special action on the card
            }
            String key = iid + ":" + at + ":" + abilityGrp;
            if (offered.containsKey(key)) continue;
            Action.Builder ab = Action.newBuilder().setActionType(at).setGrpId(grp(host)).setInstanceId(iid);
            if (abilityGrp != 0) ab.setAbilityGrpId(abilityGrp);
            if (at != ActionType.ActionType_Play && at != ActionType.ActionType_PlayMDFC) {
                SpellAbility costSa = withPreviewCost(shownCost, me);
                addManaCost(ab, costSa, iid);
                // without an auto-tap solution the client treats a costed action as unaffordable: no playable highlight
                List<SpellAbility> taps = new ArrayList<>();
                Map<SpellAbility, String> tapColors = new java.util.IdentityHashMap<>();
                com.wizards.mtga.gre.AutoTapSolution sol = autoTap(costSa, me, taps, tapColors);
                offeredTaps.put(key, taps);
                offeredTapColors.put(key, tapColors);
                if (sol != null) ab.setAutoTapSolution(sol);
                else if (sa.getPayCosts() != null && sa.getPayCosts().getTotalMana().getCMC() > 0) System.out.println("[mtga] no auto-tap solution for " + sa);
            }
            // castable from exile/graveyard (adventures, flashback): listed in the game state even when unaffordable,
            // so the client keeps the card next to the hand
            if (elsewhere) fromOtherZones.add(ab.build());
            if (!canAfford) continue;
            offered.put(key, sa);
            if (Boolean.getBoolean("mtga.dumpactions")) System.out.println("[mtga] DUMPACTION " + host.getName() + " " + ab.build().toString().replace('\n', ' '));
            req.getActionsAvailableReqBuilder().addActions(ab);
        }
        // keep a card listed while it stays where it is (e.g. on an adventure during the opponent's turn, when timing hides it)
        otherZoneActions.keySet().removeIf(k -> {
            Card c = sync.card(k);
            if (c == null || iid(c) != k || c.isInZone(ZoneType.Hand) || c.isInZone(ZoneType.Battlefield) || c.isInZone(ZoneType.Stack)) return true;
            // a temporary permission (Ragavan: until end of turn) is gone with its effect; adventure / foretold cards stay castable
            if (c.isInZone(ZoneType.Sideboard)) return c.getMayPlay().isEmpty();      // Wish's permission ended (or was used)
            if (c.isInZone(ZoneType.Library)) return topOfLibrary(c.getOwner()) != c || c.mayPlay(me).isEmpty();      // no longer on top, or the effect ended
            // a graveyard card stays while it can still be used from there (its own flashback, escape, unearth...); a granted one (Snapcaster
            // Mage's flashback until end of turn) left the card listed by the hand for good once it expired
            if (c.isInZone(ZoneType.Graveyard)) {
                boolean gone = !usableFromGraveyard(c, me);
                if (gone) GRAVEYARD_DROPPED.incrementAndGet();
                return gone;
            }
            return c.isInZone(ZoneType.Exile) && !c.isOnAdventure() && !c.isForetold() && c.getMayPlay().isEmpty();
        });
        // a card foretold this turn cannot be cast yet, so Forge offers nothing for it and it sat in the exile pile until the next turn. Arena
        // keeps a foretold card next to its owner's hand from the start (AltCardHolderCalculator: an exiled card with an action in the game
        // state goes by the hand): list a cast for it there; it is in no request, so it cannot be chosen before Forge allows it
        java.util.Set<Integer> listed = new java.util.HashSet<>();
        for (Action a : fromOtherZones) listed.add(a.getInstanceId());
        for (Card c : me.getCardsIn(ZoneType.Exile)) {
            if (!c.isForetold() || c.getOwner() != me || listed.contains(iid(c))) continue;
            fromOtherZones.add(Action.newBuilder().setActionType(ActionType.ActionType_Cast).setGrpId(grp(c)).setInstanceId(iid(c)).build());
            listed.add(iid(c));
        }
        // a land given "you may play that card this turn" by an effect (Tablet of Discovery's milled card, impulse draws) stays by the hand while the
        // permission lasts, also once the land drop is spent: it went back to the graveyard pile and looked like the permission was never given.
        // A standing permission on a permanent (Icetill Explorer: every land in the graveyard) still lists them only while a land can be played
        for (Card c : me.getCardsIn(List.of(ZoneType.Graveyard, ZoneType.Exile))) {
            if (!c.isLand() || listed.contains(iid(c))) continue;
            boolean granted = false;
            for (forge.game.card.CardPlayOption o : c.mayPlay(me)) if (o.getHost() != null && o.getHost().isImmutable()) granted = true;
            if (!granted) continue;
            fromOtherZones.add(Action.newBuilder().setActionType(ActionType.ActionType_Play).setGrpId(grp(c)).setInstanceId(iid(c)).build());
            LAND_LISTED_UNPLAYABLE.incrementAndGet();
        }
        for (Action a : fromOtherZones) otherZoneActions.putIfAbsent(a.getInstanceId(), new ArrayList<>());
        for (Integer k : new ArrayList<>(otherZoneActions.keySet())) {
            List<Action> now = new ArrayList<>();
            for (Action a : fromOtherZones) if (a.getInstanceId() == k) now.add(a);
            if (!now.isEmpty()) otherZoneActions.put(k, now);
            else if (otherZoneActions.get(k).stream().allMatch(a -> a.getActionType() == ActionType.ActionType_Play || a.getActionType() == ActionType.ActionType_PlayMDFC)) {
                otherZoneActions.remove(k);      // a land is playable from there only while its permission lasts (Icetill Explorer died, land drop spent)
            }
        }
        List<Action> hypothetical = new ArrayList<>();
        for (List<Action> l : otherZoneActions.values()) hypothetical.addAll(l);
        sync.setHypotheticalActions(hypothetical);
        // unforced: when the human just auto-passes, a priority-only change is not sent (it made every step blink
        // twice on the client's phase ladder); a prompt below sends the full decision-time diff with the request
        sendDiff(true, false);
        if (me != human) {
            // this client is playing the other player's turn (Emrakul): stop in its main phases and to respond, skip the rest
            if (offered.isEmpty() || !(phase.isMain() || respond)) return null;
        } else {
            if (!full && settings.autoPassTurn()) return null;
            if (!full && settings.autoPassUnlessOpponentAction() && !respond) return null;
            if (!full && respond && settings.autoResolveStack()) return null;
            if (!full && !transientStop && (playable.isEmpty() || !(stop || respond))) return null;
            if (offered.isEmpty() && !full && !transientStop) return null;      // nothing to do but pass: do not bother the client
        }
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {      // tap for mana by hand (floating mana)
            for (SpellAbility ma : c.getManaAbilities()) {
                ma.setActivatingPlayer(me);
                if (!ma.canPlay() || !producesMana(ma)) continue;      // e.g. Command Tower without a commander
                int iid = iid(c), abilityGrp = abilities.abilityId(ma, grp(c));
                String key = iid + ":" + ActionType.ActionType_Activate_Mana + ":" + abilityGrp;
                if (offered.containsKey(key)) continue;
                offered.put(key, ma);
                Action.Builder ab = Action.newBuilder().setActionType(ActionType.ActionType_Activate_Mana).setGrpId(grp(c)).setInstanceId(iid);
                if (abilityGrp != 0) ab.setAbilityGrpId(abilityGrp);
                addManaCost(ab, ma, iid);
                addManaOptions(ab, ma, iid, abilityGrp);
                req.getActionsAvailableReqBuilder().addActions(ab);
            }
        }
        req.getActionsAvailableReqBuilder().addActions(Action.newBuilder().setActionType(ActionType.ActionType_Pass));
        if (!undoPoints.isEmpty()) req.setAllowUndo(true);      // mana tapped at this prompt can be taken back
        System.out.println("[mtga] turn " + game.getPhaseHandler().getTurn() + " " + phase + " offering " + offered.keySet()
                + (undoPoints.isEmpty() ? "" : " (undo " + undoPoints.size() + ")"));
        sendRequest(req);

        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_PerformActionResp, ClientMessageType.ClientMessageType_ConcedeReq,
                ClientMessageType.ClientMessageType_UndoReq), () -> false);
        if (r == INVALIDATED_DECISION) return askPriority(me);
        if (r.getType() == ClientMessageType.ClientMessageType_ConcedeReq) {
            human.concede();
            return null;
        }
        if (r.getType() == ClientMessageType.ClientMessageType_UndoReq) {
            if (!undoPoints.isEmpty() && undoable(undoPoints.peek())) {
                restore(undoPoints.pop(), true);
                System.out.println("[mtga] undo: mana tap taken back (" + undoPoints.size() + " left)");
            }
            keepUndo = true;
            return askPriority(me);
        }
        System.out.println("[mtga] client replied " + r.getPerformActionResp().toString().replace("\n", " "));
        for (Action a : r.getPerformActionResp().getActionsList()) {
            if (a.getActionType() == ActionType.ActionType_Pass) return null;
            SpellAbility sa = offered.get(a.getInstanceId() + ":" + a.getActionType() + ":" + a.getAbilityGrpId());
            if (sa == null) {      // tolerate a missing/odd abilityGrpId: first offer for that object and type
                for (Map.Entry<String, SpellAbility> e : offered.entrySet()) {
                    if (e.getKey().startsWith(a.getInstanceId() + ":" + a.getActionType() + ":")) { sa = e.getValue(); break; }
                }
            }
            if (sa != null && sa.isManaAbility()) {
                UndoPoint before = undoPoint();
                applyManaChoice(sa, a);
                forge.game.player.PlaySpellAbility.playSpellAbility(me.getController(), me, sa);
                undoPoints.push(before);
                keepUndo = true;
                return askPriority(me);      // mana floats in the pool; the player keeps priority
            }
            if (sa != null) {
                pendingTaps = offeredTaps.get(a.getInstanceId() + ":" + a.getActionType() + ":" + a.getAbilityGrpId());
                pendingTapColors = offeredTapColors.get(a.getInstanceId() + ":" + a.getActionType() + ":" + a.getAbilityGrpId());
                return List.of(sa);
            }
            System.out.println("[mtga] client chose an action we did not offer: " + a);
        }
        return null;
    }

    // ---- combat ------------------------------------------------------------------------------------------------

    void askAttackers(Player me, forge.game.combat.Combat combat) {
        if (hostedPlayerLeft()) return;
        // every defender the client can name: the opposing player, planeswalkers and battles (a battle goes out as a PlanesWalker
        // recipient: the client only matches the recipient's entity id, never the card type)
        List<GameEntity> defenders = new ArrayList<>();
        for (GameEntity e : combat.getDefenders()) if (e instanceof Player || (e instanceof Card && (((Card) e).isPlaneswalker() || ((Card) e).isBattle()))) defenders.add(e);
        if (defenders.isEmpty()) return;
        Map<Card, List<GameEntity>> legal = new java.util.LinkedHashMap<>();
        for (Card c : me.getCreaturesInPlay()) {
            List<GameEntity> ok = new ArrayList<>();
            for (GameEntity d : defenders) if (forge.game.combat.CombatUtil.canAttack(c, d)) ok.add(d);
            if (!ok.isEmpty()) legal.put(c, ok);
        }
        if (legal.isEmpty()) return;
        List<Card> candidates = new ArrayList<>(legal.keySet());
        Map<Card, GameEntity> chosen = new java.util.LinkedHashMap<>();      // attacker -> the defender the player picked
        // Forge asks again after an illegal declaration (Mogg Flunkies alone) with those attackers still in combat: start from them, so the
        // player sees them selected and taking one back really takes it out of combat
        for (Card c : candidates) {
            if (!combat.isAttacking(c)) continue;
            GameEntity d = combat.getDefenderByAttacker(c);
            chosen.put(c, d != null && legal.get(c).contains(d) ? d : preferredDefender(legal.get(c)));
        }
        attackCombat = combat;
        // "You may exert this creature as it attacks": the client shows Attack / Exert for an attacker listed twice, the second time
        // with alternativeGrpId 162 (AbilityType_Exert); Forge asks exertAttackers right after the declaration
        exertable.clear();
        exerting.clear();
        exertable.addAll(forge.game.combat.CombatUtil.getOptionalAttackCostCreatures(new CardCollection(candidates), forge.game.cost.CostExert.class));
        System.out.println("[mtga] turn " + game.getPhaseHandler().getTurn() + " asking attackers among " + candidates.size()
                + (exertable.isEmpty() ? "" : " (may exert " + exertable + ")"));
        sendRequest(attackersReq(legal, chosen));

        while (true) {
            ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_DeclareAttackersResp,
                    ClientMessageType.ClientMessageType_SubmitAttackersReq), () -> {
                legal.entrySet().removeIf(e -> {
                    Card attacker = e.getKey();
                    e.getValue().removeIf(defender -> !presentDefender(defender)
                            || !forge.game.combat.CombatUtil.canAttack(attacker, defender));
                    return !attacker.isInPlay() || attacker.getController() != me || e.getValue().isEmpty();
                });
                candidates.retainAll(legal.keySet());
                chosen.entrySet().removeIf(e -> !legal.getOrDefault(e.getKey(), List.of()).contains(e.getValue()));
                exertable.retainAll(legal.keySet());
                exerting.retainAll(chosen.keySet());
                if (legal.isEmpty()) return false;
                sendRequest(attackersReq(legal, chosen));
                return true;
            });
            if (hostedPlayerLeft()) return;
            if (r == INVALIDATED_DECISION) {
                session.sendGre(req(GREMessageType.GREMessageType_SubmitAttackersResp));
                return;
            }
            System.out.println("[mtga] client combat message " + r.getType() + " " + r.toString().replace("\n", " "));
            if (r.getType() == ClientMessageType.ClientMessageType_DeclareAttackersResp) {
                // each response only lists the attackers the player just toggled (DeclareAttackerRequest.UpdateAttacker)
                if (r.getDeclareAttackersResp().getAutoDeclare()) {
                    chosen.clear();
                    exerting.clear();
                    for (Card c : candidates) chosen.put(c, preferredDefender(legal.get(c)));
                }
                // switching Attack <-> Exert sends the old variant undeclared and the new one declared: undeclares first
                List<com.wizards.mtga.gre.Attacker> toggled = new ArrayList<>(r.getDeclareAttackersResp().getSelectedAttackersList());
                toggled.sort(java.util.Comparator.comparing(com.wizards.mtga.gre.Attacker::hasSelectedDamageRecipient));
                for (com.wizards.mtga.gre.Attacker a : toggled) {
                    Card c = sync.card(a.getAttackerInstanceId());
                    if (c == null || !legal.containsKey(c)) continue;
                    if (a.hasSelectedDamageRecipient()) {
                        GameEntity d = defenderOf(a.getSelectedDamageRecipient(), legal.get(c));
                        if (d == null) {
                            System.out.println("[mtga] ignored attacker selection with an illegal defender");
                            continue;
                        }
                        chosen.put(c, d);
                        if (a.getAlternativeGrpId() == ALT_ATTACK_EXERT && exertable.contains(c)) exerting.add(c); else exerting.remove(c);
                    } else if (exerting.contains(c) == (a.getAlternativeGrpId() == ALT_ATTACK_EXERT)) {
                        chosen.remove(c);      // the variant it was declared with was undeclared
                        exerting.remove(c);
                    }
                }
                sendRequest(attackersReq(legal, chosen));      // echo (also after "All Attack": it only selects); the client then submits
                continue;
            }
            break;
        }
        for (Card c : candidates) if (combat.isAttacking(c) && !chosen.containsKey(c)) combat.removeFromCombat(c);
        for (Map.Entry<Card, GameEntity> e : chosen.entrySet()) {
            if (!combat.isAttacking(e.getKey()) || combat.getDefenderByAttacker(e.getKey()) != e.getValue()) combat.addAttacker(e.getKey(), e.getValue());
        }
        if (!aloneWarnings(chosen).isEmpty()) System.out.println("[mtga] attack refused: " + aloneWarnings(chosen).keySet() + " can't attack alone");
        attackCombat = null;
        exerting.retainAll(chosen.keySet());
        if (!exerting.isEmpty()) System.out.println("[mtga] exerting " + exerting);
        session.sendGre(req(GREMessageType.GREMessageType_SubmitAttackersResp));
    }

    private boolean presentDefender(GameEntity defender) {
        if (defender instanceof Player p) return p.isInGame();
        if (!(defender instanceof Card card) || !card.isInPlay() || !card.getController().isInGame()) return false;
        Card current = game.getCardState(card);
        return current != null && current.equalsWithGameTimestamp(card) && current.isInPlay();
    }

    /** The default target of a mass or auto attack: the player when legal, else the first planeswalker or battle. */
    private static GameEntity preferredDefender(List<GameEntity> options) {
        for (GameEntity d : options) if (d instanceof Player) return d;
        return options.get(0);
    }

    private GameEntity defenderOf(com.wizards.mtga.gre.DamageRecipient dr, List<GameEntity> options) {
        for (GameEntity d : options) {
            if (dr.getType() == com.wizards.mtga.gre.DamageRecType.DamageRecType_PlanesWalker && d instanceof Card && iid((Card) d) == dr.getPlaneswalkerInstanceId()) return d;
            if (dr.getType() == com.wizards.mtga.gre.DamageRecType.DamageRecType_Player && d instanceof Player p && sync.seatOf(p) == dr.getPlayerSystemSeatId()) return d;
        }
        return null;
    }

    /** Attacker.alternativeGrpId of the exerting variant of an attack (AbilityType_Exert): the client labels that option "Exert". */
    static final int ALT_ATTACK_EXERT = 162;

    /** Targets another player picked for this player's ability (TargetingPlayer$, Pandemonium); read by SelfPlay's pandemonium rig. */
    public static final java.util.concurrent.atomic.AtomicInteger TARGETS_BY_OTHER = new java.util.concurrent.atomic.AtomicInteger();
    /** This declaration's attackers that may be exerted, and those the player declared exerting (read by exertAttackers). */
    private final java.util.Set<Card> exertable = new java.util.HashSet<>(), exerting = new java.util.HashSet<>();

    private GREToClientMessage.Builder attackersReq(Map<Card, List<GameEntity>> legal, Map<Card, GameEntity> chosen) {
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_DeclareAttackersReq);
        for (Map.Entry<Card, List<GameEntity>> e : legal.entrySet()) {
            Card c = e.getKey();
            com.wizards.mtga.gre.Attacker plain = attackerOf(c, e.getValue());
            GameEntity pick = chosen.get(c);
            boolean exert = exerting.contains(c);
            com.wizards.mtga.gre.Attacker.Builder a = plain.toBuilder();
            if (pick != null && !exert) a.setSelectedDamageRecipient(recipientOf(pick));
            req.getDeclareAttackersReqBuilder().addAttackers(a).addQualifiedAttackers(plain);
            if (exertable.contains(c)) {
                com.wizards.mtga.gre.Attacker plainExert = plain.toBuilder().setAlternativeGrpId(ALT_ATTACK_EXERT).build();
                com.wizards.mtga.gre.Attacker.Builder x = plainExert.toBuilder();
                if (pick != null && exert) x.setSelectedDamageRecipient(recipientOf(pick));
                req.getDeclareAttackersReqBuilder().addAttackers(x).addQualifiedAttackers(plainExert);
            }
        }
        // "can't attack alone" (Mogg Flunkies): the client marks the creature and keeps Submit disabled while the warning stands
        for (Card c : aloneWarnings(chosen).keySet()) {
            req.getDeclareAttackersReqBuilder().addAttackWarnings(com.wizards.mtga.gre.AttackWarning.newBuilder()
                    .setInstanceId(iid(c)).setType(com.wizards.mtga.gre.AttackWarningType.AttackWarningType_CannotAttackAlone).setWarningPromptId(cantAttackAlonePrompt()));
        }
        req.getDeclareAttackersReqBuilder().setCanSubmitAttackers(true);
        return req;
    }

    /** Client prompt "This creature can't attack alone." (the card database's Prompts table; 120 in today's client). */
    private int cantAttackAlonePrompt() {
        int id = db.promptId("This creature can't attack alone.");
        return id != 0 ? id : 120;
    }
    /** The combat whose attackers are being asked (null outside askAttackers): the other attackers and Forge's attack restrictions. */
    private forge.game.combat.Combat attackCombat;

    /**
     * Chosen attackers that break a "can't attack alone" restriction (also "only with two others", Forge's NEED_TWO_OTHERS) with this
     * selection plus any attackers already in combat that are not the player's to choose.
     */
    private Map<Card, forge.game.combat.AttackRestrictionType> aloneWarnings(Map<Card, GameEntity> chosen) {
        Map<Card, forge.game.combat.AttackRestrictionType> out = new java.util.LinkedHashMap<>();
        forge.game.combat.Combat combat = attackCombat;
        if (combat == null || chosen.isEmpty()) return out;
        Map<Card, GameEntity> all = new java.util.LinkedHashMap<>();
        for (Map.Entry<Card, GameEntity> e : combat.getAttackersAndDefenders().entrySet()) {
            if (!e.getKey().getController().equals(chosen.keySet().iterator().next().getController())) all.put(e.getKey(), e.getValue());
        }
        all.putAll(chosen);
        Map<Card, forge.game.combat.AttackRestriction> restrictions = combat.getAttackConstraints().getRestrictions();
        for (Card c : chosen.keySet()) {
            forge.game.combat.AttackRestriction r = restrictions.get(c);
            if (r == null) continue;
            for (forge.game.combat.AttackRestrictionType t : r.getViolation(all)) {
                if (t == forge.game.combat.AttackRestrictionType.NOT_ALONE || t == forge.game.combat.AttackRestrictionType.NEED_TWO_OTHERS) out.put(c, t);
            }
        }
        return out;
    }

    private com.wizards.mtga.gre.DamageRecipient recipientOf(GameEntity d) {
        if (d instanceof Card) {
            return com.wizards.mtga.gre.DamageRecipient.newBuilder()
                    .setType(com.wizards.mtga.gre.DamageRecType.DamageRecType_PlanesWalker).setPlaneswalkerInstanceId(iid((Card) d)).build();
        }
        return com.wizards.mtga.gre.DamageRecipient.newBuilder()
                .setType(com.wizards.mtga.gre.DamageRecType.DamageRecType_Player).setPlayerSystemSeatId(sync.seatOf((Player) d)).build();
    }

    private com.wizards.mtga.gre.Attacker attackerOf(Card c, List<GameEntity> options) {
        com.wizards.mtga.gre.Attacker.Builder b = com.wizards.mtga.gre.Attacker.newBuilder().setAttackerInstanceId(iid(c));
        for (GameEntity d : options) b.addLegalDamageRecipients(recipientOf(d));
        return b.build();
    }

    private GREToClientMessage.Builder blockersReq(List<Card> blockers, List<Card> attackers, Map<Card, Card> assignment) {
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_DeclareBlockersReq);
        for (Card b : blockers) {
            com.wizards.mtga.gre.Blocker.Builder bb = com.wizards.mtga.gre.Blocker.newBuilder().setBlockerInstanceId(iid(b))
                    .setMinAttackers(0).setMaxAttackers(1);
            for (Card a : attackers) {
                if (forge.game.combat.CombatUtil.canBlock(a, b)) bb.addAttackerInstanceIds(iid(a));
            }
            Card chosen = assignment.get(b);
            if (chosen != null) bb.addSelectedAttackerInstanceIds(iid(chosen));
            req.getDeclareBlockersReqBuilder().addBlockers(bb);
        }
        // the client lets the pick stand but greys out Submit (warning icon + tooltip) while a block is illegal, like the GRE
        Map<Card, Integer> perAttacker = new HashMap<>();
        for (Card a : assignment.values()) perAttacker.merge(a, 1, Integer::sum);
        for (Map.Entry<Card, Integer> e : perAttacker.entrySet()) {
            if (!forge.game.combat.CombatUtil.canAttackerBeBlockedWithAmount(e.getKey(), e.getValue(), game.getCombat().getDefenderPlayerByAttacker(e.getKey()))) {
                req.getDeclareBlockersReqBuilder().addBlockWarnings(com.wizards.mtga.gre.BlockWarning.newBuilder()
                        .setInstanceId(iid(e.getKey())).setType(com.wizards.mtga.gre.BlockWarningType.BlockWarningType_InsufficientBlockers)
                        .setWarningPromptId(117));
            }
        }
        if (assignment.size() == 1) {
            Card only = assignment.keySet().iterator().next();
            if (only.hasKeyword("CARDNAME can't attack or block alone.") || only.hasKeyword("CARDNAME can't block alone.")) {
                req.getDeclareBlockersReqBuilder().addBlockWarnings(com.wizards.mtga.gre.BlockWarning.newBuilder()
                        .setInstanceId(iid(only)).setType(com.wizards.mtga.gre.BlockWarningType.BlockWarningType_CannotBlockAlone)
                        .setWarningPromptId(119));
            }
        }
        return req;
    }

    private static void applyAssignment(forge.game.combat.Combat combat, List<Card> blockers, Map<Card, Card> assignment) {
        for (Card b : blockers) combat.undoBlockingAssignment(b);
        for (Map.Entry<Card, Card> e : assignment.entrySet()) combat.addBlocker(e.getValue(), e.getKey());
    }

    void askBlockers(Player me, forge.game.combat.Combat combat) {
        if (hostedPlayerLeft()) return;
        List<Card> attackers = new ArrayList<>(combat.getAttackers().stream()
                .filter(a -> combat.getDefenderPlayerByAttacker(a) == me).toList());
        if (attackers.isEmpty()) return;
        List<Card> blockers = new ArrayList<>();
        for (Card c : me.getCreaturesInPlay()) {
            for (Card a : attackers) {
                if (forge.game.combat.CombatUtil.canBlock(a, c)) { blockers.add(c); break; }
            }
        }
        if (blockers.isEmpty()) return;
        Map<Card, Card> assignment = new HashMap<>();   // blocker -> attacker
        System.out.println("[mtga] turn " + game.getPhaseHandler().getTurn() + " asking blockers among " + blockers.size());
        sendRequest(blockersReq(blockers, attackers, assignment));

        while (true) {
            ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_DeclareBlockersResp,
                    ClientMessageType.ClientMessageType_SubmitBlockersReq), () -> {
                attackers.removeIf(a -> !a.isInPlay() || !a.getController().isInGame()
                        || !combat.getAttackers().contains(a) || combat.getDefenderPlayerByAttacker(a) != me);
                blockers.removeIf(b -> {
                    boolean gone = !b.isInPlay() || b.getController() != me;
                    if (gone) combat.undoBlockingAssignment(b);
                    return gone;
                });
                assignment.entrySet().removeIf(e -> !blockers.contains(e.getKey()) || !attackers.contains(e.getValue())
                        || !forge.game.combat.CombatUtil.canBlock(e.getValue(), e.getKey()));
                applyAssignment(combat, blockers, assignment);
                if (attackers.isEmpty() || blockers.isEmpty()) return false;
                sendRequest(blockersReq(blockers, attackers, assignment));
                return true;
            });
            if (hostedPlayerLeft()) return;
            if (r == INVALIDATED_DECISION) break;
            System.out.println("[mtga] client combat message " + r.getType() + " " + r.toString().replace("\n", " "));
            if (r.getType() == ClientMessageType.ClientMessageType_DeclareBlockersResp) {
                for (com.wizards.mtga.gre.Blocker b : r.getDeclareBlockersResp().getSelectedBlockersList()) {
                    Card blocker = sync.card(b.getBlockerInstanceId());
                    if (!blockers.contains(blocker)) continue;
                    assignment.remove(blocker);
                    for (int aid : b.getSelectedAttackerInstanceIdsList()) {
                        Card attacker = sync.card(aid);
                        if (attackers.contains(attacker) && forge.game.combat.CombatUtil.canBlock(attacker, blocker))
                            assignment.put(blocker, attacker);
                    }
                }
                // the picks live in the combat while choosing: the state diff makes the client space the blockers and draw the lines
                applyAssignment(combat, blockers, assignment);
                // the client locks its UI until the server echoes the selection back
                sendRequest(blockersReq(blockers, attackers, assignment));
                continue;
            }
            // menace, "can't block alone", lures...: an illegal set of blocks is undone and the client is asked again
            String illegal = forge.game.combat.CombatUtil.validateBlocks(combat, me);
            if (illegal == null) break;
            System.out.println("[mtga] illegal blocks rejected: " + illegal);
            assignment.clear();
            applyAssignment(combat, blockers, assignment);
            sendRequest(blockersReq(blockers, attackers, assignment));
        }
        session.sendGre(req(GREMessageType.GREMessageType_SubmitBlockersResp));
    }

    /** Non-mana cost selections asked; "unless" costs paid with a choice of the player (SelfPlay asserts it for the unlesssac rig). */
    public static final java.util.concurrent.atomic.AtomicInteger COST_SELECTIONS = new java.util.concurrent.atomic.AtomicInteger(),
            UNLESS_COST_CHOSEN = new java.util.concurrent.atomic.AtomicInteger();

    /** Times the human was asked to divide combat damage (SelfPlay asserts it for the dmgassign rig). */
    public static final java.util.concurrent.atomic.AtomicInteger DAMAGE_ASSIGN_ASKED = new java.util.concurrent.atomic.AtomicInteger(),
            DAMAGE_ASSIGN_APPLIED = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Combat damage of one creature divided among several blockers (or a trampler's excess to the player / planeswalker): Arena's
     * assign-damage browser. An AssignDamageReq with one DamageAssigner (the creature, its total damage); each blocker is an assignment
     * whose minDamage is the damage that is lethal to it (the client marks it, auto-assign uses it) and whose assignedDamage is the
     * suggested split; with trample the attacked player or permanent is one more assignment (the client then insists on lethal to every
     * blocker first). Answered by AssignDamageResp with the same assigner and the chosen amounts. Null: keep Forge's own split.
     */
    Map<Card, Integer> askAssignDamage(Card attacker, List<Card> blockers, int damage, GameEntity defender, Map<Card, Integer> suggested) {
        boolean toQuarry = defender != null && attacker.isAttacking()
                && (attacker.hasKeyword(forge.game.keyword.Keyword.TRAMPLE) || (attacker.hasKeyword("Trample:Planeswalker") && defender instanceof Card));
        int quarryId = !toQuarry ? 0 : defender instanceof Player p ? sync.seatOf(p) : iid((Card) defender);
        Map<Integer, Card> byId = new java.util.LinkedHashMap<>();
        com.wizards.mtga.gre.DamageAssigner.Builder da = com.wizards.mtga.gre.DamageAssigner.newBuilder().setInstanceId(iid(attacker)).setTotalDamage(damage);
        for (Card b : blockers) {
            int lethal = Math.max(1, forge.ai.ComputerUtilCombat.getEnoughDamageToKill(b, damage, attacker, true));
            int id = iid(b);
            byId.put(id, b);
            da.addAssignments(com.wizards.mtga.gre.DamageAssignment.newBuilder().setInstanceId(id).setMinDamage(Math.min(lethal, damage))
                    .setMaxDamage(damage).setAssignedDamage(suggested == null ? 0 : suggested.getOrDefault(b, 0)));
        }
        if (quarryId != 0) {
            da.addAssignments(com.wizards.mtga.gre.DamageAssignment.newBuilder().setInstanceId(quarryId).setMaxDamage(damage)
                    .setAssignedDamage(suggested == null ? 0 : suggested.getOrDefault(null, 0)));
        }
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_AssignDamageReq);
        req.getAssignDamageReqBuilder().addDamageAssigners(da);
        req.getPromptBuilder().setPromptId(PROMPT_ASSIGN_DAMAGE);
        System.out.println("[mtga] asking damage assignment for " + attacker + " (" + damage + ") among " + byId.keySet() + (quarryId != 0 ? " + " + quarryId : ""));
        DAMAGE_ASSIGN_ASKED.incrementAndGet();
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_AssignDamageResp));
        System.out.println("[mtga] client damage assignment " + r.getAssignDamageResp().toString().replace("\n", " "));
        Map<Card, Integer> out = new HashMap<>();
        int total = 0;
        for (com.wizards.mtga.gre.DamageAssigner a : r.getAssignDamageResp().getAssignersList()) {
            if (a.getInstanceId() != iid(attacker)) continue;
            for (com.wizards.mtga.gre.DamageAssignment x : a.getAssignmentsList()) {
                int n = x.getAssignedDamage();
                if (n <= 0) continue;
                if (quarryId != 0 && x.getInstanceId() == quarryId) out.merge(null, n, Integer::sum);
                else if (byId.containsKey(x.getInstanceId())) out.merge(byId.get(x.getInstanceId()), n, Integer::sum);
                else continue;
                total += n;
            }
        }
        if (total == damage) DAMAGE_ASSIGN_APPLIED.incrementAndGet();
        if (total != damage) {
            System.out.println("[mtga] damage assignment adds up to " + total + ", not " + damage + ": keeping the suggested split");
            return null;
        }
        // trample: the player gets damage only once every blocker has lethal damage assigned (the client checks it too)
        if (out.containsKey(null)) {
            for (Card b : blockers) {
                if (out.getOrDefault(b, 0) < Math.min(damage, Math.max(1, forge.ai.ComputerUtilCombat.getEnoughDamageToKill(b, damage, attacker, true)))) {
                    System.out.println("[mtga] trample damage to the player before lethal to " + b + ": keeping the suggested split");
                    return null;
                }
            }
        }
        return out;
    }

    private static final int PROMPT_ASSIGN_DAMAGE = 8;      // PromptMessage_AssignDamageReq

    // ---- targeting ---------------------------------------------------------------------------------------------

    /** Ask the client to choose targets for sa (single target slot); false if cancelled / impossible. */
    boolean askTargets(SpellAbility sa) {
        forge.game.spellability.TargetRestrictions tgt = sa.getTargetRestrictions();
        if (tgt == null) return true;
        Card host = sa.getHostCard();
        int min = tgt.getMinTargets(host, sa);
        int max = tgt.getMaxTargets(host, sa);
        if (max <= 0) return min <= 0;
        Map<Integer, Object> byId = targetCandidates(sa, tgt);
        if (byId.isEmpty()) return min == 0;
        // more targets needed than there are (Indomitable Creativity with X above the legal targets): the client could never submit, and
        // the fake client looped on it; give up and let the cast be undone
        if (min > byId.size()) {
            System.out.println("[mtga] " + sa + " needs " + min + " targets but only " + byId.size() + " are legal");
            return false;
        }
        // a trigger whose targets are forced (Soul-Guide Lantern entering with only the sacrificed Urza's Saga in a
        // graveyard) is not a question: take them, as Arena does
        if (sa.getRootAbility().isTrigger() && min >= 1 && byId.size() == min) {
            System.out.println("[mtga] forced targets for " + sa + ": " + byId.keySet());
            for (Object e : byId.values()) {
                if (e instanceof GameEntity ge) sa.getTargets().add(ge);
                else if (e instanceof SpellAbility tsa) sa.getTargets().add(tsa);
            }
            return askDistribution(sa);
        }
        System.out.println("[mtga] asking targets for " + sa + " among " + byId.keySet() + " min=" + min + " max=" + max);
        int abilityGrp = sa.isSpell() ? 0 : abilities.abilityId(sa.getRootAbility(), grp(host));
        List<Object> chosen = new ArrayList<>();
        sendRequest(targetsReq(byId, chosen, min, max, host, abilityGrp));
        java.util.function.BooleanSupplier refresh = () -> {
            Map<Integer, Object> fresh = targetCandidates(sa, tgt);
            List<Object> stillSelected = new ArrayList<>();
            for (Object selected : chosen) {
                for (Map.Entry<Integer, Object> old : byId.entrySet()) {
                    if (old.getValue() == selected && fresh.containsKey(old.getKey())) {
                        stillSelected.add(fresh.get(old.getKey()));
                        break;
                    }
                }
            }
            chosen.clear();
            chosen.addAll(stillSelected);
            byId.clear();
            byId.putAll(fresh);
            if (fresh.size() < min) return false;
            if (fresh.isEmpty()) return false;
            sendRequest(targetsReq(byId, chosen, min, max, host, abilityGrp));
            return true;
        };
        while (true) {
            ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_SelectTargetsResp,
                    ClientMessageType.ClientMessageType_SubmitTargetsReq, ClientMessageType.ClientMessageType_CancelActionReq), refresh);
            if (r == INVALIDATED_DECISION) {
                session.sendGre(req(GREMessageType.GREMessageType_SubmitTargetsResp));
                return min == 0;
            }
            System.out.println("[mtga] client target message " + r.getType() + " " + r.toString().replace("\n", " "));
            if (r.getType() == ClientMessageType.ClientMessageType_CancelActionReq) return false;
            if (r.getType() == ClientMessageType.ClientMessageType_SubmitTargetsReq && chosen.size() >= min) break;
            if (r.getType() == ClientMessageType.ClientMessageType_SelectTargetsResp) {
                // each response toggles the clicked target; the echo marks picks as Unselect (that draws the arrow) and
                // the client submits by itself once the selection is complete
                for (com.wizards.mtga.gre.Target t : r.getSelectTargetsResp().getTarget().getTargetsList()) {
                    Object e = byId.get(t.getTargetInstanceId());
                    if (e == null) continue;
                    if (chosen.contains(e)) chosen.remove(e);
                    else if (chosen.size() < max) chosen.add(e);
                }
            }
            sendRequest(targetsReq(byId, chosen, min, max, host, abilityGrp));
        }
        for (Object e : chosen) {
            if (e instanceof GameEntity ge) sa.getTargets().add(ge);
            else if (e instanceof SpellAbility tsa) sa.getTargets().add(tsa);
        }
        session.sendGre(req(GREMessageType.GREMessageType_SubmitTargetsResp));
        return askDistribution(sa);
    }

    private Map<Integer, Object> targetCandidates(SpellAbility sa, forge.game.spellability.TargetRestrictions tgt) {
        Map<Integer, Object> byId = new LinkedHashMap<>();
        for (GameEntity e : tgt.getAllCandidates(sa, false)) {
            if (e instanceof Player p && !p.isInGame()) continue;
            int id = e instanceof Player p ? sync.seatOf(p) : iid((Card) e);
            byId.put(id, e);
        }
        if (tgt.getZone() != null && tgt.getZone().contains(ZoneType.Stack)) {
            for (forge.game.spellability.SpellAbilityStackInstance si : game.getStack()) {
                if (!sa.canTargetSpellAbility(si.getSpellAbility())) continue;
                int id = sync.stackIid(si);
                if (id != 0) byId.put(id, si.getSpellAbility());
            }
        }
        return byId;
    }

    /**
     * "Divided as you choose" (Fury, Pyrokinesis, The Earth Crystal): once the targets are picked the amount must be split among
     * them, or the effect finds no share for a target and the game thread dies. A single target takes it all, as many targets as
     * the amount gets one each; otherwise the client's distribution spinners ask. False if the player cancelled.
     */
    private boolean askDistribution(SpellAbility sa) {
        if (!sa.isDividedAsYouChoose() || !sa.usesTargeting()) return true;
        List<GameObject> targets = new ArrayList<>();
        for (GameEntity e : sa.getTargets().getTargetEntities()) targets.add(e);
        if (targets.isEmpty()) return true;
        Integer fixed = sa.getDividedValue();
        int total = fixed != null ? fixed : forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("DividedAsYouChoose"), sa);
        Map<GameObject, Integer> shares = new LinkedHashMap<>();
        if (targets.size() == 1) {
            shares.put(targets.get(0), total);
        } else if (targets.size() >= total) {
            int left = total;
            for (GameObject t : targets) shares.put(t, left-- > 0 ? 1 : 0);
        } else {
            Map<Integer, GameObject> byId = new LinkedHashMap<>();
            for (GameObject t : targets) byId.put(t instanceof Player p ? sync.seatOf(p) : iid((Card) t), t);
            Card host = sa.getHostCard();
            GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_DistributionReq);
            req.getPromptBuilder().setPromptId(PROMPT_FORGE_TEXT).addParameters(textParam("Text", "Divide " + total + " among the targets"));
            req.getDistributionReqBuilder().setMinAmount(total).setMaxAmount(total).setMinPerTarget(1).setSourceId(iid(promptCard(host)))
                    .addAllTargetIds(byId.keySet()).addAllValidSelectedTargetIds(byId.keySet());
            System.out.println("[mtga] asking distribution of " + total + " among " + byId.keySet() + " for " + sa);
            sendRequest(req);
            ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_DistributionResp, ClientMessageType.ClientMessageType_CancelActionReq));
            System.out.println("[mtga] client distribution " + r.toString().replace("\n", " "));
            if (r.getType() != ClientMessageType.ClientMessageType_DistributionResp) return false;
            int sum = 0;
            for (com.wizards.mtga.gre.Distribution d : r.getDistributionResp().getDistributionsList()) {
                GameObject t = byId.get(d.getInstanceId());
                if (t == null) continue;
                shares.merge(t, d.getAmount(), Integer::sum);
                sum += d.getAmount();
            }
            if (sum != total) {      // the client enforces the sum, so this is a malformed answer: split evenly rather than hang
                shares.clear();
                int each = total / targets.size(), extra = total % targets.size(), i = 0;
                for (GameObject t : targets) shares.put(t, each + (i++ < extra ? 1 : 0));
            }
        }
        for (GameObject t : targets) sa.addDividedAllocation(t, shares.getOrDefault(t, 0));
        return true;
    }

    private GREToClientMessage.Builder targetsReq(Map<Integer, Object> byId, List<Object> chosen, int min, int max, Card host, int abilityGrp) {
        com.wizards.mtga.gre.TargetSelection.Builder sel = com.wizards.mtga.gre.TargetSelection.newBuilder()
                .setTargetIdx(1).setMinTargets(min).setMaxTargets(max).setSelectedTargets(chosen.size());
        for (Map.Entry<Integer, Object> e : byId.entrySet()) {
            sel.addTargets(com.wizards.mtga.gre.Target.newBuilder().setTargetInstanceId(e.getKey())
                    .setLegalAction(chosen.contains(e.getValue()) ? com.wizards.mtga.gre.SelectAction.SelectAction_Unselect
                            : com.wizards.mtga.gre.SelectAction.SelectAction_Select));
        }
        sel.getPromptBuilder().setPromptId(PROMPT_TARGETS);
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_SelectTargetsReq);
        req.getPromptBuilder().setPromptId(PROMPT_TARGETS);
        req.getSelectTargetsReqBuilder().addTargets(sel).setSourceId(iid(promptCard(host)));
        if (abilityGrp != 0) req.getSelectTargetsReqBuilder().setAbilityGrpId(abilityGrp);
        return req;
    }

    /** Kicker and other optional additional costs: CastingTimeOptionsReq (one option per cost + Done). */
    /**
     * The card a prompt should name for {@code host}. A spell copy cast by an effect (Isochron Scepter's copy of the imprinted
     * card) is not in any zone the client has seen when its kicker / target questions go out, and the client's kicker workflow
     * NREs on a card it has no view for (the game hung): name a card of the same name it does know (the imprinted original).
     */
    private Card promptCard(Card host) {
        if (host == null || sync.inClientState(host)) return host;
        for (ZoneType z : List.of(ZoneType.Exile, ZoneType.Stack, ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Hand)) {
            for (Card c : game.getCardsIn(z)) {
                if (c != host && c.getName().equals(host.getName()) && sync.inClientState(c) && !c.isFaceDown()) return c;
            }
        }
        return host;
    }

    List<forge.game.spellability.OptionalCostValue> askOptionalCosts(SpellAbility sa, List<forge.game.spellability.OptionalCostValue> options) {
        Card host = sa.getHostCard();
        int shown = iid(promptCard(host));
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_CastingTimeOptionsReq);
        Map<Integer, forge.game.spellability.OptionalCostValue> byCto = new HashMap<>();
        int cto = 0;
        for (forge.game.spellability.OptionalCostValue opt : options) {
            if (!sa.canPlayWithOptionalCost(opt)) continue;
            boolean kicker = opt.getType() == forge.game.spellability.OptionalCost.Kicker1 || opt.getType() == forge.game.spellability.OptionalCost.Kicker2;
            // The client has no UI for CastingTimeOptionType_OptionalCost (CastingTimeOptionRequest throws
            // NotImplementedException and the duel crashes): kicker uses the Kicker buttons, every other optional
            // additional cost ("you may blight 1", ...) the AdditionalCost browser, keyed by the card's own
            // additional-cost ability (Abilities.Category 5).
            int abilityId = abilities.abilityByText(grp(host), opt.getType().getName() + " " + opt.getCost().toSimpleString(), host);
            if (!kicker) {
                for (CardDb.Ability a : db.abilities(grp(host))) {
                    if (a.category() == 5) { abilityId = a.id(); break; }
                }
            }
            com.wizards.mtga.gre.CastingTimeOptionReq.Builder o = com.wizards.mtga.gre.CastingTimeOptionReq.newBuilder().setCtoId(++cto)
                    .setCastingTimeOptionType(kicker ? com.wizards.mtga.gre.CastingTimeOptionType.CastingTimeOptionType_Kicker
                            : com.wizards.mtga.gre.CastingTimeOptionType.CastingTimeOptionType_AdditionalCost)
                    .setAffectorId(shown).setAffectedId(shown).setPlayerIdToPrompt(StateSync.HUMAN_SEAT)
                    .setGrpId(abilityId);
            if (opt.getCost().hasManaCost()) o.addAllManaCost(manaRequirements(opt.getCost().getTotalMana(), shown));
            req.getCastingTimeOptionsReqBuilder().addCastingTimeOptionReq(o);
            byCto.put(cto, opt);
        }
        if (byCto.isEmpty()) return List.of();
        req.getCastingTimeOptionsReqBuilder().addCastingTimeOptionReq(com.wizards.mtga.gre.CastingTimeOptionReq.newBuilder().setCtoId(++cto)
                .setCastingTimeOptionType(com.wizards.mtga.gre.CastingTimeOptionType.CastingTimeOptionType_Done)
                .setAffectorId(shown).setAffectedId(shown).setPlayerIdToPrompt(StateSync.HUMAN_SEAT));
        System.out.println("[mtga] asking optional costs " + byCto.values() + " for " + host);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_CastingTimeOptionsResp, ClientMessageType.ClientMessageType_CancelActionReq));
        System.out.println("[mtga] client casting-time option " + r.toString().replace("\n", " "));
        List<forge.game.spellability.OptionalCostValue> chosen = new ArrayList<>();
        if (r.getType() != ClientMessageType.ClientMessageType_CastingTimeOptionsResp) return chosen;
        List<com.wizards.mtga.gre.CastingTimeOptionResp> resps = new ArrayList<>(r.getCastingTimeOptionsResp().getCastingTimeOptionRespsList());
        if (r.getCastingTimeOptionsResp().hasCastingTimeOptionResp()) resps.add(r.getCastingTimeOptionsResp().getCastingTimeOptionResp());
        for (com.wizards.mtga.gre.CastingTimeOptionResp resp : resps) {
            forge.game.spellability.OptionalCostValue opt = byCto.get(resp.getCtoId());
            if (opt != null && !chosen.contains(opt)) chosen.add(opt);
        }
        return chosen;
    }

    // client prompt ids for the choices of an "additional cost: A or B" spell (Bitter Triumph): "Discard a card" and "Pay N life."
    private static final int PROMPT_COST_DISCARD = 1024;
    private static final Map<Integer, Integer> PROMPT_COST_LIFE = Map.of(1, 4215, 2, 4271, 3, 4275, 4, 4249, 5, 4214, 6, 4327, 7, 4326, 10, 7022, 50, 4244);

    /**
     * "As an additional cost to cast this spell, A or B" (AlternateAdditionalCost, Bitter Triumph): Forge's own cast flow makes the
     * player pick one of the spell's variants before anything else; here the client's ChooseOrCost question does. Returns the variant
     * to cast, or null if none can be paid or the player cancelled.
     */
    /**
     * An activated ability with two costs to choose from ("Equip—Pay {3} or discard a card": AlternateCost$): Forge splits it into one
     * ability per cost (GameActionUtil.getAdditionalCostSpell, the printed cost first). The ones this player can pay right now.
     */
    private static List<SpellAbility> alternateCostVariants(SpellAbility sa, Player me) {
        List<SpellAbility> out = new ArrayList<>();
        sa.setActivatingPlayer(me);
        for (SpellAbility v : forge.game.GameActionUtil.getAdditionalCostSpell(sa)) {
            if (v == sa) continue;
            v.setActivatingPlayer(me);
            if (affordable(v, me) && forge.game.cost.CostPayment.canPayAdditionalCosts(v.getPayCosts(), v, false)) out.add(v);
        }
        return out;
    }

    /**
     * Which cost pays an AlternateCost$ ability (Bloodthorn Flail's equip): a choice button per payable cost, none when only one is.
     * Paying the cost without mana drops the auto-tap plan of the action. Null if cancelled.
     */
    SpellAbility askAlternateActivationCost(SpellAbility sa, Player me) {
        List<SpellAbility> variants = alternateCostVariants(sa, me);
        if (variants.isEmpty()) return sa;
        SpellAbility pick = variants.get(0);
        if (variants.size() > 1) {
            List<String> labels = new ArrayList<>();
            for (SpellAbility v : variants) {
                forge.game.cost.Cost c = v.getPayCosts();
                labels.add(c.isOnlyManaCost() ? "Pay " + c.getTotalMana().getSimpleString() : c.toSimpleString());
            }
            int i = askTextChoice(sa.getHostCard(), labels, "Choose how to pay for " + sa.getHostCard().getName());
            if (i < 0) return null;
            pick = variants.get(i);
        }
        System.out.println("[mtga] alternate activation cost " + pick.getPayCosts().toSimpleString() + " for " + sa.getHostCard());
        return pick;
    }

    SpellAbility askAlternativeAdditionalCost(SpellAbility sa) {
        Card host = sa.getHostCard();
        List<SpellAbility> alts = forge.game.GameActionUtil.getAdditionalCostSpell(sa);
        if (alts.size() == 1 && alts.get(0) == sa) return sa;      // no such keyword
        if (alts.size() <= 1) return alts.isEmpty() ? null : alts.get(0);
        // the cost each variant added, in the same order as getAdditionalCostSpell builds them
        List<forge.game.cost.Cost> costs = new ArrayList<>();
        for (forge.game.keyword.KeywordInterface ki : host.getKeywords()) {
            String k = ki.getOriginal();
            if (!k.startsWith("AlternateAdditionalCost")) continue;
            for (String s : k.split(":", 2)[1].split(":")) {
                SpellAbility probe = sa.copy();
                probe.setBasicSpell(false);
                probe.getPayCosts().add(new forge.game.cost.Cost(s, false));
                if (probe.canPlay()) costs.add(new forge.game.cost.Cost(s, false));
            }
        }
        if (costs.size() != alts.size()) return alts.get(0);
        List<Integer> prompts = new ArrayList<>();
        for (forge.game.cost.Cost c : costs) {
            int pid = 0;
            for (forge.game.cost.CostPart part : c.getCostParts()) {
                if (part instanceof forge.game.cost.CostDiscard d && "Card".equals(d.getType()) && "1".equals(d.getAmount())) pid = PROMPT_COST_DISCARD;
                else if (part instanceof forge.game.cost.CostPayLife l && l.getAmount().matches("\\d+")) pid = PROMPT_COST_LIFE.getOrDefault(Integer.parseInt(l.getAmount()), 0);
            }
            prompts.add(pid);
        }
        int shown = iid(promptCard(host));
        int pick = -1;
        if (!prompts.contains(0)) {
            GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_CastingTimeOptionsReq);
            com.wizards.mtga.gre.SelectNReq.Builder sn = com.wizards.mtga.gre.SelectNReq.newBuilder().setMinSel(1).setMaxSel(1)
                    .setContext(com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution)
                    .setListType(com.wizards.mtga.gre.SelectionListType.SelectionListType_Dynamic)
                    .setIdType(com.wizards.mtga.gre.IdType.IdType_PromptParameterIndex).setSourceId(shown);
            sn.getPromptBuilder().setPromptId(PROMPT_FORGE_TEXT);
            // the client reads option N from Parameters[id - 1]: the options come first, the heading text last
            for (int i = 0; i < prompts.size(); i++) {
                sn.getPromptBuilder().addParameters(PromptParameter.newBuilder().setParameterName("Option" + (i + 1))
                        .setType(ParameterType.ParameterType_PromptId).setPromptId(prompts.get(i)));
                sn.addIds(i + 1);
            }
            sn.getPromptBuilder().addParameters(textParam("Text", "Choose an additional cost to cast " + host.getName()));
            req.getCastingTimeOptionsReqBuilder().addCastingTimeOptionReq(com.wizards.mtga.gre.CastingTimeOptionReq.newBuilder().setCtoId(1)
                    .setCastingTimeOptionType(com.wizards.mtga.gre.CastingTimeOptionType.CastingTimeOptionType_ChooseOrCost)
                    .setAffectorId(shown).setAffectedId(shown).setPlayerIdToPrompt(StateSync.HUMAN_SEAT).setIsRequired(true).setSelectNReq(sn));
            System.out.println("[mtga] asking additional cost " + costs.stream().map(forge.game.cost.Cost::toSimpleString).toList() + " for " + host);
            sendRequest(req);
            ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_CastingTimeOptionsResp, ClientMessageType.ClientMessageType_CancelActionReq));
            System.out.println("[mtga] client casting-time option " + r.toString().replace("\n", " "));
            if (r.getType() != ClientMessageType.ClientMessageType_CastingTimeOptionsResp) return null;
            com.wizards.mtga.gre.CastingTimeOptionResp resp = r.getCastingTimeOptionsResp().getCastingTimeOptionResp();
            if (resp.getSelectNResp().getIdsCount() > 0) pick = (int) resp.getSelectNResp().getIds(0) - 1;
            if (pick < 0 || pick >= alts.size()) return null;
        } else {
            // a cost the client has no wording for: ask about each variant in turn, the last one is what is left
            for (int i = 0; i < alts.size() - 1 && pick < 0; i++) {
                if (askOptional(host, PROMPT_FORGE_TEXT, List.of(textParam("Text", "Pay " + costs.get(i).toSimpleString() + " as an additional cost?")), "additional cost " + costs.get(i))) pick = i;
            }
            if (pick < 0) pick = alts.size() - 1;
        }
        return alts.get(pick);
    }

    /**
     * An optional keyword cost (Offspring, Casualty, Squad, Conspire, ...): the player decides whether to pay it. The client's
     * AdditionalCost question lists the card's own ability (Offspring's), with the cost to pay.
     */
    boolean askKeywordCost(SpellAbility sa, forge.game.cost.Cost cost, forge.game.keyword.KeywordInterface keyword) {
        Card host = sa.getHostCard();
        int shown = iid(promptCard(host));
        String name = keyword.getKeyword().toString();
        int abilityId = 0;
        for (CardDb.Ability a : db.abilities(grp(host))) {
            if (a.text() != null && a.text().regionMatches(true, 0, name, 0, name.length())) { abilityId = a.id(); break; }
        }
        if (abilityId == 0) {
            return askOptional(host, PROMPT_FORGE_TEXT, List.of(textParam("Text", "Pay " + name + " " + cost.toSimpleString() + "?")), name + " " + host);
        }
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_CastingTimeOptionsReq);
        com.wizards.mtga.gre.CastingTimeOptionReq.Builder o = com.wizards.mtga.gre.CastingTimeOptionReq.newBuilder().setCtoId(1)
                .setCastingTimeOptionType(com.wizards.mtga.gre.CastingTimeOptionType.CastingTimeOptionType_AdditionalCost)
                .setAffectorId(shown).setAffectedId(shown).setPlayerIdToPrompt(StateSync.HUMAN_SEAT).setGrpId(abilityId);
        if (cost.hasManaCost()) o.addAllManaCost(manaRequirements(cost.getTotalMana(), shown));
        req.getCastingTimeOptionsReqBuilder().addCastingTimeOptionReq(o);
        req.getCastingTimeOptionsReqBuilder().addCastingTimeOptionReq(com.wizards.mtga.gre.CastingTimeOptionReq.newBuilder().setCtoId(2)
                .setCastingTimeOptionType(com.wizards.mtga.gre.CastingTimeOptionType.CastingTimeOptionType_Done)
                .setAffectorId(shown).setAffectedId(shown).setPlayerIdToPrompt(StateSync.HUMAN_SEAT));
        System.out.println("[mtga] asking keyword cost " + name + " " + cost.toSimpleString() + " for " + host);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_CastingTimeOptionsResp, ClientMessageType.ClientMessageType_CancelActionReq));
        System.out.println("[mtga] client casting-time option " + r.toString().replace("\n", " "));
        if (r.getType() != ClientMessageType.ClientMessageType_CastingTimeOptionsResp) return false;
        List<com.wizards.mtga.gre.CastingTimeOptionResp> resps = new ArrayList<>(r.getCastingTimeOptionsResp().getCastingTimeOptionRespsList());
        if (r.getCastingTimeOptionsResp().hasCastingTimeOptionResp()) resps.add(r.getCastingTimeOptionsResp().getCastingTimeOptionResp());
        for (com.wizards.mtga.gre.CastingTimeOptionResp resp : resps) if (resp.getCtoId() == 1) return true;
        return false;
    }

    // ---- manual mana payment -----------------------------------------------------------------------------------

    /** Interactive payment (client full control / manual mana): the client taps sources one by one. */
    boolean askManaPayment(forge.game.mana.ManaCostBeingPaid toPay, SpellAbility sa, Player me, forge.game.player.PlayerController ctl) {
        // floating mana pays first, as Forge's own payment input does (with every source already tapped for floating
        // mana, Kozilek's Command X=2 with {G}{G}{C}{C} in the pool found no source to offer and the cast failed)
        if (!toPay.isPaid()) me.getManaPool().payManaCostFromPool(toPay, sa, false, sa.getPayingMana());
        // Phyrexian symbols no untapped source can make the color of: 2 life each (Forge's own input has the player
        // click themselves for that); the life is paid only once the whole cost is
        int phyLife = 0;
        while (true) {
            while (toPay.containsPhyrexianMana() && !phyrexianPayableWithMana(toPay, sa, me)
                    && me.canPayLife(phyLife + 2, false, sa) && toPay.payPhyrexian()) {
                phyLife += 2;
                sa.setSpendPhyrexianMana(true);
            }
            if (!toPay.isPaid()) me.getManaPool().payManaCostFromPool(toPay, sa, false, sa.getPayingMana());      // bonus mana (Wild Growth) floats after a tap
            if (toPay.isPaid()) break;
            byte canUse = 0;
            for (byte color : forge.card.mana.ManaAtom.MANATYPES) {
                if (toPay.isAnyPartPayableWith(color, me.getManaPool())) canUse |= color;
            }
            if (toPay.isAnyPartPayableWith((byte) forge.card.mana.ManaAtom.GENERIC, me.getManaPool())) canUse |= forge.card.mana.ManaAtom.GENERIC;

            // every usable mana ability of every source (Eldrazi Temple: {C} and the Eldrazi-only {C}{C}), keyed
            // "instance:abilityGrp" -- the reply names both
            Map<String, SpellAbility> sources = new LinkedHashMap<>();
            for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
                for (SpellAbility ma : c.getManaAbilities()) {
                    ma.setActivatingPlayer(me);
                    if (ma.canPlay(true) && (ma.isManaAbilityFor(sa, canUse) || bonusPays(ma, me, canUse))) sources.putIfAbsent(iid(c) + ":" + abilities.abilityId(ma, grp(c)), ma);
                }
            }
            if (sources.isEmpty()) return false;

            GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_PayCostsReq);
            int host = iid(sa.getHostCard());
            forge.card.mana.ManaCost unpaid = costOf(toPay);
            req.getPayCostsReqBuilder().addAllManaCost(manaRequirements(unpaid, host));
            for (SpellAbility ma : sources.values()) {
                Card src = ma.getHostCard();
                int srcIid = iid(src);
                Action.Builder ab = Action.newBuilder().setActionType(ActionType.ActionType_Activate_Mana).setGrpId(grp(src)).setInstanceId(srcIid);
                int abilityGrp = abilities.abilityId(ma, grp(src));
                if (abilityGrp != 0) ab.setAbilityGrpId(abilityGrp);
                addManaOptions(ab, ma, srcIid, abilityGrp);
                req.getPayCostsReqBuilder().getPaymentActionsBuilder().addActions(ab);
            }
            // the "Pay {W}" button (AutoTapActionsWorkflow): without it the client only highlights the lands, with no
            // prompt or button, and the game looks frozen until a land is clicked
            List<SpellAbility> autoTaps = new ArrayList<>();
            Map<SpellAbility, String> autoColors = new java.util.IdentityHashMap<>();
            // the solution must cover what is still unpaid (cost already reduced / part paid), not the printed cost
            com.wizards.mtga.gre.AutoTapSolution sol = ctl instanceof MtgaController && sa.getPayCosts() != null && sa.getPayCosts().hasManaCost()
                    ? autoTap(withManaCost(sa, unpaid, me), me, autoTaps, autoColors) : null;
            boolean autoPay = sol != null && !autoTaps.isEmpty() && lastAutoTapComplete && !lastAutoTapDevotion;
            if (autoPay) req.getPayCostsReqBuilder().getAutoTapActionsReqBuilder().addAutoTapSolutions(sol);
            System.out.println("[mtga] manual payment for " + sa.getHostCard() + ": unpaid " + toPay + " sources " + sources.keySet() + (autoPay ? " (auto-pay offered)" : ""));
            sendRequest(req);

            ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_PerformActionResp, ClientMessageType.ClientMessageType_CancelActionReq,
                    ClientMessageType.ClientMessageType_PerformAutoTapActionsResp));
            System.out.println("[mtga] client payment message " + r.getType() + " " + r.toString().replace("\n", " "));
            if (r.getType() == ClientMessageType.ClientMessageType_CancelActionReq) return false;
            boolean progressed = false;
            if (r.getType() == ClientMessageType.ClientMessageType_PerformAutoTapActionsResp) {
                // tap the offered solution in order, paying from the pool after each source, until the cost is paid
                if (autoPay) {
                    for (SpellAbility ma : autoTaps) {
                        if (toPay.isPaid()) break;
                        if (!((MtgaController) ctl).tapPreviewSource(ma, autoColors.get(ma))) continue;
                        me.getManaPool().payManaCostFromPool(toPay, sa, false, sa.getPayingMana());
                        progressed = true;
                    }
                }
                if (!progressed) System.out.println("[mtga] auto-pay tapped nothing");
                continue;
            }
            for (Action a : r.getPerformActionResp().getActionsList()) {
                SpellAbility chosen = sources.get(a.getInstanceId() + ":" + a.getAbilityGrpId());
                if (chosen == null) {      // reply without (or with another) ability id: that source's first ability
                    for (Map.Entry<String, SpellAbility> e : sources.entrySet()) {
                        if (e.getKey().startsWith(a.getInstanceId() + ":")) { chosen = e.getValue(); break; }
                    }
                }
                if (chosen == null) continue;
                applyManaChoice(chosen, a);
                if (forge.game.player.PlaySpellAbility.playSpellAbility(ctl, me, chosen)) {
                    me.getManaPool().payManaFromAbility(sa, toPay, chosen);
                    progressed = true;
                }
            }
            if (!progressed) System.out.println("[mtga] payment reply did not tap anything we offered");
        }
        if (phyLife > 0) me.payLife(phyLife, sa, false);
        sendDiff(true);
        return true;
    }

    /** Can an untapped mana source make the color of one of the unpaid Phyrexian symbols? */
    private static boolean phyrexianPayableWithMana(forge.game.mana.ManaCostBeingPaid toPay, SpellAbility sa, Player me) {
        for (forge.card.mana.ManaCostShard shard : toPay.getUnpaidShards()) {
            if (!shard.isPhyrexian()) continue;
            for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
                for (SpellAbility ma : c.getManaAbilities()) {
                    ma.setActivatingPlayer(me);
                    if (!ma.canPlay(true) || ma.getManaPart() == null) continue;
                    for (int i = 0; i < COLOR_CODES.length; i++) {
                        if ((shard.getColorMask() & COLOR_MASKS[i]) != 0 && canMake(ma, COLOR_CODES[i])) return true;
                    }
                }
            }
        }
        return false;
    }

    private static List<com.wizards.mtga.gre.ManaRequirement> manaRequirements(forge.card.mana.ManaCost mc, int objectId) {
        return manaRequirements(mc, objectId, false);
    }

    /** {@code phyrexianPips}: a Phyrexian pip as [color, Phyrexian] (the actions' cost and the Phyrexian selector's cost; the manual payment screen keeps the plain color). */
    private static List<com.wizards.mtga.gre.ManaRequirement> manaRequirements(forge.card.mana.ManaCost mc, int objectId, boolean phyrexianPips) {
        List<com.wizards.mtga.gre.ManaRequirement> out = new ArrayList<>();
        if (mc == null || mc.isNoCost()) return out;
        int generic = mc.getGenericCost();
        if (generic > 0) {
            out.add(com.wizards.mtga.gre.ManaRequirement.newBuilder()
                    .addColor(com.wizards.mtga.gre.ManaColor.ManaColor_Generic).setCount(generic).setObjectId(objectId).build());
        }
        Map<com.wizards.mtga.gre.ManaColor, Integer> counts = new java.util.EnumMap<>(com.wizards.mtga.gre.ManaColor.class);
        Map<com.wizards.mtga.gre.ManaColor, Integer> phyrexian = new java.util.EnumMap<>(com.wizards.mtga.gre.ManaColor.class);
        for (forge.card.mana.ManaCostShard shard : mc) {
            int mask = shard.getColorMask();
            com.wizards.mtga.gre.ManaColor c = (mask & forge.card.MagicColor.WHITE) != 0 ? com.wizards.mtga.gre.ManaColor.ManaColor_White
                    : (mask & forge.card.MagicColor.BLUE) != 0 ? com.wizards.mtga.gre.ManaColor.ManaColor_Blue
                    : (mask & forge.card.MagicColor.BLACK) != 0 ? com.wizards.mtga.gre.ManaColor.ManaColor_Black
                    : (mask & forge.card.MagicColor.RED) != 0 ? com.wizards.mtga.gre.ManaColor.ManaColor_Red
                    : (mask & forge.card.MagicColor.GREEN) != 0 ? com.wizards.mtga.gre.ManaColor.ManaColor_Green
                    : shard == forge.card.mana.ManaCostShard.COLORLESS ? com.wizards.mtga.gre.ManaColor.ManaColor_Colorless
                    : shard == forge.card.mana.ManaCostShard.X ? com.wizards.mtga.gre.ManaColor.ManaColor_X : null;
            if (c != null) (phyrexianPips && shard.isPhyrexian() ? phyrexian : counts).merge(c, 1, Integer::sum);
        }
        for (Map.Entry<com.wizards.mtga.gre.ManaColor, Integer> e : counts.entrySet()) {
            out.add(com.wizards.mtga.gre.ManaRequirement.newBuilder().addColor(e.getKey()).setCount(e.getValue()).setObjectId(objectId).build());
        }
        // a Phyrexian symbol is the color plus ManaColor_Phyrexian (the client draws {B/P} and offers life for it)
        for (Map.Entry<com.wizards.mtga.gre.ManaColor, Integer> e : phyrexian.entrySet()) {
            out.add(com.wizards.mtga.gre.ManaRequirement.newBuilder().addColor(e.getKey()).addColor(com.wizards.mtga.gre.ManaColor.ManaColor_Phyrexian)
                    .setCount(e.getValue()).setObjectId(objectId).build());
        }
        return out;
    }

    /** The spell with the Phyrexian pips the player pays with life taken out of its mana cost; {@code life} = 2 per such pip. */
    private record PhyrexianPlan(SpellAbility sa, int life) { }

    /**
     * Phyrexian mana: the client's own selector (CastingTimeOptionType_ManaType, one option per pip, the color or Phyrexian = 2 life)
     * decides each pip. Returns null when every pip is paid with mana (the default, or nothing to choose).
     */
    private PhyrexianPlan askPhyrexian(SpellAbility sa) {
        forge.card.mana.ManaCost mc = sa.getPayCosts().getTotalMana();
        if (mc == null || mc.isNoCost()) return null;
        Card host = sa.getHostCard();
        List<forge.card.mana.ManaCostShard> pips = new ArrayList<>();
        for (forge.card.mana.ManaCostShard shard : mc) if (shard.isPhyrexian()) pips.add(shard);
        if (pips.isEmpty()) return null;
        if (!human.canPayLife(2, false, sa)) return null;
        GREToClientMessage.Builder req = req(GREMessageType.GREMessageType_CastingTimeOptionsReq);
        List<com.wizards.mtga.gre.ManaRequirement> cost = manaRequirements(mc, iid(host), true);
        int cto = 0;
        for (forge.card.mana.ManaCostShard pip : pips) {
            com.wizards.mtga.gre.ManaColor color = com.wizards.mtga.gre.ManaColor.ManaColor_Colorless;
            for (int i = 0; i < COLOR_MASKS.length; i++) if ((pip.getColorMask() & COLOR_MASKS[i]) != 0) { color = COLOR_ENUMS[i]; break; }
            com.wizards.mtga.gre.CastingTimeOptionReq.Builder o = com.wizards.mtga.gre.CastingTimeOptionReq.newBuilder().setCtoId(++cto)
                    .setCastingTimeOptionType(com.wizards.mtga.gre.CastingTimeOptionType.CastingTimeOptionType_ManaType)
                    .setAffectorId(iid(host)).setAffectedId(iid(host)).setPlayerIdToPrompt(StateSync.HUMAN_SEAT).setGrpId(grp(host))
                    .setSelectManaTypeReq(com.wizards.mtga.gre.SelectManaTypeReq.newBuilder().addManaColors(color)
                            .addManaColors(com.wizards.mtga.gre.ManaColor.ManaColor_Phyrexian).setSourceId(iid(host)));
            if (cto == 1) o.addAllManaCost(cost);       // the client reads the cost from the first option
            req.getCastingTimeOptionsReqBuilder().addCastingTimeOptionReq(o);
        }
        System.out.println("[mtga] asking Phyrexian mana for " + host + ": " + pips);
        sendRequest(req);
        ClientToGREMessage r = await(m -> is(m, ClientMessageType.ClientMessageType_CastingTimeOptionsResp, ClientMessageType.ClientMessageType_CancelActionReq));
        System.out.println("[mtga] client Phyrexian choice " + r.toString().replace("\n", " "));
        if (r.getType() != ClientMessageType.ClientMessageType_CastingTimeOptionsResp) return null;
        List<com.wizards.mtga.gre.CastingTimeOptionResp> resps = new ArrayList<>(r.getCastingTimeOptionsResp().getCastingTimeOptionRespsList());
        if (r.getCastingTimeOptionsResp().hasCastingTimeOptionResp()) resps.add(r.getCastingTimeOptionsResp().getCastingTimeOptionResp());
        forge.game.mana.ManaCostBeingPaid reduced = new forge.game.mana.ManaCostBeingPaid(mc);
        int life = 0;
        for (com.wizards.mtga.gre.CastingTimeOptionResp resp : resps) {
            int i = resp.getCtoId() - 1;
            if (i < 0 || i >= pips.size() || resp.getSelectManaTypeResp().getManaColor() != com.wizards.mtga.gre.ManaColor.ManaColor_Phyrexian) continue;
            if (!human.canPayLife(life + 2, false, sa)) break;
            reduced.decreaseShard(pips.get(i), 1);
            life += 2;
        }
        if (life == 0) return null;
        SpellAbility copy = sa.copy();
        copy.setPayCosts(sa.getPayCosts().copyWithDefinedMana(reduced.toManaCost()));
        for (int i = 0; i < life; i += 2) copy.setSpendPhyrexianMana(true);
        return new PhyrexianPlan(copy, life);
    }

    private static final String[] COLOR_CODES = {"W", "U", "B", "R", "G"};
    private static final com.wizards.mtga.gre.ManaColor[] COLOR_ENUMS = {com.wizards.mtga.gre.ManaColor.ManaColor_White,
            com.wizards.mtga.gre.ManaColor.ManaColor_Blue, com.wizards.mtga.gre.ManaColor.ManaColor_Black,
            com.wizards.mtga.gre.ManaColor.ManaColor_Red, com.wizards.mtga.gre.ManaColor.ManaColor_Green};
    private static final int[] COLOR_MASKS = {forge.card.MagicColor.WHITE, forge.card.MagicColor.BLUE, forge.card.MagicColor.BLACK,
            forge.card.MagicColor.RED, forge.card.MagicColor.GREEN};

    /**
     * Which untapped sources would pay sa's mana cost (greedy: colored shards first, most constrained source first).
     * The client highlights a costed action as playable, and previews the taps on hover, only when this is present.
     */
    com.wizards.mtga.gre.AutoTapSolution autoTap(SpellAbility sa, Player me, List<SpellAbility> chosenSources) {
        return autoTap(sa, me, chosenSources, new java.util.IdentityHashMap<>());
    }

    com.wizards.mtga.gre.AutoTapSolution autoTap(SpellAbility sa, Player me, List<SpellAbility> chosenSources, Map<SpellAbility, String> colors) {
        lastAutoTapDevotion = false;
        com.wizards.mtga.gre.AutoTapSolution base = autoTapCore(sa, me, chosenSources, colors, java.util.Set.of(), 0, 0);
        boolean baseOk = lastAutoTapComplete;
        int baseTaps = base == null ? 0 : base.getAutoTapActionsCount();
        forge.card.mana.ManaCost cost = sa.getPayCosts() == null ? null : sa.getPayCosts().getTotalMana();
        if (cost == null || cost.isNoCost() || cost.getCMC() == 0) return base;
        boolean tapsHost = sa.getPayCosts().hasTapCost();
        // Nykthos, Shrine to Nyx: {2},{T}: add mana of one color equal to your devotion to it. Worth it when it pays the cost with fewer permanents
        // than tapping the lands normally (or pays what they cannot). The {2} comes from floating mana of lands tapped first.
        for (Card n : me.getCardsIn(ZoneType.Battlefield)) {
            if (n.isTapped() || (tapsHost && n == sa.getHostCard())) continue;
            SpellAbility dev = devotionAbility(n);
            if (dev == null) continue;
            int fee = dev.getPayCosts().getTotalMana().getCMC();
            List<Card> payers = new ArrayList<>();
            for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
                if (c == n || c.isTapped() || (tapsHost && c == sa.getHostCard()) || freeManaAbility(c, me, sa) == null) continue;
                payers.add(c);
            }
            if (payers.size() < fee) continue;
            payers.sort(java.util.Comparator.<Card>comparingInt(c -> neededColor(c, cost, me, sa) ? 1 : 0)
                    .thenComparingInt(c -> colorCount(java.util.List.of(freeManaAbility(c, me, sa)))));
            List<Card> paying = new ArrayList<>(payers.subList(0, fee));
            java.util.Set<Card> excluded = new java.util.HashSet<>(paying);
            excluded.add(n);
            for (int i = 0; i < 5; i++) {
                int d = StateSync.devotionTo(me, (byte) COLOR_MASKS[i]);
                if (d < 1) continue;
                List<SpellAbility> chosen2 = new ArrayList<>();
                Map<SpellAbility, String> colors2 = new java.util.IdentityHashMap<>();
                com.wizards.mtga.gre.AutoTapSolution alt = autoTapCore(sa, me, chosen2, colors2, excluded, COLOR_MASKS[i], d);
                if (!lastAutoTapComplete) continue;
                int total = (alt == null ? 0 : alt.getAutoTapActionsCount()) + fee + 1;
                if (baseOk && total >= baseTaps) continue;
                com.wizards.mtga.gre.AutoTapSolution.Builder out = com.wizards.mtga.gre.AutoTapSolution.newBuilder();
                chosenSources.clear();
                colors.clear();
                for (Card c : paying) {
                    SpellAbility ma = freeManaAbility(c, me, sa);
                    out.addAutoTapActions(tapAction(c, ma, com.wizards.mtga.gre.ManaColor.ManaColor_Generic));
                    chosenSources.add(ma);
                }
                com.wizards.mtga.gre.AutoTapAction.Builder da = tapAction(n, dev, COLOR_ENUMS[i]).toBuilder();
                da.getManaPaymentOptionBuilder().getManaBuilder(0).setCount(d);
                out.addAutoTapActions(da);
                chosenSources.add(dev);
                colors.put(dev, COLOR_CODES[i]);
                if (alt != null) out.addAllAutoTapActions(alt.getAutoTapActionsList());
                chosenSources.addAll(chosen2);
                colors.putAll(colors2);
                lastAutoTapDevotion = true;
                System.out.println("[mtga] autotap for " + sa + " uses " + n + " for " + d + " " + COLOR_CODES[i] + " with " + paying);
                return out.build();
            }
        }
        return base;
    }

    private boolean lastAutoTapComplete, lastAutoTapDevotion;

    private static boolean hasDevotionSource(Player me) {
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) if (!c.isTapped() && devotionAbility(c) != null) return true;
        return false;
    }

    /** The devotion mana ability of a permanent like Nykthos ({N},{T}: choose a color, add mana equal to your devotion to it), else null. */
    private static SpellAbility devotionAbility(Card c) {
        for (SpellAbility s : c.getSpellAbilities()) {
            if (s.getApi() != forge.game.ability.ApiType.ChooseColor || s.getPayCosts() == null || !s.getPayCosts().hasTapCost()) continue;
            forge.card.mana.ManaCost m = s.getPayCosts().getTotalMana();
            if (m == null || m.getCMC() != m.getGenericCost() || m.getCMC() == 0) continue;
            SpellAbility sub = s.getSubAbility();
            if (sub == null || sub.getApi() != forge.game.ability.ApiType.Mana || !"Chosen".equals(sub.getParam("Produced"))) continue;
            String amount = sub.getParam("Amount");
            String x = amount == null ? null : c.getSVar(amount);
            if (x != null && x.startsWith("Count$Devotion")) return s;
        }
        return null;
    }

    /** A mana ability of the card that costs nothing and adds mana now (what the normal autotap taps), else null. */
    private SpellAbility freeManaAbility(Card c, Player me, SpellAbility sa) {
        for (SpellAbility ma : c.getManaAbilities()) {
            ma.setActivatingPlayer(me);
            boolean allowed = ma.getManaPart() == null || ma.getManaPart().meetsManaRestrictions(sa);
            if (allowed && ma.canPlay() && producesMana(ma) && (ma.getPayCosts() == null || ma.getPayCosts().getTotalMana().getCMC() == 0)) return ma;
        }
        return null;
    }

    /** Whether the card makes a color the cost asks for (it should stay out of the generic fee). */
    private boolean neededColor(Card c, forge.card.mana.ManaCost cost, Player me, SpellAbility sa) {
        SpellAbility ma = freeManaAbility(c, me, sa);
        if (ma == null || ma.getManaPart() == null) return false;
        for (forge.card.mana.ManaCostShard shard : cost) {
            for (int i = 0; i < 5; i++) {
                if ((shard.getColorMask() & COLOR_MASKS[i]) != 0 && canMake(ma, COLOR_CODES[i])) return true;
            }
        }
        return false;
    }

    /**
     * The greedy solution. {@code excluded} permanents are not used as sources; {@code creditAmount} mana of {@code creditMask}'s color is
     * assumed to be available already (Nykthos' devotion mana): it pays shards of that color first, then generic.
     */
    private com.wizards.mtga.gre.AutoTapSolution autoTapCore(SpellAbility sa, Player me, List<SpellAbility> chosenSources, Map<SpellAbility, String> colors,
                                                           java.util.Set<Card> excluded, int creditMask, int creditAmount) {
        lastAutoTapComplete = false;
        forge.card.mana.ManaCost cost = sa.getPayCosts() == null ? null : sa.getPayCosts().getTotalMana();
        if (cost == null || cost.isNoCost() || cost.getCMC() == 0) return null;
        // "you may spend mana as though it were mana of any type/color to cast it" (Xanathar, Gonti, Hostage Taker): every pip is generic
        forge.game.staticability.StaticAbility mayPlay = sa.getMayPlay();
        if (mayPlay != null && (mayPlay.hasParam("MayPlayIgnoreType") || mayPlay.hasParam("MayPlayIgnoreColor")) && cost.getGenericCost() < cost.getCMC()) {
            StringBuilder anyType = new StringBuilder(String.valueOf(cost.getCMC()));
            for (int i = 0; i < cost.countX(); i++) anyType.append(" X");
            cost = new forge.card.mana.ManaCost(new forge.card.mana.ManaCostParser(anyType.toString()));
        }
        boolean tapsHost = sa.getPayCosts().hasTapCost();
        Map<Card, List<SpellAbility>> sources = new LinkedHashMap<>();      // untapped source -> its free mana abilities
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            if (c.isTapped() || (tapsHost && c == sa.getHostCard()) || excluded.contains(c)) continue;
            for (SpellAbility ma : c.getManaAbilities()) {
                ma.setActivatingPlayer(me);
                // restricted mana (Eldrazi Temple's {C}{C}: colorless Eldrazi only) is only a source for what it may pay
                boolean allowed = ma.getManaPart() == null || ma.getManaPart().meetsManaRestrictions(sa);
                if (allowed && ma.canPlay() && producesMana(ma) && (ma.getPayCosts() == null || ma.getPayCosts().getTotalMana().getCMC() == 0)) {
                    sources.computeIfAbsent(c, k -> new ArrayList<>()).add(ma);
                }
            }
        }
        List<Card> free = new ArrayList<>(sources.keySet());
        List<com.wizards.mtga.gre.AutoTapAction> taps = new ArrayList<>();
        List<forge.card.mana.ManaCostShard> colored = new ArrayList<>();
        int colorless = 0;      // {C}: only colorless mana pays it
        for (forge.card.mana.ManaCostShard shard : cost) {
            if (shard.getColorMask() != 0) colored.add(shard);
            else if (shard == forge.card.mana.ManaCostShard.COLORLESS) colorless++;
        }
        List<StateSync.PoolMana> pool = new ArrayList<>();
        for (StateSync.PoolMana pm : sync.pool(me)) if (pm.mana().meetsManaRestrictions(sa)) pool.add(pm);
        int generic = cost.getGenericCost();
        int credit = creditAmount;
        for (java.util.Iterator<forge.card.mana.ManaCostShard> it = colored.iterator(); credit > 0 && it.hasNext(); ) {
            if ((it.next().getColorMask() & creditMask) == 0) continue;
            it.remove();
            credit--;
        }
        generic = Math.max(0, generic - credit);
        for (java.util.Iterator<forge.card.mana.ManaCostShard> it = colored.iterator(); it.hasNext(); ) {      // floating mana pays first
            forge.card.mana.ManaCostShard shard = it.next();
            for (StateSync.PoolMana pm : pool) {
                if ((shard.getColorMask() & pm.mana().getColor()) == 0) continue;
                taps.add(com.wizards.mtga.gre.AutoTapAction.newBuilder().setManaId(pm.id()).build());
                pool.remove(pm);
                it.remove();
                break;
            }
        }
        for (java.util.Iterator<StateSync.PoolMana> it = pool.iterator(); colorless > 0 && it.hasNext(); ) {
            StateSync.PoolMana pm = it.next();
            if (!pm.mana().isColorless()) continue;
            taps.add(com.wizards.mtga.gre.AutoTapAction.newBuilder().setManaId(pm.id()).build());
            it.remove();
            colorless--;
        }
        while (generic > 0 && !pool.isEmpty()) {
            taps.add(com.wizards.mtga.gre.AutoTapAction.newBuilder().setManaId(pool.remove(0).id()).build());
            generic--;
        }
        int missing = 0;
        // mana a tapped source adds beyond what was asked of it (an enchanted land's extra {G} / chosen color): it floats and pays later pips
        List<String> floating = new ArrayList<>();
        for (forge.card.mana.ManaCostShard shard : colored) {
            boolean fromFloating = false;
            for (java.util.Iterator<String> it = floating.iterator(); it.hasNext(); ) {
                String unit = it.next();
                if (matches(unit, colorCodes(shard.getColorMask()))) { it.remove(); fromFloating = true; break; }
            }
            if (fromFloating) continue;
            Card best = null;
            SpellAbility bestMa = null;
            int bestColors = 99, bestColor = -1;
            for (Card c : free) {
                int n = colorCount(sources.get(c));
                if (n >= bestColors) continue;
                for (SpellAbility ma : sources.get(c)) {
                    int pick = -1;
                    for (int i = 0; i < 5 && pick < 0; i++) {
                        if ((shard.getColorMask() & COLOR_MASKS[i]) != 0 && canMake(ma, me, COLOR_CODES[i])) pick = i;
                    }
                    if (pick >= 0) { best = c; bestMa = ma; bestColors = n; bestColor = pick; break; }
                }
            }
            if (best == null) { missing++; continue; }      // Forge says it is affordable (pool mana, odd sources): keep a partial preview
            free.remove(best);
            taps.add(tapAction(best, bestMa, COLOR_ENUMS[bestColor]));
            chosenSources.add(bestMa);
            boolean ownColor = canMake(bestMa, COLOR_CODES[bestColor]);
            if (ownColor) colors.put(bestMa, COLOR_CODES[bestColor]);      // a color only a bonus trigger makes is not the ability's to choose
            // what else the tap adds floats: the ability's other units, and the bonus ones
            List<String> units = new ArrayList<>();
            for (int k = Math.max(1, bestMa.amountOfManaGenerated(false)); k > 0; k--) units.add(ownColor ? COLOR_CODES[bestColor] : ownCodes(bestMa));
            units.addAll(bonusMana(bestMa, me));
            for (java.util.Iterator<String> it = units.iterator(); it.hasNext(); ) {
                if (it.next().contains(COLOR_CODES[bestColor])) { it.remove(); break; }
            }
            floating.addAll(units);
        }
        for (java.util.Iterator<String> it = floating.iterator(); colorless > 0 && it.hasNext(); ) {
            if (!it.next().equals("C")) continue;
            it.remove();
            colorless--;
        }
        while (generic > 0 && !floating.isEmpty()) {
            floating.remove(0);
            generic--;
        }
        free.sort(java.util.Comparator.comparingInt(c -> colorCount(sources.get(c))));      // spend the least flexible sources first
        while (colorless > 0) {      // {C} shards: the source making the most colorless mana (Eldrazi Temple {C}{C} pays two)
            Card pick = null;
            SpellAbility pickMa = null;
            int pickAmount = 0;
            for (Card c : free) {
                for (SpellAbility ma : sources.get(c)) {
                    int amount = ma.getManaPart() != null && canMake(ma, "C") ? Math.max(1, ma.amountOfManaGenerated(false)) : 0;
                    if (amount > pickAmount) { pick = c; pickMa = ma; pickAmount = amount; }
                }
            }
            if (pick == null) break;      // partial preview, as for colored shards
            free.remove(pick);
            taps.add(tapAction(pick, pickMa, com.wizards.mtga.gre.ManaColor.ManaColor_Colorless));
            chosenSources.add(pickMa);
            if (pickAmount > colorless) generic = Math.max(0, generic - (pickAmount - colorless));      // the rest pays generic
            colorless -= pickAmount;
        }
        while (generic > 0) {      // generic: each source's biggest ability (Eldrazi Temple {C}{C} pays two of a {7})
            Card pick = null;
            SpellAbility pickMa = null;
            int pickAmount = 0;
            for (Card c : free) {
                for (SpellAbility ma : sources.get(c)) {
                    int amount = manaUnits(ma, me);
                    // the biggest that still fits, else the smallest overpay; ties keep the least flexible source
                    boolean better = pick == null || (amount <= generic
                            ? pickAmount > generic || amount > pickAmount
                            : pickAmount > generic && amount < pickAmount);
                    if (better) { pick = c; pickMa = ma; pickAmount = amount; }
                }
            }
            if (pick == null) break;
            free.remove(pick);
            taps.add(tapAction(pick, pickMa, com.wizards.mtga.gre.ManaColor.ManaColor_Generic));
            chosenSources.add(pickMa);
            generic -= pickAmount;
        }
        // a preview that does not cover the cost is only shown: pre-tapping it left Forge's payer with nothing
        // untapped (Sire of Seven Deaths tapped 4 for {7} and was not cast), so Forge picks the sources itself
        if (missing > 0 || colorless > 0 || generic > 0) chosenSources.clear();
        else lastAutoTapComplete = true;
        if (taps.isEmpty()) return null;
        return com.wizards.mtga.gre.AutoTapSolution.newBuilder().addAllAutoTapActions(taps).build();
    }

    /**
     * Mana a source adds on top of its own ability through TapsForMana triggers (Wild Growth: an extra {G}; Utopia Sprawl: one mana of the
     * chosen color; Overgrowth, Fertile Ground...). Forge adds it to the pool when the source is tapped, but it is not part of the land's own
     * mana ability, so neither Forge's affordability check nor our source picking saw it. One entry per unit: the codes it may be (W U B R G C).
     */
    private static List<String> bonusMana(SpellAbility ma, Player me) {
        List<String> out = new ArrayList<>();
        if (ma.getManaPart() == null || me.getGame() == null) return out;
        try {
            Map<forge.game.ability.AbilityKey, Object> run = forge.game.ability.AbilityKey.mapFromCard(ma.getHostCard());
            run.put(forge.game.ability.AbilityKey.Activator, me);
            run.put(forge.game.ability.AbilityKey.AbilityMana, ma);
            run.put(forge.game.ability.AbilityKey.Produced, forge.game.GameActionUtil.generatedTotalMana(ma));
            for (forge.game.trigger.Trigger tr : me.getGame().getTriggerHandler().getActiveTrigger(forge.game.trigger.TriggerType.TapsForMana, run)) {
                SpellAbility t = tr.ensureAbility();
                if (t == null || t.getApi() != forge.game.ability.ApiType.Mana) continue;
                String produced = t.getParam("Produced");
                if (produced == null) continue;
                if (produced.equals("Chosen")) {
                    Card h = t.getHostCard();
                    if (!h.hasChosenColor()) continue;
                    produced = forge.card.MagicColor.toShortString(h.getChosenColor());
                }
                int amount = forge.game.ability.AbilityUtils.calculateAmount(t.getHostCard(), t.getParamOrDefault("Amount", "1"), t);
                for (String code : produced.split(" ")) {
                    String units = code.equals("Any") ? "WUBRG" : code.matches("[WUBRGC]") ? code : null;      // Combo / special mana: not predicted
                    if (units != null) for (int k = 0; k < amount; k++) out.add(units);
                }
            }
        } catch (RuntimeException e) {
            out.clear();
        }
        return out;
    }

    /** Can the source make this color (W U B R G C) with its own ability or through a bonus trigger? */
    private static boolean canMake(SpellAbility ma, Player me, String code) {
        if (ma.getManaPart() != null && canMake(ma, code)) return true;
        for (String unit : bonusMana(ma, me)) if (unit.contains(code)) return true;
        return false;
    }

    /** The codes (W U B R G C) the ability itself can make. */
    private static String ownCodes(SpellAbility ma) {
        StringBuilder b = new StringBuilder();
        for (String code : new String[] {"W", "U", "B", "R", "G", "C"}) if (canMake(ma, code)) b.append(code);
        return b.toString();
    }

    /** The codes (W U B R G) of the colors in a shard's color mask. */
    private static String colorCodes(int mask) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < COLOR_CODES.length; i++) if ((mask & COLOR_MASKS[i]) != 0) b.append(COLOR_CODES[i]);
        return b.toString();
    }

    /** Mana units tapping the source adds: its own ability's amount plus the bonus ones. */
    private static int manaUnits(SpellAbility ma, Player me) {
        return Math.max(1, ma.amountOfManaGenerated(false)) + bonusMana(ma, me).size();
    }

    /** Does the source's bonus mana (see bonusMana) make a color in the mask? */
    private static boolean bonusPays(SpellAbility ma, Player me, byte mask) {
        for (String unit : bonusMana(ma, me)) {
            for (int i = 0; i < COLOR_CODES.length; i++) if (unit.contains(COLOR_CODES[i]) && (mask & COLOR_MASKS[i]) != 0) return true;
            if (unit.contains("C") && (mask & forge.card.mana.ManaAtom.COLORLESS) != 0) return true;
        }
        return false;
    }

    /**
     * Fallback when Forge's check says no: sources that add bonus mana (an enchanted land) can pay colors their own ability cannot, which Forge's
     * source matching does not consider. Tries every way to pay the colored pips with single units of the free sources, then the generic rest.
     */
    private static boolean affordableWithBonusMana(SpellAbility sa, Player me) {
        if (sa.getPayCosts() == null) return false;
        forge.card.mana.ManaCost cost = sa.getPayCosts().getTotalMana();
        if (cost == null || cost.isNoCost() || cost.countX() > 0) return false;
        List<String> pips = new ArrayList<>();      // each: the codes that may pay it
        for (forge.card.mana.ManaCostShard shard : cost) {
            if (shard.isPhyrexian() || shard.isOr2Generic()) return false;      // not modelled
            if (shard == forge.card.mana.ManaCostShard.COLORLESS) { pips.add("C"); continue; }
            if (shard.getColorMask() == 0) continue;
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < COLOR_CODES.length; i++) if ((shard.getColorMask() & COLOR_MASKS[i]) != 0) b.append(COLOR_CODES[i]);
            pips.add(b.toString());
        }
        boolean tapsHost = sa.getPayCosts().hasTapCost();
        List<List<String>> sources = new ArrayList<>();      // per source: its units, each the codes it may be
        boolean anyBonus = false;
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            if (c.isTapped() || (tapsHost && c == sa.getHostCard())) continue;
            for (SpellAbility ma : c.getManaAbilities()) {
                ma.setActivatingPlayer(me);
                boolean allowed = ma.getManaPart() == null || ma.getManaPart().meetsManaRestrictions(sa);
                if (!allowed || !ma.canPlay() || !producesMana(ma) || (ma.getPayCosts() != null && ma.getPayCosts().getTotalMana().getCMC() > 0)) continue;
                StringBuilder own = new StringBuilder();
                for (String code : new String[] {"W", "U", "B", "R", "G", "C"}) if (canMake(ma, code)) own.append(code);
                List<String> units = new ArrayList<>();
                for (int k = Math.max(1, ma.amountOfManaGenerated(false)); k > 0; k--) units.add(own.toString());
                List<String> bonus = bonusMana(ma, me);
                anyBonus |= !bonus.isEmpty();
                units.addAll(bonus);
                sources.add(units);
                break;      // one ability per source is tapped
            }
        }
        for (forge.game.mana.Mana m : me.getManaPool()) {
            if (m.meetsManaRestrictions(sa)) sources.add(new ArrayList<>(List.of(m.isColorless() ? "C" : forge.card.MagicColor.toShortString(m.getColor()))));
        }
        if (!anyBonus || sources.size() > 18) return false;
        boolean[][] used = new boolean[sources.size()][];
        for (int i = 0; i < used.length; i++) used[i] = new boolean[sources.get(i).size()];
        return payPips(pips, 0, sources, new boolean[sources.size()], used, cost.getGenericCost());
    }

    /** Assign pip i.. to unused units of sources (tapping a source makes all its units available), then check the generic rest. */
    private static boolean payPips(List<String> pips, int i, List<List<String>> sources, boolean[] tapped, boolean[][] used, int generic) {
        if (i == pips.size()) {
            int free = 0;
            for (int s = 0; s < sources.size(); s++) {
                int n = sources.get(s).size();
                if (tapped[s]) { for (int u = 0; u < n; u++) if (!used[s][u]) free++; } else free += n;
            }
            return free >= generic;
        }
        for (int s = 0; s < sources.size(); s++) {
            for (int u = 0; u < sources.get(s).size(); u++) {
                if (used[s][u] || !matches(sources.get(s).get(u), pips.get(i))) continue;
                boolean was = tapped[s];
                tapped[s] = true;
                used[s][u] = true;
                if (payPips(pips, i + 1, sources, tapped, used, generic)) return true;
                used[s][u] = false;
                tapped[s] = was;
            }
        }
        return false;
    }

    private static boolean matches(String unit, String pip) {
        for (char ch : pip.toCharArray()) if (unit.indexOf(ch) >= 0) return true;
        return false;
    }

    /** Whether a mana ability would add any mana now (Command Tower without a commander adds none). */
    /**
     * Can this mana ability make the mana type? Forge's AbilityManaPart.canProduce reads the printed "Produced" list, which a
     * reflected ability (Reflecting Pool, Exotic Orchard, Fellwar Stone) does not have: it makes what the lands in play could.
     */
    private static boolean canMake(SpellAbility ma, String code) {
        forge.game.spellability.AbilityManaPart mp = ma.getManaPart();
        if (mp == null) return false;
        if (ma.getApi() == forge.game.ability.ApiType.ManaReflected) {
            for (String c : forge.game.card.CardUtil.getReflectableManaColors(ma)) {
                String t = c.length() == 1 ? c.toUpperCase() : "colorless".equalsIgnoreCase(c) ? "C" : forge.card.MagicColor.toShortString(c);
                if (t.equals(code)) return true;
            }
            return false;
        }
        return mp.canProduce(code, ma);
    }

    private static boolean producesMana(SpellAbility ma) {
        if (ma.getManaPart() == null) return true;
        for (String code : new String[] {"W", "U", "B", "R", "G", "C"}) if (canMake(ma, code)) return true;
        return false;
    }

    /** Number of colors a source can make with any of its mana abilities. */
    private static int colorCount(List<SpellAbility> mas) {
        int n = 0;
        for (String code : COLOR_CODES) {
            for (SpellAbility ma : mas) if (canMake(ma, code)) { n++; break; }
        }
        return n;
    }

    private com.wizards.mtga.gre.AutoTapAction tapAction(Card c, SpellAbility ma, com.wizards.mtga.gre.ManaColor color) {
        com.wizards.mtga.gre.AutoTapAction.Builder a = com.wizards.mtga.gre.AutoTapAction.newBuilder().setInstanceId(iid(c));
        int abilityGrp = abilities.abilityId(ma, grp(c));
        if (abilityGrp != 0) a.setAbilityGrpId(abilityGrp);
        a.getManaPaymentOptionBuilder().addMana(com.wizards.mtga.gre.ManaInfo.newBuilder().setColor(color).setSrcInstanceId(iid(c)).setAbilityGrpId(abilityGrp));
        return a.build();
    }

    /** False if the ability (or a sub-ability) needs a target and none is legal: casting it could only fail. */
    private static boolean hasLegalTargets(SpellAbility sa) {
        try {
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                forge.game.spellability.TargetRestrictions t = s.getTargetRestrictions();
                if (t != null && t.getMinTargets(s.getHostCard(), s) > 0 && !t.hasCandidates(s)) return false;
            }
        } catch (RuntimeException e) {
            return true;      // unusual targeting: let Forge decide when it is cast
        }
        return true;
    }

    /**
     * "Spells you cast have affinity for artifacts" (Sami, Mycosynth Golem...) only applies once the spell is on the stack
     * (AffectedZone$ Stack + wasCastByYou), so a spell still in hand is evaluated at its full cost: unaffordable, and the
     * client is shown the printed cost. Returns sa itself, or a copy whose generic mana is reduced by such a grant.
     */
    private static SpellAbility withGrantedAffinity(SpellAbility sa, Player me) {
        try {
            Card host = sa.getHostCard();
            if (!sa.isSpell() || host == null || !host.isInZone(ZoneType.Hand) || sa.getPayCosts() == null || !sa.getPayCosts().hasManaCost()) return sa;
            int reduce = 0;
            for (Card src : me.getCardsIn(List.of(ZoneType.Battlefield, ZoneType.Command))) {
                for (forge.game.staticability.StaticAbility st : src.getStaticAbilities()) {
                    String add = st.getParam("AddKeyword");
                    String zone = st.getParam("AffectedZone");
                    String affected = st.getParam("Affected");
                    if (add == null || affected == null || zone == null || !zone.contains("Stack") || !add.startsWith("Affinity:")) continue;
                    if (!"Continuous".equals(st.getParam("Mode")) || !st.checkConditions()) continue;
                    String valid = affected.replace("+wasCastByYou", "").replace(".wasCastByYou", "").replace("wasCastByYou", "Card");
                    if (!host.isValid(valid, src.getController(), src, sa)) continue;
                    String type = add.substring("Affinity:".length());
                    reduce += forge.game.card.CardLists.getValidCards(me.getCardsIn(ZoneType.Battlefield), type, me, host, sa).size();
                }
            }
            if (reduce == 0) return sa;
            forge.card.mana.ManaCost orig = sa.getPayCosts().getTotalMana();
            // rebuilt from the serialized cost: ManaCostBeingPaid.toManaCost() loses the generic part
            String ser = forge.card.mana.ManaCost.serialize(orig);
            int cut = 0;
            while (cut < ser.length() && Character.isDigit(ser.charAt(cut))) cut++;
            forge.card.mana.ManaCost reduced = forge.card.mana.ManaCost.deserialize(Math.max(0, orig.getGenericCost() - reduce) + ser.substring(cut));
            System.out.println("[mtga] granted affinity for " + host + ": -" + reduce + " from " + orig + " to " + reduced);
            SpellAbility copy = sa.copy();
            copy.setPayCosts(sa.getPayCosts().copyWithDefinedMana(reduced));
            copy.setActivatingPlayer(me);
            return copy;
        } catch (RuntimeException e) {
            return sa;
        }
    }

    /** A mana cost kept as is, generic part included (ManaCostBeingPaid.toManaCost() is not trusted with it). */
    private static forge.card.mana.ManaCost costOf(forge.game.mana.ManaCostBeingPaid p) {
        StringBuilder b = new StringBuilder().append(p.getUnpaidShards(forge.card.mana.ManaCostShard.GENERIC));
        for (forge.card.mana.ManaCostShard s : p.getUnpaidShards()) if (s != forge.card.mana.ManaCostShard.GENERIC) b.append((char) 6).append(s.name());      // ManaCost.serialize's delimiter
        return forge.card.mana.ManaCost.deserialize(b.toString());
    }

    /** sa with its mana cost replaced (tap and other cost parts kept). */
    private static SpellAbility withManaCost(SpellAbility sa, forge.card.mana.ManaCost mc, Player me) {
        SpellAbility copy = sa.copy();
        copy.setPayCosts(sa.getPayCosts().copyWithDefinedMana(mc));
        copy.setActivatingPlayer(me);
        return copy;
    }

    /**
     * The spell as it will really be paid: printed cost with granted affinity and Forge's static cost reductions (Goblin
     * Anarchomancer, Thronscape Familiar, Ruby Medallion...) applied. The auto-tap preview and the "Pay" button used the printed
     * cost, so they tapped lands for mana the reduced cost never asked for, and the extra mana floated.
     */
    static SpellAbility withPreviewCost(SpellAbility sa, Player me) {
        Card host = sa.getHostCard();
        if (!sa.isSpell() || !host.isCommander() || !host.isInZone(ZoneType.Command) || sa.getPayCosts() == null)
            return withReducedCost(sa, me);
        // Forge charges tax against castFrom. In a preview there is no cast yet, so use the current origin only while computing the cost.
        var previous = host.getCastFrom();
        try {
            host.setCastFrom(host.getZone());
            SpellAbility preview = sa.copy();
            preview.setActivatingPlayer(me);
            preview.setPayCosts(forge.game.cost.CostAdjustment.adjust(sa.getPayCosts(), preview, false));
            return withReducedCost(preview, me);
        } finally {
            host.setCastFrom(previous);
        }
    }

    private static SpellAbility withReducedCost(SpellAbility sa, Player me) {
        sa = withGrantedAffinity(sa, me);
        try {
            Card host = sa.getHostCard();
            if (host == null || sa.isTrigger() || sa.getPayCosts() == null || !sa.getPayCosts().hasManaCost()) return sa;
            // these adjustments ask the player (delve / convoke / improvise choices): not for a mere preview
            if (host.hasKeyword(forge.game.keyword.Keyword.DELVE) || host.hasKeyword(forge.game.keyword.Keyword.CONVOKE)
                    || host.hasKeyword(forge.game.keyword.Keyword.IMPROVISE) || host.hasKeyword(forge.game.keyword.Keyword.ASSIST)
                    || sa.isOffering() || sa.isEmerge()) return sa;
            forge.card.mana.ManaCost orig = sa.getPayCosts().getTotalMana();
            if (orig == null || orig.isNoCost()) return sa;
            sa.setActivatingPlayer(me);
            forge.game.mana.ManaCostBeingPaid p = new forge.game.mana.ManaCostBeingPaid(orig);
            forge.game.cost.CostAdjustment.adjust(p, sa, me, new forge.game.card.CardCollection(), true, false);
            forge.card.mana.ManaCost reduced = costOf(p);
            if (reduced.getCMC() == orig.getCMC()) return sa;      // unchanged (the shard order of a rebuilt cost may differ)
            System.out.println("[mtga] cost reduction for " + host + ": " + orig + " to " + reduced);
            return withManaCost(sa, reduced, me);
        } catch (RuntimeException e) {
            System.out.println("[mtga] cost reduction preview failed for " + sa + ": " + e);
            return sa;
        }
    }

    private static boolean affordable(SpellAbility sa, Player me) {
        sa = withGrantedAffinity(sa, me);
        try {
            sa.setActivatingPlayer(me);
            return forge.ai.ComputerUtilMana.canPayManaCost(sa, me, 0, false) || affordableWithLife(sa, me) || affordableWithBonusMana(sa, me);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** Phyrexian pips can be paid with 2 life each: is the rest of the cost payable once as many as the life total allows are taken out? */
    private static boolean affordableWithLife(SpellAbility sa, Player me) {
        if (sa.getPayCosts() == null) return false;
        forge.card.mana.ManaCost mc = sa.getPayCosts().getTotalMana();
        if (mc == null || mc.isNoCost()) return false;
        List<forge.card.mana.ManaCostShard> pips = new ArrayList<>();
        for (forge.card.mana.ManaCostShard shard : mc) if (shard.isPhyrexian()) pips.add(shard);
        int n = 0;
        while (n < pips.size() && me.canPayLife(2 * (n + 1), false, sa)) n++;
        if (n == 0) return false;
        forge.game.mana.ManaCostBeingPaid reduced = new forge.game.mana.ManaCostBeingPaid(mc);
        for (int i = 0; i < n; i++) reduced.decreaseShard(pips.get(i), 1);
        SpellAbility copy = sa.copy();
        copy.setPayCosts(sa.getPayCosts().copyWithDefinedMana(reduced.toManaCost()));
        copy.setActivatingPlayer(me);
        return forge.ai.ComputerUtilMana.canPayManaCost(copy, me, 0, false);
    }

    private static final String[] MANA_CODES = {"W", "U", "B", "R", "G"};
    private static final com.wizards.mtga.gre.ManaColor[] MANA_COLORS = {com.wizards.mtga.gre.ManaColor.ManaColor_White,
            com.wizards.mtga.gre.ManaColor.ManaColor_Blue, com.wizards.mtga.gre.ManaColor.ManaColor_Black,
            com.wizards.mtga.gre.ManaColor.ManaColor_Red, com.wizards.mtga.gre.ManaColor.ManaColor_Green};

    /**
     * A mana ability that makes one of several colors ("Add {U} or {R}", Forge Produced$ Combo / Any): one
     * ManaPaymentOption per color, each mana marked Predictive, so the client shows its color wheel when tapped by hand
     * (ActionsAvailableWorkflowUtils_ColorPicker). The reply carries only the chosen option.
     */
    private static void addManaOptions(Action.Builder ab, SpellAbility ma, int iid, int abilityGrp) {
        forge.game.spellability.AbilityManaPart mp = ma.getManaPart();
        if (mp == null) return;
        List<Integer> colors = new ArrayList<>();
        for (int i = 0; i < MANA_CODES.length; i++) if (canMake(ma, MANA_CODES[i])) colors.add(i);
        if (colors.size() < 2) return;
        int idx = 0;
        for (int i : colors) {
            ab.addManaPaymentOptions(com.wizards.mtga.gre.ManaPaymentOption.newBuilder().setOptionIndex(idx++)
                    .addMana(com.wizards.mtga.gre.ManaInfo.newBuilder().setColor(MANA_COLORS[i]).setSrcInstanceId(iid)
                            .setAbilityGrpId(abilityGrp).setCount(1)
                            .addSpecs(com.wizards.mtga.gre.ManaInfo.Spec.newBuilder().setType(com.wizards.mtga.gre.ManaSpecType.ManaSpecType_Predictive))));
        }
    }

    /** The color the player picked on the client's wheel becomes Forge's express choice for this activation. */
    private static void applyManaChoice(SpellAbility ma, Action a) {
        forge.game.spellability.AbilityManaPart mp = ma.getManaPart();
        if (mp == null) return;
        mp.clearExpressChoice();
        if (a.getManaPaymentOptionsCount() != 1 || a.getManaPaymentOptions(0).getManaCount() == 0) return;
        com.wizards.mtga.gre.ManaColor chosen = a.getManaPaymentOptions(0).getMana(0).getColor();
        for (int i = 0; i < MANA_COLORS.length; i++) {
            if (MANA_COLORS[i] == chosen && canMake(ma, MANA_CODES[i])) {
                mp.setExpressChoice(MANA_CODES[i]);
                System.out.println("[mtga] mana color chosen: " + MANA_CODES[i] + " from " + ma.getHostCard());
            }
        }
    }

    private static void addManaCost(Action.Builder ab, SpellAbility sa, int objectId) {
        if (sa.getPayCosts() == null) return;
        // a Phyrexian pip is [color, Phyrexian]: with no auto-tap solution the client still lets a cost made only of such pips be cast
        // (ActionExtensions.CanAffordToCast), which is how {U/P} is castable for 2 life with no blue source
        ab.addAllManaCost(manaRequirements(sa.getPayCosts().getTotalMana(), objectId, true));
    }

    // ---- the human's Forge controller --------------------------------------------------------------------------

    /** The human seat: AI machinery for everything not yet routed to the client, client input for the key decisions. */
    private final class MtgaLobbyPlayer extends LobbyPlayerAi {
        MtgaLobbyPlayer(String name) { super(name, null); }

        @Override
        public Player createIngamePlayer(Game g, int id) {
            Player p = new Player(getName(), g, id);
            p.setFirstController(new MtgaController(g, p, this));
            return p;
        }

        /**
         * Emrakul, the Promised End (and any "control target player's next turn"): the client of the controlling seat plays the
         * other player's turn. Forge's default hands the slave to the AI, which is why the turn was simply skipped for the human.
         */
        @Override
        public forge.game.player.PlayerController createMindSlaveController(Player master, Player slave) {
            return new MtgaController(slave.getGame(), slave, this);
        }
    }

    /**
     * Cost choices for the human (ninjutsu "return an unblocked attacker", "sacrifice a creature", "discard a card",
     * "exile a card from your graveyard"...): Forge pays costs through ComputerUtil -> controller.getCostDecisionMaker,
     * which for the AI picks by itself. When there is a real choice, ask the client (SelectNReq, NonMana_Payment);
     * everything else (from-source costs, mana, tapping, counters, random/whole-hand discards) stays with the AI logic.
     */
    private final class MtgaCostDecision extends forge.ai.AiCostDecision {
        MtgaCostDecision(Player p, SpellAbility sa, boolean effect) { super(p, sa, effect); }

        private forge.game.cost.PaymentDecision ask(List<Card> valid, int amount, int promptId) {
            if (amount <= 0 || valid.size() <= amount) return null;      // no choice to make: let the AI path pay
            CardCollection chosen = askCostSelection(valid, amount, promptId, source);
            return chosen.size() == amount ? forge.game.cost.PaymentDecision.card(chosen) : null;
        }

        private List<Card> valid(Iterable<Card> from, String type) {
            return new ArrayList<>(forge.game.card.CardLists.getValidCards(new CardCollection(from), type.split(";"), player, source, ability));
        }

        @Override
        public forge.game.cost.PaymentDecision visit(forge.game.cost.CostReturn cost) {
            if (!cost.payCostFromSource()) {
                List<Card> v = valid(player.getCardsIn(ZoneType.Battlefield), cost.getType());
                int n = cost.getAbilityAmount(ability);
                if (v.size() > n) {
                    boolean creatures = v.stream().allMatch(Card::isCreature);
                    forge.game.cost.PaymentDecision d = ask(v, n, creatures && n == 1 ? PROMPT_RETURN_CREATURE : 0);
                    if (d != null) return d;
                }
            }
            return super.visit(cost);
        }

        @Override
        public forge.game.cost.PaymentDecision visit(forge.game.cost.CostSacrifice cost) {
            if (!cost.payCostFromSource() && !cost.getType().equals("OriginalHost") && !cost.getAmount().equals("All")) {
                List<Card> v = valid(player.getCardsIn(ZoneType.Battlefield), cost.getType());
                v.removeIf(c -> !c.canBeSacrificedBy(ability, isEffect()));
                int n = cost.getAbilityAmount(ability);
                if (v.size() > n) {
                    forge.game.cost.PaymentDecision d = ask(v, n, n == 1 ? PROMPT_SACRIFICE : 0);
                    if (d != null) return d;
                }
            }
            return super.visit(cost);
        }

        @Override
        public forge.game.cost.PaymentDecision visit(forge.game.cost.CostDiscard cost) {
            String type = cost.getType();
            if (!cost.payCostFromSource() && !type.equals("Hand") && !type.equals("Random") && !type.equals("LastDrawn")
                    && !type.contains("WithSameName") && !type.contains("WithDifferentNames")) {
                List<Card> v = valid(player.getCardsIn(ZoneType.Hand), type);
                v.remove(source);
                int n = cost.getAbilityAmount(ability);
                if (v.size() > n) {
                    forge.game.cost.PaymentDecision d = ask(v, n, 0);
                    if (d != null) return d;
                }
            }
            return super.visit(cost);
        }

        /**
         * "Tap an untapped creature you control" (Station) and "tap any number of creatures with total power N" (Crew, Saddle):
         * the player picks which. The AI path would choose the weakest creature itself, which also hid the counters Station adds.
         */
        @Override
        public forge.game.cost.PaymentDecision visit(forge.game.cost.CostTapType cost) {
            String type = cost.getType();
            if (type.contains("sharesCreatureTypeWith")) return super.visit(cost);
            int power = -1;
            if (type.contains("+withTotalPowerGE")) {
                String[] split = type.split("\\+withTotalPowerGE");
                if (!split[1].matches("\\d+")) return super.visit(cost);
                power = Integer.parseInt(split[1]);
                type = split[0];
            }
            List<Card> v = new ArrayList<>(forge.game.card.CardLists.getValidCards(new CardCollection(player.getCardsIn(ZoneType.Battlefield)), type.split(";"), player, source, ability));
            java.util.function.Predicate<Card> canPay = power >= 0 && ability.isCrew() ? forge.game.card.CardPredicates.CAN_CREW : forge.game.card.CardPredicates.CAN_TAP;
            v.removeIf(c -> !canPay.test(c));
            if (!cost.canTapSource) v.remove(source);
            if (power >= 0) {
                List<Integer> weights = new ArrayList<>();
                int total = 0;
                for (Card c : v) {
                    int weight = forge.game.card.CardLists.getTotalPower(List.of(c), ability);
                    weights.add(weight);
                    total += weight;
                }
                if (total < power) return super.visit(cost);
                CardCollection chosen = askCostSelection(v, 1, v.size(), PROMPT_CHOOSE_CARD, source, weights, power);
                if (chosen.isEmpty()) return null;      // cancelled
                return forge.game.card.CardLists.getTotalPower(chosen, ability) >= power
                        ? forge.game.cost.PaymentDecision.card(chosen) : null;
            }
            int n = cost.getAbilityAmount(ability);
            if (n <= 0 || v.size() < n) return super.visit(cost);      // always ask, even for the last creature: a silent tap is how Station took the only untapped attacker
            CardCollection chosen = askCostSelection(v, n, PROMPT_CHOOSE_CARD, source);
            return chosen.size() == n ? forge.game.cost.PaymentDecision.card(chosen) : null;
        }

        @Override
        public forge.game.cost.PaymentDecision visit(forge.game.cost.CostCollectEvidence cost) {
            int need = cost.getAbilityAmount(ability);
            List<Card> v = new ArrayList<>(forge.game.card.CardLists.filter(player.getCardsIn(ZoneType.Graveyard), forge.game.card.CardPredicates.canExiledBy(ability, isEffect())));
            if (need <= 0 || forge.game.card.CardLists.getTotalCMC(v) < need) return super.visit(cost);
            // Arena's weighted selection: each graveyard card weighs its mana value, Submit unlocks at the evidence amount
            List<Integer> weights = new ArrayList<>();
            for (Card c : v) weights.add(c.getCMC());
            CardCollection chosen = askCostSelection(v, 1, v.size(), PROMPT_CHOOSE_CARD, source, weights, need);
            if (chosen.isEmpty()) return null;      // cancelled
            // the client already enforces the total; a short answer is treated as a cancel rather than paying with the wrong cards
            return forge.game.card.CardLists.getTotalCMC(chosen) >= need ? forge.game.cost.PaymentDecision.card(chosen) : null;
        }

        @Override
        public forge.game.cost.PaymentDecision visit(forge.game.cost.CostExile cost) {
            if (!cost.payCostFromSource() && cost.getFrom().size() == 1 && !cost.getType().equals("All") && !cost.getAmount().equals("All")) {
                List<Card> v = valid(player.getCardsIn(cost.getFrom().get(0)), cost.getType());
                v.remove(source);
                int n = cost.getAbilityAmount(ability);
                if (v.size() > n) {
                    forge.game.cost.PaymentDecision d = ask(v, n, 0);
                    if (d != null) return d;
                }
            }
            return super.visit(cost);
        }
    }

    private final class MtgaController extends PlayerControllerAi {
        MtgaController(Game g, Player p, LobbyPlayer lp) { super(g, p, lp); }

        @Override public boolean isAI() { return false; }

        private boolean live() { return introSent && session != null; }

        /** The color the previewed Nykthos activation was planned with. */
        private byte forcedColor;

        @Override
        public forge.game.cost.CostDecisionMakerBase getCostDecisionMaker(Player p, SpellAbility ability, boolean effect, String prompt) {
            return live() && p == player ? new MtgaCostDecision(p, ability, effect) : super.getCostDecisionMaker(p, ability, effect, prompt);
        }

        @Override
        public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard) {
            List<Card> hand = new ArrayList<>(player.getCardsIn(ZoneType.Hand));
            try {
                CardCollection chosen = askSelectCards(hand, numDiscard, numDiscard,
                        com.wizards.mtga.gre.SelectionContext.SelectionContext_Discard, PROMPT_DISCARD, "count", null);
                return chosen.size() == numDiscard ? chosen : super.chooseCardsToDiscardToMaximumHandSize(numDiscard);
            } catch (forge.game.player.PlayerDecisionCancelled left) {
                if (left.player() != player) throw left;
                return CardCollection.EMPTY;
            }
        }

        @Override
        public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
            return new CardCollection();       // deferred: the client picks the bottom cards when it keeps (askMulligan)
        }

        @Override
        public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
            return askMulligan(cardsToReturn);
        }


        @Override
        public Player chooseStartingPlayer(boolean isFirstGame) {
            if ("block".equals(System.getProperty("mtga.rig")) || "menace".equals(System.getProperty("mtga.rig"))
                    || "gemstone".equals(System.getProperty("mtga.rig"))) return opponent;      // test rigs: let the AI attack first / you are on the draw
            if (isFirstGame && room.forcedStarter() != null) return room.forcedStarter();      // a challenge's "play first" setting
            if (!isFirstGame && room.gamesToWin() > 1) return askStartingPlayer();      // best of three: the loser chooses
            if ("playtest".equals(System.getProperty("mtga.deck")) || "fc".equals(System.getProperty("mtga.rig"))) return player;      // solo sandbox / fc rig: you start
            return super.chooseStartingPlayer(isFirstGame);
        }

        @Override
        public String chooseCardName(SpellAbility sa, java.util.function.Predicate<forge.card.ICardFace> cpp, String valid, String message) {
            if (!live()) return super.chooseCardName(sa, cpp, valid, message);
            for (int tries = 0; tries < 3; tries++) {
                String name = askCardName(sa == null ? null : sa.getHostCard(), null, message);
                if (name == null) break;
                forge.card.ICardFace face = forge.StaticData.instance().getCommonCards().getFaceByName(name);
                if (face != null && (cpp == null || cpp.test(face))) return face.getName();
            }
            return super.chooseCardName(sa, cpp, valid, message);
        }

        @Override
        public String chooseCardName(SpellAbility sa, List<forge.card.ICardFace> faces, String message) {
            if (!live() || faces == null || faces.isEmpty()) return super.chooseCardName(sa, faces, message);
            List<String> names = new ArrayList<>();
            for (forge.card.ICardFace f : faces) if (db.grpId(f.getName()) != 0) names.add(f.getName());
            if (names.isEmpty()) return super.chooseCardName(sa, faces, message);
            Card host = sa == null ? null : sa.getHostCard();
            // a fixed set of cards (Booster Tutor's pack, conjure choices): show them as cards; the name search box is the fallback
            String name = askCardChoice(host, names, message);
            if (name == null) name = askCardName(host, names, message);
            return name != null && names.contains(name) ? name : super.chooseCardName(sa, faces, message);
        }

        @Override
        public boolean payManaCost(forge.card.mana.ManaCost toPay, forge.game.cost.CostPartMana costPartMana, SpellAbility sa,
                                   String prompt, forge.game.mana.ManaConversionMatrix matrix, boolean effect) {
            if (!settings.manualMana()) return super.payManaCost(toPay, costPartMana, sa, prompt, matrix, effect);
            return forge.game.player.PlaySpellAbility.payManaCost(this, toPay, costPartMana, sa, player, prompt, matrix, effect);
        }

        @Override
        public boolean applyManaToCost(forge.game.mana.ManaCostBeingPaid toPay, SpellAbility ability, String prompt,
                                       forge.game.mana.ManaConversionMatrix matrix, boolean effect) {
            if (!settings.manualMana()) return super.applyManaToCost(toPay, ability, prompt, matrix, effect);
            return askManaPayment(toPay, ability, player, this);
        }

        /** Tap one source of an auto-tap solution for the color the solution assigned; false if it could not be tapped. */
        boolean tapPreviewSource(SpellAbility ma, String color) {
            if (ma.getHostCard().isTapped() || !ma.canPlay()) return false;
            // a dual land in the preview must make the color the preview assigned (Spirebluff Canal made R
            // for a {U} spell: the payment failed and the spell stayed stuck on the stack)
            if (ma.getManaPart() != null) {
                ma.getManaPart().clearExpressChoice();
                if (color == null) {      // a dual the solution uses for generic mana: any color it makes (no color question)
                    List<String> makes = new ArrayList<>();
                    for (String code : MANA_CODES) if (canMake(ma, code)) makes.add(code);
                    if (makes.size() > 1) color = makes.get(0);
                }
                if (color != null) ma.getManaPart().setExpressChoice(color);
            } else if (ma.getApi() == forge.game.ability.ApiType.ChooseColor && color != null) {
                forcedColor = forge.card.MagicColor.fromName(color);
            }
            try {
                return forge.game.player.PlaySpellAbility.playSpellAbility(this, player, ma);
            } finally {
                forcedColor = 0;
            }
        }

        /**
         * Undo while the cast is still being chosen or paid (targets, costs, X, payment): the game goes back to the
         * moment before the cast, as on Arena. Forge's cast path cannot back out a half-paid cast by itself.
         */
        @Override
        public boolean playChosenSpellAbility(SpellAbility sa) {
            if (sa.isLandAbility() || !live()) return playChosen(sa);
            castPoint = undoPoint();
            try {
                return playChosen(sa);
            } catch (UndoCast u) {
                restore(castPoint, !concedeAsked);
                if (hosted != null && concedeAsked) {
                    castPoint = null;
                    room.applyConcessions();
                }
                keepUndo = true;      // taps made before the cast can still be taken back
                System.out.println("[mtga] undo: cast of " + sa.getHostCard() + " taken back");
                return false;
            } finally {
                castPoint = null;
            }
        }

        private boolean playChosen(SpellAbility sa) {
            if (sa.isLandAbility()) return super.playChosenSpellAbility(sa);
            castChosen(sa);
            return true;
        }

        /**
         * A spell cast by an effect (Isochron Scepter's copy, cascade, "you may cast it without paying its mana cost"): the AI's
         * version decided targets and optional costs itself, or quietly declined to cast; cast it like one picked at priority,
         * so the client chooses the kicker, X and targets.
         */
        @Override
        public boolean playSaFromPlayEffect(SpellAbility tgtSA) {
            if (!live() || !tgtSA.isSpell()) return super.playSaFromPlayEffect(tgtSA);
            pendingTaps = null;
            pendingTapColors = null;
            return castChosen(tgtSA);
        }

        private boolean castChosen(SpellAbility sa) {
            if (sa.isSpell() && live()) {
                sa = askAlternativeAdditionalCost(sa);      // "discard a card or pay 3 life": the player picks first
                if (sa == null) return false;
            }
            if (live() && sa.isActivatedAbility() && sa.hasParam("AlternateCost")) {
                sa = askAlternateActivationCost(sa, player);      // "Equip—Pay {3} or discard a card"
                if (sa == null) return false;
                if (!sa.getPayCosts().hasManaCost()) {
                    pendingTaps = null;      // the action's auto-tap plan was for the mana cost
                    pendingTapColors = null;
                }
            }
            int phyrexianLife = 0;
            if (live() && sa.getPayCosts() != null && sa.getPayCosts().hasManaCost()) {
                PhyrexianPlan plan = askPhyrexian(sa);
                if (plan != null) {
                    sa = plan.sa();
                    phyrexianLife = plan.life();
                    pendingTaps = null;      // the preview paid the whole cost with mana
                    pendingTapColors = null;
                }
            }
            List<SpellAbility> taps = pendingTaps;
            Map<SpellAbility, String> tapColors = pendingTapColors == null ? Map.of() : pendingTapColors;
            pendingTaps = null;
            pendingTapColors = null;
            if (sa.isSpell() && live()) {
                List<forge.game.spellability.OptionalCostValue> opts = forge.game.GameActionUtil.getOptionalCostValues(sa);
                if (!opts.isEmpty()) {
                    List<forge.game.spellability.OptionalCostValue> chosen = askOptionalCosts(sa, opts);
                    if (!chosen.isEmpty()) sa = forge.game.GameActionUtil.addOptionalCosts(sa, chosen);
                }
            }
            // X comes before any mana is spent (Kozilek's Command asked for it after the {C}{C} was already tapped);
            // the limit is what the sources can still pay, so it must be worked out before the preview taps
            if (sa.isSpell() && live() && sa.costHasManaX() && sa.getXManaCostPaid() == null) {
                int max = Math.min(xTargetCap(sa), Math.max(0, forge.ai.ComputerUtilMana.determineLeftoverMana(sa, player, false)));
                sa.setXManaCostPaid(askNumber(sa.getHostCard(), 0, max));
            }
            // X in a cost that is not mana (a planeswalker's -X: Chandra, Chill of Compliance; Discard<X>, PayLife<X>, Sac<X/...>): Forge's
            // human path announces it (PlaySpellAbility), the AI payment we play through does not and picked X itself. At most what the
            // cost allows (the loyalty, the life, the cards); with {X} in the mana cost too, also what the mana can pay.
            if (live() && sa.getXManaCostPaid() == null && hasNonManaX(sa)) {
                Integer max = sa.getPayCosts().getMaxForNonManaX(sa, player, false);
                int top = Math.min(xTargetCap(sa), max == null ? 0 : Math.max(0, max));
                if (sa.costHasManaX()) top = Math.min(top, Math.max(0, forge.ai.ComputerUtilMana.determineLeftoverMana(sa, player, false)));
                System.out.println("[mtga] asking X (0.." + top + ") for the cost of " + sa.getHostCard());
                sa.setXManaCostPaid(askNumber(sa.getHostCard(), 0, top));
            }
            // tap what the client previewed (MTGA pays with the shown solution); the mana floats and Forge's payment uses it first
            if (taps != null && !settings.manualMana()) {
                for (SpellAbility ma : taps) tapPreviewSource(ma, tapColors.get(ma));
            }
            Card castHost = sa.getHostCard();
            ZoneType castFrom = sa.isSpell() && castHost.getZone() != null ? castHost.getZone().getZoneType() : null;
            boolean played = forge.ai.ComputerUtil.handlePlayingSpellAbility(player, sa, root -> {
                if (root.costHasManaX() && root.getXManaCostPaid() == null) {
                    int max = Math.min(xTargetCap(root), Math.max(0, forge.ai.ComputerUtilMana.determineLeftoverMana(root, player, false)));
                    root.setXManaCostPaid(askNumber(root.getHostCard(), 0, max));
                }
                for (SpellAbility cur = root; cur != null; cur = cur.getSubAbility()) {
                    if (cur.usesTargeting()) {
                        cur.clearTargets();
                        chooseTargetsAs(cur);
                    }
                }
            });
            if (played && phyrexianLife > 0) player.payLife(phyrexianLife, sa, false);      // the pips paid with life
            // Forge's failure path (ComputerUtil "AI failed to play") leaves a spell cast from hand lying in the stack
            // zone without a stack item, which froze the game: put it back where it was cast from.
            if (!played && castFrom != null && castFrom != ZoneType.Stack) {
                Card now = game.getCardState(castHost);
                if (now != null && now.isInZone(ZoneType.Stack) && game.getStack().getInstanceMatchingSpellAbilityID(sa) == null) {
                    System.out.println("[mtga] cast of " + now + " was not completed (cancelled or not paid): returning it to " + castFrom);
                    game.getAction().moveTo(castFrom, now, null, null);
                }
            }
            return played;
        }

        @Override
        public void orderAndPlaySimultaneousSa(List<SpellAbility> activePlayerSAs) {
            try {
                orderTriggers(activePlayerSAs);
            } catch (forge.game.player.PlayerDecisionCancelled left) {
                if (left.player() != player) throw left;
            }
        }

        private void orderTriggers(List<SpellAbility> activePlayerSAs) {
            java.util.Set<SpellAbilityStackInstance> before = new java.util.HashSet<>();
            for (SpellAbilityStackInstance si : game.getStack()) before.add(si);
            playSimultaneous(activePlayerSAs);
            // the player orders their simultaneous triggers (Arena's "Order Triggered Abilities" browser; the client answers it itself
            // while its Auto Order Triggers setting is on)
            List<SpellAbilityStackInstance> added = new ArrayList<>();
            for (SpellAbilityStackInstance si : game.getStack()) {
                if (before.contains(si)) break;
                added.add(si);
            }
            if (live() && !player.hasLost() && added.size() > 1 && added.stream().allMatch(
                    si -> si.isTrigger() && si.getSpellAbility().getActivatingPlayer() == player)) askTriggerOrder(added);
        }

        private void playSimultaneous(List<SpellAbility> activePlayerSAs) {
            for (SpellAbility sa : activePlayerSAs) {
                // Modal triggers (Shambling Ghast): Forge's AI path picks the modes but never the targets of the chosen ones,
                // so choose the modes here and let the player pick the targets below.
                if (live() && sa.isTrigger() && !sa.isCopied() && sa.getApi() == forge.game.ability.ApiType.Charm && !sa.hasParam("Random")) {
                    if (!forge.game.ability.effects.CharmEffect.makeChoices(sa)) continue;      // no mode chosen: the trigger is removed
                }
                boolean targeted = false;
                for (SpellAbility cur = sa; cur != null; cur = cur.getSubAbility()) targeted |= cur.usesTargeting();
                if (!live() || !sa.isTrigger() || sa.isCopied() || !targeted || (sa.getApi() == forge.game.ability.ApiType.Charm && sa.hasParam("Random"))) {
                    if (sa.getApi() == forge.game.ability.ApiType.Charm && !sa.hasParam("Random") && live() && sa.isTrigger() && !sa.isCopied()) {
                        // modes already chosen above and none needs a target
                        forge.ai.ComputerUtil.playStack(sa, player, game);
                        continue;
                    }
                    super.orderAndPlaySimultaneousSa(List.of(sa));
                    continue;
                }
                boolean ok = true;
                for (SpellAbility cur = sa; cur != null; cur = cur.getSubAbility()) {
                    if (!cur.usesTargeting()) continue;
                    cur.clearTargets();
                    ok &= chooseTargetsAs(cur);
                }
                if (ok && sa.isTargetNumberValid()) forge.ai.ComputerUtil.playStack(sa, player, game);
                else if (sa.getApi() != forge.game.ability.ApiType.Charm) super.orderAndPlaySimultaneousSa(List.of(sa));      // a modal trigger whose targeting failed is dropped (it must not ask for its modes again)
            }
        }

        @Override
        public boolean chooseTargetsFor(SpellAbility currentAbility) {
            return askTargets(currentAbility);
        }

        /**
         * The highest X the targets allow when X is the minimum number of targets ("Destroy X target artifacts and/or creatures":
         * Indomitable Creativity): no more than there are legal targets. Integer.MAX_VALUE when no target count depends on X.
         */
        private int xTargetCap(SpellAbility root) {
            int cap = Integer.MAX_VALUE;
            for (SpellAbility cur = root; cur != null; cur = cur.getSubAbility()) {
                if (!cur.usesTargeting() || !"X".equals(cur.getParam("TargetMin"))) continue;
                cap = Math.min(cap, cur.getTargetRestrictions().getAllCandidates(cur, false).size());
            }
            return cap;
        }

        /** Does the cost have an X that is not mana (SubCounter<X/LOYALTY>, Discard<X/...>, PayLife<X>...)? */
        private boolean hasNonManaX(SpellAbility sa) {
            if (sa.getPayCosts() == null) return false;
            for (forge.game.cost.CostPart p : sa.getPayCosts().getCostParts()) {
                if (!(p instanceof forge.game.cost.CostPartMana) && "X".equals(p.getAmount())) return true;
            }
            return false;
        }

        /**
         * "Any target of their choice" (Pandemonium: TargetingPlayer$ TriggeredCardController): the targets belong to another player, who picks
         * them (the AI, or the other seat in PvP). Forge's own setupTargets does this; our trigger and cast paths ask the player directly.
         */
        boolean chooseTargetsAs(SpellAbility cur) {
            if (!cur.hasParam("TargetingPlayer")) return askTargets(cur);
            PlayerCollection who = AbilityUtils.getDefinedPlayers(cur.getHostCard(), cur.getParam("TargetingPlayer"), cur);
            Player targeting = who.isEmpty() ? null : who.size() == 1 ? who.get(0) : chooseSingleEntityForEffect(who, cur, "Choose the targeting player", null);
            if (targeting == null) return false;
            cur.setTargetingPlayer(targeting);
            if (targeting == player) return askTargets(cur);
            System.out.println("[mtga] " + targeting + " chooses the targets of " + cur.getHostCard());
            TARGETS_BY_OTHER.incrementAndGet();
            return targeting.getController().chooseTargetsFor(cur);
        }

        @Override
        public List<SpellAbility> chooseSpellAbilityToPlay() {
            return askPriority(player);
        }

        @Override public void declareAttackers(Player attacker, forge.game.combat.Combat combat) { askAttackers(attacker, combat); }

        @Override
        public List<Card> exertAttackers(List<Card> attackers) {
            if (!live()) return super.exertAttackers(attackers);
            List<Card> out = new ArrayList<>();
            for (Card c : attackers) if (exerting.contains(c)) out.add(c);      // picked with the attack (the Exert variant)
            return out;
        }

        @Override public void declareBlockers(Player defender, forge.game.combat.Combat combat) { askBlockers(defender, combat); }

        /** Combat damage of a creature blocked by several (or a trampler): the player divides it in Arena's assign-damage browser. */
        @Override
        public Map<Card, Integer> assignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining, int damageDealt, GameEntity defender, boolean overrideOrder) {
            Map<Card, Integer> ai = super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
            if (!live() || damageDealt <= 0 || blockers.isEmpty()) return ai;
            boolean trample = defender != null && attacker.isAttacking() && attacker.hasKeyword(forge.game.keyword.Keyword.TRAMPLE);
            boolean choice = blockers.size() > 1
                    || (trample && damageDealt > Math.max(1, forge.ai.ComputerUtilCombat.getEnoughDamageToKill(blockers.get(0), damageDealt, attacker, true)));
            if (!choice) return ai;
            Map<Card, Integer> chosen = askAssignDamage(attacker, new ArrayList<>(blockers), damageDealt, defender, ai);
            return chosen != null ? chosen : ai;
        }

        // -- optional choices / replacement effects --

        @Override
        public boolean payCostToPreventEffect(forge.game.cost.Cost cost, SpellAbility sa, boolean alreadyPaid, forge.util.collect.FCollectionView<Player> allPayers) {
            if (!live() || !forge.ai.ComputerUtilCost.canPayCost(cost, sa, player, true)) return live() ? false : super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers);
            int life = 0, energy = 0;
            boolean onlyLife = true, onlyEnergy = true;
            for (forge.game.cost.CostPart part : cost.getCostParts()) {
                if (part instanceof forge.game.cost.CostPayLife pl) life += pl.getAbilityAmount(sa);
                else onlyLife = false;
                // the amount can be an SVar (Wrath of the Skies: PayEnergy<Y>), so resolve it for the prompt text
                if (part instanceof forge.game.cost.CostPayEnergy pe) energy += pe.getAbilityAmount(sa);
                else onlyEnergy = false;
            }
            String costText = onlyEnergy ? "Pay " + (energy == 0 ? "0 {E}" : "{E}".repeat(energy)) :cost.toSimpleString();
            int prompt = 0;
            List<PromptParameter> params = new ArrayList<>();
            if (onlyLife && life == 2) prompt = PROMPT_PAY_2_LIFE;
            else if (onlyLife && life > 0) {
                prompt = PROMPT_PAY_N_LIFE;
                params.add(numberParam("CardId", iid(sa.getHostCard())));
                params.add(numberParam("Number", life));
            } else {
                String question = (costText.startsWith("Pay ") ? "" : "Pay ") + costText + "?";
                prompt = db.promptId(question);
                if (prompt == 0) {
                    prompt = PROMPT_FORGE_TEXT;
                    params.add(textParam("Text", question));
                }
            }
            Card host = sa.getHostCard();
            int reAbility = 0;
            for (forge.game.replacement.ReplacementEffect re : host.getReplacementEffects()) {
                reAbility = abilities.abilityByText(grp(host), re.getDescription(), host);
                if (reAbility != 0) break;
            }
            if (!askOptional(host, prompt, params, "pay " + costText, reAbility)) return false;
            final forge.game.cost.CostPayment pay = new forge.game.cost.CostPayment(cost, sa);
            // "unless that player sacrifices a nonland permanent" (Rottenmouth Viper), "you may sacrifice a creature" (Way of the Deathbringer):
            // the player picks what to pay with; the AI decision maker chose the permanent by itself
            int asked = COST_SELECTIONS.get();
            boolean paid = pay.payComputerCosts(new MtgaCostDecision(player, sa, true));
            if (paid && COST_SELECTIONS.get() > asked) UNLESS_COST_CHOSEN.incrementAndGet();
            return paid;
        }

        @Override
        public boolean confirmAction(SpellAbility sa, forge.game.player.PlayerActionConfirmMode mode, String message, List<String> options, Card cardToShow, Map<String, Object> params) {
            if (!live()) return super.confirmAction(sa, mode, message, options, cardToShow, params);
            if (sa != null && sa.getApi() == forge.game.ability.ApiType.Explore && params != null && params.get("RevealedCard") instanceof Card revealed) {
                return askExplore(sa.getHostCard(), revealed);
            }
            Card src = cardToShow != null ? cardToShow : sa == null ? null : sa.getHostCard();
            int prompt = promptFor(message);
            // no client prompt for Forge's question ("Do you want to play Orim's Chant?"): show Forge's wording, not a blank prompt
            if (prompt == 0 && message != null && !message.isBlank()) {
                return askOptional(src, PROMPT_FORGE_TEXT, List.of(textParam("Text", message)), message);
            }
            return askOptional(src, prompt, List.of(), message);
        }

        /** "You may reveal this card from your opening hand" (Devourer of Destiny, Leylines, Gemstone Caverns): ask per card. */
        @Override
        public List<SpellAbility> chooseSaToActivateFromOpeningHand(List<SpellAbility> usable) {
            if (!live()) return super.chooseSaToActivateFromOpeningHand(usable);
            List<SpellAbility> chosen = new ArrayList<>();
            for (SpellAbility sa : usable) {
                String q = sa.getDescription();
                if (q == null || q.isEmpty()) q = sa.getHostCard().getName() + ": use from your opening hand?";
                q = q.replace("CARDNAME", sa.getHostCard().getName());
                int prompt = promptFor(q);
                // no client prompt for the card's wording (Gemstone Caverns): a question with prompt 0 shows up blank, so show Forge's text
                List<PromptParameter> params = prompt != 0 ? List.of() : List.of(textParam("Text", q));
                if (askOptional(sa.getHostCard(), prompt != 0 ? prompt : PROMPT_FORGE_TEXT, params, "opening hand " + sa.getHostCard())) chosen.add(sa);
            }
            return chosen;
        }

        @Override
        public boolean confirmReplacementEffect(forge.game.replacement.ReplacementEffect re, SpellAbility effectSA, GameEntity affected, String question) {
            if (!live()) return super.confirmReplacementEffect(re, effectSA, affected, question);
            Card src = re.getHostCard();
            // Dredge: the question comes from the card in the graveyard, so tag it with its own Dredge ability, which lets the
            // client frame that card in the prompt (a bare "Take action" left the player guessing which card was offering)
            if (question != null && question.contains("Dredge") && src != null) {
                // the card's own Dredge keyword ability (matched by its "Dredge N" text), else any fuzzy match
                int dredgeAbility = 0;
                for (CardDb.Ability a : db.abilities(grp(src))) {
                    if (a.text() != null && a.text().toLowerCase().contains("dredge")) { dredgeAbility = a.id(); break; }
                }
                if (dredgeAbility == 0) dredgeAbility = abilities.abilityByText(grp(src), "Dredge", src);
                return askDredge(src, dredgeAbility);
            }
            int reAbility = 0;
            int prompt = promptFor(question);
            if (prompt == 0 && question != null && !question.isBlank()) return askOptional(src, PROMPT_FORGE_TEXT, List.of(textParam("Text", question)), question, reAbility);
            return askOptional(src, prompt, List.of(), question, reAbility);
        }

        @Override
        public boolean confirmTrigger(forge.game.trigger.WrappedAbility wrapper) {
            if (!live() || wrapper.isMandatory()) return super.confirmTrigger(wrapper);
            SpellAbility sa = wrapper.getWrappedAbility();
            String q = sa.getStackDescription();
            int prompt = promptFor(q);
            // no client prompt for the trigger's wording: a question with prompt 0 shows up blank, so show Forge's text
            if (prompt == 0 && q != null && !q.isBlank()) return askOptional(sa.getHostCard(), PROMPT_FORGE_TEXT, List.of(textParam("Text", q.trim())), "trigger " + q);
            return askOptional(sa.getHostCard(), prompt, List.of(), "trigger " + q);
        }

        @Override
        public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num, boolean allowRepeat) {
            if (!live() || allowRepeat) return super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
            List<AbilitySub> chosen = askModes(sa, possible, min, num);
            return chosen == null ? super.chooseModeForAbility(sa, possible, min, num, allowRepeat) : chosen;
        }

        @Override
        public SpellAbility chooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title, Map<String, Object> params) {
            if (live() && sa != null && sa.getApi() == forge.game.ability.ApiType.Venture && spells.size() > 1) {
                SpellAbility room = askRoom(spells);
                if (room != null) return room;
            }
            return super.chooseSingleSpellForEffect(spells, sa, title, params);
        }

        @Override
        public forge.card.ICardFace chooseSingleCardFace(SpellAbility sa, List<forge.card.ICardFace> faces, String message) {
            if (live() && sa != null && sa.getApi() == forge.game.ability.ApiType.Venture && faces.size() > 1) {
                forge.card.ICardFace dungeon = askDungeon(sa, faces);
                if (dungeon != null) return dungeon;
            }
            return super.chooseSingleCardFace(sa, faces, message);
        }

        @Override
        public String chooseSomeType(String kindOfType, SpellAbility sa, java.util.Collection<String> validTypes, boolean isOptional) {
            // Land: "choose a land type" (Vision Charm's first choice, Convincing Mirage-style effects), any land subtype the client knows.
            boolean basic = "Basic Land".equalsIgnoreCase(kindOfType), land = "Land".equalsIgnoreCase(kindOfType);
            if (!live() || !(basic || land || "Creature".equalsIgnoreCase(kindOfType)) || validTypes.size() < 2) return super.chooseSomeType(kindOfType, sa, validTypes, isOptional);
            String type = askSubType(sa == null ? null : sa.getHostCard(), validTypes, isOptional, basic ? "basic land" : land ? "land" : "creature");
            return type == null ? super.chooseSomeType(kindOfType, sa, validTypes, isOptional) : type;
        }

        /** The server sideboards between games itself (the client's sideboarding screen, ForgeMatch): Forge's AI plan must not touch this deck. */
        @Override
        public List<forge.item.PaperCard> sideboard(forge.deck.Deck deck, forge.game.GameType gameType, String message) {
            return null;
        }

        /** "Gains your choice of vigilance, lifelink, or haste" (Butcher of the Horde, KWChoice): the player picks, not the AI. */
        @Override
        public String chooseKeywordForPump(List<String> options, SpellAbility sa, String prompt, Card tgtCard) {
            if (!live() || options.size() < 2) return super.chooseKeywordForPump(options, sa, prompt, tgtCard);
            Card src = sa == null ? tgtCard : sa.getHostCard();
            int pick = askTextChoice(src, options, "Choose a keyword for " + (tgtCard == null ? "the creature" : tgtCard.getName()));
            return pick < 0 ? super.chooseKeywordForPump(options, sa, prompt, tgtCard) : options.get(pick);
        }

        @Override
        public boolean chooseBinary(SpellAbility sa, String question, forge.game.player.PlayerController.BinaryChoiceType kindOfChoice, Boolean defaultChoice) {
            if (live() && kindOfChoice == forge.game.player.PlayerController.BinaryChoiceType.OddsOrEvens) {
                Boolean odd = askParity(sa == null ? null : sa.getHostCard());
                if (odd != null) return odd;
            }
            if (live() && kindOfChoice == forge.game.player.PlayerController.BinaryChoiceType.TapOrUntap && sa != null) {
                return askTapOrUntap(sa);
            }
            return super.chooseBinary(sa, question, kindOfChoice, defaultChoice);
        }

        @Override
        public byte chooseColor(String message, SpellAbility sa, forge.card.ColorSet colors) {
            if (forcedColor != 0 && colors.hasAnyColor(forcedColor)) return forcedColor;      // Nykthos from the autotap preview: no question
            if (!live() || colors.countColors() < 2) return super.chooseColor(message, sa, colors);
            List<Byte> c = askColors(sa == null ? null : sa.getHostCard(), colors, false, 1, 1);
            return c.isEmpty() ? super.chooseColor(message, sa, colors) : c.get(0);
        }

        @Override
        public byte chooseColorAllowColorless(String message, Card card, forge.card.ColorSet colors) {
            if (!live()) return super.chooseColorAllowColorless(message, card, colors);
            List<Byte> c = askColors(card, colors, true, 1, 1);
            return c.isEmpty() ? super.chooseColorAllowColorless(message, card, colors) : c.get(0);
        }

        @Override
        public forge.card.ColorSet chooseColors(String message, SpellAbility sa, int min, int max, forge.card.ColorSet options) {
            if (forcedColor != 0 && min <= 1 && options.hasAnyColor(forcedColor)) return forge.card.ColorSet.fromMask(forcedColor);      // Nykthos from the autotap preview
            if (!live() || options.countColors() <= min) return super.chooseColors(message, sa, min, max, options);
            List<Byte> c = askColors(sa == null ? null : sa.getHostCard(), options, false, min, Math.min(max, options.countColors()));
            if (c.size() < min) return super.chooseColors(message, sa, min, max, options);
            int mask = 0;
            for (byte b : c) mask |= b;
            return forge.card.ColorSet.fromMask(mask);
        }

        @Override
        public org.apache.commons.lang3.tuple.ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(CardCollection topN) {
            if (!live() || topN.isEmpty()) return super.arrangeForSurveil(topN);
            return askSurveil(topN);
        }

        @Override
        public void reveal(CardCollectionView cards, ZoneType zone, Player owner, String messagePrefix, boolean addSuffix) {
            super.reveal(cards, zone, owner, messagePrefix, addSuffix);
            if (!live() || cards.isEmpty()) return;
            if (player != human) return;
            // Arena's own way: the cards are shown as revealed objects and nobody has to dismiss anything (the revealer's game does not wait)
            List<Card> shown = new ArrayList<>();
            for (Card c : cards) if (c.isInZone(ZoneType.Library) || c.isInZone(ZoneType.Hand)) shown.add(c);
            if (shown.isEmpty()) return;
            sync.revealNow(shown, owner);
            sendDiff(false, false);      // not forced: a reveal in the middle of a move waits for the next diff (the objects stay announced)
        }

        @Override
        public void observePublicReveal(CardCollectionView cards, Player owner) {
            if (!live() || hosted == null || player != human || !human.hasLost()) return;
            var shown = new ArrayList<Card>();
            for (Card card : cards) if (card.isInZone(ZoneType.Library) || card.isInZone(ZoneType.Hand)) shown.add(card);
            if (shown.isEmpty()) return;
            sync.revealToSpectator(shown, owner);
            sendDiff(false, false);
        }

        @Override
        public org.apache.commons.lang3.tuple.ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection topN) {
            if (!live() || topN.isEmpty()) return super.arrangeForScry(topN);
            return askScry(topN);
        }

        @Override
        public CardCollectionView orderMoveToZoneList(CardCollectionView cards, ZoneType destinationZone, SpellAbility source) {
            if (!live() || destinationZone != ZoneType.Library || cards.size() < 2) return super.orderMoveToZoneList(cards, destinationZone, source);
            return askOrder(cards, true);
        }

        /** Offspring, Casualty, Squad, Replicate, ...: the player decides, the AI's choice only says how many can be afforded. */
        @Override
        public int chooseNumberForKeywordCost(SpellAbility sa, forge.game.cost.Cost cost, forge.game.keyword.KeywordInterface keyword, String prompt, int max) {
            int affordable = super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max);
            if (!live() || affordable <= 0 || sa.hasOptionalKeywordAmount(keyword)) return affordable;
            if (max == 1) return askKeywordCost(sa, cost, keyword) ? 1 : 0;
            return askNumber(sa.getHostCard(), 0, affordable);
        }

        @Override
        public Integer announceRequirements(SpellAbility ability, int min, int max, String announce) {
            if (!live()) return super.announceRequirements(ability, min, max, announce);
            return askNumber(ability.getHostCard(), min, max);
        }

        @Override
        public int chooseNumber(SpellAbility sa, String title, int min, int max) {
            if (!live()) return super.chooseNumber(sa, title, min, max);
            return askNumber(sa == null ? null : sa.getHostCard(), min, max);
        }

        @Override
        public List<Card> chooseCardsForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, int min, int max,
                                                   forge.game.player.DelayedReveal delayedReveal, String selectPrompt, Player decider) {
            if (!live() || fetchList.isEmpty()) return super.chooseCardsForZoneChange(destination, origin, sa, fetchList, min, max, delayedReveal, selectPrompt, decider);
            int m = Math.min(max, fetchList.size());
            return askSelectCards(new ArrayList<>(fetchList), notChoosable(delayedReveal, fetchList), Math.min(min, m), m, com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution,
                    zoneChangePrompt(selectPrompt, destination, origin, m), null, sa == null ? null : sa.getHostCard());
        }

        @Override
        public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList,
                                                  forge.game.player.DelayedReveal delayedReveal, String selectPrompt, boolean isOptional, Player decider) {
            if (!live() || fetchList.isEmpty()) return super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt, isOptional, decider);
            CardCollection chosen = askSelectCards(new ArrayList<>(fetchList), notChoosable(delayedReveal, fetchList), isOptional ? 0 : 1, 1, com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution,
                    zoneChangePrompt(selectPrompt, destination, origin, 1), null, sa == null ? null : sa.getHostCard());
            if (chosen.isEmpty()) return isOptional ? null : fetchList.get(0);
            return chosen.get(0);
        }

        @Override
        public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView valid, String message) {
            if (!live() || valid.isEmpty()) return super.choosePermanentsToSacrifice(sa, min, max, valid, message);
            int m = Math.min(max, valid.size());
            int prompt = promptFor(message);
            try {
                CardCollection chosen = askSelectCards(new ArrayList<>(valid), Math.min(min, m), m, com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution,
                        prompt != 0 ? prompt : m == 1 ? PROMPT_SACRIFICE : 0, null, sa == null ? null : sa.getHostCard());
                return chosen.size() >= Math.min(min, m) ? chosen : super.choosePermanentsToSacrifice(sa, min, max, valid, message);
            } catch (forge.game.player.PlayerDecisionCancelled left) {
                if (left.player() != player || sa == null || sa.getActivatingPlayer() == player) throw left;
                return CardCollection.EMPTY; // a departed affected player no longer has a permanent to sacrifice
            }
        }

        @Override
        public CardCollectionView choosePermanentsToDestroy(SpellAbility sa, int min, int max, CardCollectionView valid, String message) {
            if (!live() || valid.isEmpty()) return super.choosePermanentsToDestroy(sa, min, max, valid, message);
            int m = Math.min(max, valid.size());
            CardCollection chosen = askSelectCards(new ArrayList<>(valid), Math.min(min, m), m, com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution,
                    promptFor(message), null, sa == null ? null : sa.getHostCard());
            return chosen.size() >= Math.min(min, m) ? chosen : super.choosePermanentsToDestroy(sa, min, max, valid, message);
        }

        @Override
        public CardCollection chooseCardsToDiscardFrom(Player playerDiscard, SpellAbility sa, CardCollection valid, int min, int max, CardCollectionView visibleToChooser) {
            if (!live() || valid.isEmpty()) return super.chooseCardsToDiscardFrom(playerDiscard, sa, valid, min, max, visibleToChooser);
            if (playerDiscard != player) {
                // Thoughtseize and friends: this seat picks the card the other player discards from their revealed hand
                int n = Math.min(max, valid.size());
                List<Card> shown = new ArrayList<>();
                if (visibleToChooser != null) for (Card c : visibleToChooser) if (!valid.contains(c)) shown.add(c);
                CardCollection picked = askSelectCards(new ArrayList<>(valid), shown, Math.min(min, n), n,
                        com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution, PROMPT_CHOOSE_CARD, null, sa == null ? null : sa.getHostCard());
                return picked.size() >= Math.min(min, n) ? picked : super.chooseCardsToDiscardFrom(playerDiscard, sa, valid, min, max, visibleToChooser);
            }
            int m = Math.min(max, valid.size());
            try {
                CardCollection chosen = askSelectCards(new ArrayList<>(valid), Math.min(min, m), m, com.wizards.mtga.gre.SelectionContext.SelectionContext_Discard,
                        PROMPT_DISCARD, "count", sa == null ? null : sa.getHostCard());
                return chosen.size() >= Math.min(min, m) ? chosen : super.chooseCardsToDiscardFrom(playerDiscard, sa, valid, min, max, visibleToChooser);
            } catch (forge.game.player.PlayerDecisionCancelled left) {
                if (left.player() != playerDiscard || sa == null || sa.getActivatingPlayer() == player) throw left;
                return new CardCollection(); // the departed player's hand has left the game
            }
        }

        @Override
        public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min, int max, boolean isOptional, Map<String, Object> params) {
            if (!live() || sourceList.isEmpty()) return super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
            int m = Math.min(max, sourceList.size());
            return askSelectCards(new ArrayList<>(sourceList), isOptional ? 0 : Math.min(min, m), m,
                    com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution, promptFor(title), null, sa == null ? null : sa.getHostCard());
        }

        @Override
        public <T extends GameEntity> T chooseSingleEntityForEffect(forge.util.collect.FCollectionView<T> optionList, forge.game.player.DelayedReveal delayedReveal,
                                                                    SpellAbility sa, String title, boolean isOptional, Player relatedPlayer, Map<String, Object> params) {
            // the companion was named when the deck was built: nothing to ask at the start of the game. The whole sideboard is in the
            // game (Wish, Learn), so only the declared card may become the companion, never another companion-eligible sideboard card
            if (sa != null && sa.getApi() == forge.game.ability.ApiType.CompanionChoose) {
                for (T t : optionList) if (t instanceof Card c && c.getName().equals(declaredCompanion)) return t;
                return null;
            }
            if (!live() || optionList.isEmpty()) return super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, relatedPlayer, params);
            // Mutate: which creature is on top, the mutating card or its target (Arena's over/under browser)
            if (sa != null && sa.getApi() == forge.game.ability.ApiType.Mutate && optionList.size() == 2 && sa.getHostCard() != null && optionList.contains(sa.getHostCard())) {
                Card host = sa.getHostCard();
                Card other = null;
                for (T t : optionList) if (t != host && t instanceof Card c) other = c;
                Boolean over = other == null ? null : askMutate(host, other);
                if (over != null) {
                    @SuppressWarnings("unchecked") T t = (T) (over ? host : other);
                    return t;
                }
            }
            // a forced choice of one (Equip resolving onto its only target) is not a question on Arena
            if (!isOptional && delayedReveal == null && optionList.size() == 1) return optionList.get(0);
            boolean allPlayers = true;
            for (T t : optionList) allPlayers &= t instanceof Player;
            if (allPlayers) {
                List<Player> players = new ArrayList<>();
                for (T t : optionList) players.add((Player) t);
                Player p = askSelectPlayer(players, isOptional, title, sa == null ? null : sa.getHostCard());
                if (p == null && !isOptional) return super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, relatedPlayer, params);
                @SuppressWarnings("unchecked") T t = (T) p;
                return t;
            }
            List<Card> cards = new ArrayList<>();
            for (T t : optionList) {
                if (!(t instanceof Card c)) return super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, relatedPlayer, params);
                cards.add(c);
            }
            int prompt = promptFor(title);
            CardCollection chosen = askSelectCards(cards, isOptional ? 0 : 1, 1, com.wizards.mtga.gre.SelectionContext.SelectionContext_Resolution,
                    prompt == 0 ? PROMPT_CHOOSE_CARD : prompt, null, sa == null ? null : sa.getHostCard());
            if (chosen.isEmpty()) return isOptional ? null : super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, relatedPlayer, params);
            @SuppressWarnings("unchecked") T t = (T) chosen.get(0);
            return t;
        }
    }
}
