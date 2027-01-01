package forge.mtga.forge;

import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.deck.CardPool;
import forge.player.GamePlayerUtil;
import forge.game.event.GameEvent;
import com.google.common.eventbus.AllowConcurrentEvents;
import com.google.common.eventbus.Subscribe;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One Forge game shared by the Match Door sessions of its human seats: a human against Forge's AI (one
 * {@link ForgeBackend}) or two humans (two backends, one per client). Each backend sees itself as client seat 1 and its
 * opponent as seat 2, so nothing in the GRE seat numbering depends on which Forge player a client is.
 * The game thread starts once every human seat has connected.
 */
public final class ForgeMatch {
    /** What a seat plays: display name, deck by Forge card name, the printings the player chose (card name -> GrpId). */
    public record Seat(String name, Map<String, Integer> deck, Map<String, Integer> overrides, Map<String, Integer> sideboard, String companion, List<String> commanders, List<String> schemes, int life) {
        /** {@code schemes}: a scheme deck (Forge names) makes the seat the Archenemy. */
        public Seat(String name, Map<String, Integer> deck, Map<String, Integer> overrides, Map<String, Integer> sideboard, String companion, List<String> commanders) { this(name, deck, overrides, sideboard, companion, commanders, List.of(), 0); }
        /** {@code life}: the seat's starting life, 0 = what the rules give. */
        public Seat(String name, Map<String, Integer> deck, Map<String, Integer> overrides, Map<String, Integer> sideboard, String companion, List<String> commanders, List<String> schemes) { this(name, deck, overrides, sideboard, companion, commanders, schemes, 0); }
        /** {@code commanders}: the deck's command zone cards (a Brawl deck's commander), Forge names. */
        public Seat(String name, Map<String, Integer> deck, Map<String, Integer> overrides, Map<String, Integer> sideboard, String companion) { this(name, deck, overrides, sideboard, companion, List.of()); }
        public Seat(String name, Map<String, Integer> deck, Map<String, Integer> overrides, Map<String, Integer> sideboard) { this(name, deck, overrides, sideboard, null); }
        public Seat(String name, Map<String, Integer> deck, Map<String, Integer> overrides) { this(name, deck, overrides, Map.of(), null); }
    }

    /** The commanders (Forge names) a seat plays, empty if it has none or is not seated yet. */
    public List<String> commanders(int seat) {
        Seat s = seats[seat];
        return s == null || s.commanders() == null ? List.of() : s.commanders();
    }

    /** Games a seat must win to take the match: 1 = a single game, 2 = best of three (the human sideboards between games). */
    private int gamesToWin = 1;

    public void setGamesToWin(int n) { gamesToWin = Math.max(1, n); }

    int gamesToWin() { return gamesToWin; }

    private boolean momir;

    /** Momir Basic: both seats play their basic lands with Momir Vig's avatar (the {X}, discard a card: random creature token ability) in the command zone. */
    public void setMomir(boolean on) { momir = on; }

    private boolean commanderGame;

    /** Commander (EDH) rather than Brawl for decks with a commander: 40 life and 21 commander damage. */
    public void setCommanderGame(boolean on) { commanderGame = on; }

    /** The Momir Basic avatar card (a Forge variant card), null if Forge lacks it. */
    public static final String MOMIR_AVATAR = forge.mtga.Archenemy.MOMIR_AVATAR;

    private int firstSeat = -1;

    /** The first game's starting player: seat 0 or 1 (a challenge's "play first" setting), -1 = the coin toss decides. */
    public void setFirstSeat(int seat) { firstSeat = seat; }

    /** Game thread: the player the settings make the first game's starter, null when the coin toss decides. */
    Player forcedStarter() { return firstSeat < 0 || game == null || firstSeat >= game.getPlayers().size() ? null : game.getPlayers().get(firstSeat); }

    private final CardDb db;
    private final String matchId;
    private final Seat[] seats;
    private final ForgeBackend[] humans;     // null = Forge AI
    private final String[] aiNames;
    private final AiPacing aiPacing;
    private final AiActionPacer pacer;
    private Thread thread;
    private volatile Game game;
    private boolean hostingStopped;

    public ForgeMatch(CardDb db, String matchId) {
        this(db, matchId, 2, null);
    }

    private ForgeMatch(CardDb db, String matchId, int count, AiPacing aiPacing) {
        seats = new Seat[count];
        humans = new ForgeBackend[count];
        aiNames = new String[count];
        this.db = db;
        this.matchId = matchId;
        this.aiPacing = aiPacing;
        pacer = aiPacing == null || aiPacing == AiPacing.Instant ? null : new AiActionPacer(aiPacing);
    }

    public record Occupant(int lobbySlot, String participantId, Seat deck, boolean human, String aiProfile) {
        public Occupant(int lobbySlot, String participantId, Seat deck, boolean human) {
            this(lobbySlot, participantId, deck, human, null);
        }

        public Occupant {
            if (lobbySlot < 1 || lobbySlot > 4 || participantId == null || participantId.isBlank()
                    || deck == null || deck.deck() == null || deck.deck().isEmpty() || human && aiProfile != null)
                throw new IllegalArgumentException("Invalid match occupant");
            deck = new Seat(deck.name(), Map.copyOf(deck.deck()), Map.copyOf(deck.overrides()),
                    Map.copyOf(deck.sideboard()), deck.companion(), List.copyOf(deck.commanders()),
                    List.copyOf(deck.schemes()), deck.life());
        }
    }

    private List<Occupant> roster;
    private final java.util.Set<ForgeBackend> connected = new java.util.HashSet<>();

    /** Direct experimental setup. Missing lobby slots are omitted; seat IDs are roster indices plus one. */
    public static ForgeMatch multiplayer(CardDb db, String matchId, List<Occupant> occupants) {
        return multiplayer(db, matchId, occupants, AiPacing.Instant);
    }

    public static ForgeMatch multiplayer(CardDb db, String matchId, List<Occupant> occupants, AiPacing aiPacing) {
        List<Occupant> ordered = occupants.stream().sorted(java.util.Comparator.comparingInt(Occupant::lobbySlot)).toList();
        if (ordered.size() < 2 || ordered.size() > 4 || ordered.stream().noneMatch(Occupant::human)
                || ordered.stream().map(Occupant::lobbySlot).distinct().count() != ordered.size()
                || ordered.stream().map(Occupant::participantId).distinct().count() != ordered.size())
            throw new IllegalArgumentException("Expected two to four unique occupied slots and at least one human");
        ForgeMatch room = new ForgeMatch(db, matchId, ordered.size(), java.util.Objects.requireNonNull(aiPacing));
        room.roster = ordered;
        room.setCommanderGame(true);
        for (int i = 0; i < ordered.size(); i++) {
            Occupant occupant = ordered.get(i);
            if (occupant.human()) new ForgeBackend(db, room, i, occupant.deck());
            else room.addAi(i, occupant.deck(), occupant.deck().name());
        }
        return room;
    }

    public List<Occupant> roster() { return roster; }

    public ForgeBackend humanController(int logicalSeat) {
        return humans[logicalSeat - 1];
    }

    public String matchId() { return matchId; }

    boolean usesSharedPresentation() { return aiPacing != null; }

    private void publish(GameEvent event) {
        long revision = pacer == null ? 0 : pacer.revision();
        for (ForgeBackend backend : humans) if (backend != null) {
            backend.publishGameEvent(event);
        }
        if (pacer == null || game.getAge() != GameStage.Play || Thread.currentThread() != thread
                || game.isGameOver() || Thread.holdsLock(game)) return;
        var action = pacer.classify(game, event, this::stackVisible);
        if (action == null) return;
        for (ForgeBackend backend : humans) if (backend != null
                && (backend.hasPendingHostedDecision()
                    || backend.concedeAsked() && backend.player() != null && !backend.player().hasLost())) return;
        // All recipients were updated before this point. No session lock or event-subscriber monitor
        // is held while waiting, and the game thread cannot publish another action ahead of this one.
        pacer.pause(action, revision);
    }

    private boolean stackVisible(forge.game.spellability.SpellAbilityStackInstance item) {
        for (ForgeBackend backend : humans) {
            if (backend != null && backend.hasVisibleStackItem(item)) return true;
        }
        return false;
    }

    synchronized void addHuman(int index, ForgeBackend backend, Seat seat) {
        requireUnoccupied(index);
        humans[index] = backend;
        seats[index] = seat;
        maybeStart();
    }

    public synchronized void addAi(int index, Seat seat, String name) {
        requireUnoccupied(index);
        seats[index] = seat;
        aiNames[index] = name == null ? "Forge AI" : name;
        maybeStart();
    }

    private void requireUnoccupied(int index) {
        if (thread != null || seats[index] != null) throw new IllegalStateException("Seat already occupied: " + index);
    }

    private int humanSeats() { return (int) java.util.Arrays.stream(humans).filter(java.util.Objects::nonNull).count(); }

    /** A human seat's client sent its ConnectReq (reconnects are not supported yet). */
    synchronized void ready(ForgeBackend b) {
        if (indexOf(b) < 0) throw new IllegalArgumentException("Unregistered controller");
        connected.add(b);
        maybeStart();
    }

    /** Both seats are defined and every human seat's client has connected. */
    private void maybeStart() {
        if (hostingStopped || thread != null || java.util.Arrays.stream(seats).anyMatch(java.util.Objects::isNull) || humanSeats() == 0 || connected.size() < humanSeats()) return;
        thread = new Thread(this::run, "forge-game");
        thread.setDaemon(true);
        thread.start();
    }

    /** Unwinds the game thread out of a pending decision once a concession has ended the game ({@link #run} sends the result). */
    static final class Conceded extends RuntimeException {
        Conceded() { super("a player conceded", null, false, false); }
    }

    /**
     * A client conceded: the game ends now, not when that player is next asked something. The other human seats' pending
     * decisions wake up and apply it on the game thread ({@link #applyConcessions}); with the AI the next game event does.
     */
    void conceded(ForgeBackend b) {
        if (pacer != null) pacer.cancelWait();
        System.out.println("[mtga] seat " + indexOf(b) + " concedes");
        for (ForgeBackend o : humans) if (o != null && o != b) o.wakeConcede();
    }

    /** Game thread: every seat that asked to concede loses now. True if that ended something just now. */
    private boolean applyingConcessions;

    boolean applyConcessions() {
        Game g = game;
        if (g == null || applyingConcessions || g.isGameOver()) return false;
        applyingConcessions = true;
        try {
            boolean any = false;
            for (ForgeBackend b : humans) {
                if (b != null && b.concedeAsked() && b.player() != null && !b.player().conceded()
                        && (!b.isHosted() || !b.player().hasLost()) && !b.defersHostedConcession()) {
                    b.player().concede();
                    any = true;
                }
            }
            if (any) {
                g.getAction().checkGameOverCondition();
                if (!g.isGameOver()) {
                    for (ForgeBackend b : humans) if (b != null && b.isHosted()) b.publishHostedLoss();
                }
            }
            return g.isGameOver();
        } finally {
            applyingConcessions = false;
        }
    }

    void refreshHostedViews() {
        for (ForgeBackend b : humans) if (b != null) b.refreshHostedView();
        publishDecisionStatus();
    }

    /** Serialized on the game thread, with a separate cyclic projection for each viewer. */
    void publishDecisionStatus() {
        if (roster == null || roster.size() < 3) return;
        int[] status = new int[humans.length];
        for (int i = 0; i < humans.length; i++)
            if (humans[i] != null) status[i] = humans[i].publicDecisionStatus();
        for (ForgeBackend viewer : humans)
            if (viewer != null) viewer.sendDecisionStatus(status);
    }

    void wakeHostedViews() {
        if (pacer != null) pacer.cancelWait();
        wakeDecisionStatus();
    }

    void wakeDecisionStatus() {
        for (ForgeBackend b : humans) if (b != null) b.wakeHostedView();
    }

    /** Stop the authoritative game explicitly, independent of any participant's attachment. */
    public void stopHostedGame() {
        Thread gameThread;
        synchronized (this) {
            hostingStopped = true;
            gameThread = thread;
        }
        if (pacer != null) pacer.cancelWait();
        if (gameThread != null) gameThread.interrupt();
        for (ForgeBackend b : humans) if (b != null) b.closeHostedSeat();
    }

    /** A client left: wake every other human seat's pending decision so the game ends instead of waiting for them. */
    void seatLeft(ForgeBackend leaving) {
        for (ForgeBackend b : humans) if (b != null && b != leaving) b.wake();
    }

    /**
     * A client's UI message: emotes (OnChat) and pet gestures (OnGenericEvent) go to the other human seat as sent. Hover and
     * select name objects by the sender's instance ids, which mean nothing to the other client, so they are dropped.
     */
    void relayUi(ForgeBackend from, com.wizards.mtga.gre.UIMessage ui) {
        if (!ui.hasOnChat() && !ui.hasOnGenericEvent()) return;
        if (ui.hasOnChat()) System.out.println("[mtga] emote '" + ui.getOnChat().getText() + "' from seat " + indexOf(from));
        for (ForgeBackend b : humans) if (b != null && b != from) b.deliverUi(from.player(), ui);
    }

    private int indexOf(ForgeBackend b) { return java.util.Arrays.asList(humans).indexOf(b); }

    boolean opponentLeft(ForgeBackend me) {
        for (ForgeBackend b : humans) if (b != null && b != me && b.isDisconnected()) return true;
        return false;
    }

    /**
     * Called by the first seat that reaches its mulligan: every human seat is asked keep or mulligan at once (the other seats get
     * their ConnectResp, opening state and question now), each client seeing the other as deciding.
     */
    private boolean mulliganOpened;

    void introduceOthers(ForgeBackend first) {
        if (mulliganOpened) return;
        mulliganOpened = true;
        for (ForgeBackend b : humans) if (b != null) setMulliganPending(b.player(), true, false);
        for (ForgeBackend b : humans) if (b != null && b != first) b.sendIntro(true);
    }

    /** A seat's mulligan question opened or closed: every human client learns it (with a diff when {@code push}). */
    void setMulliganPending(Player p, boolean on, boolean push) {
        for (ForgeBackend b : humans) if (b != null) b.setMulliganPending(p, on, push);
    }

    /**
     * Game thread: {@code chooser} (the loser of the last game) decides who plays first. The other human seat gets the
     * opening state at once, its client shows "waiting for opponent" from the chooser's pending ChooseStartingPlayerResp.
     */
    void startChoiceOpened(ForgeBackend chooser) {
        for (ForgeBackend b : humans) if (b != null) b.setStartPending(chooser.player());
        for (ForgeBackend b : humans) if (b != null && b != chooser) b.sendWaitingOpening(chooser.player());
    }

    /** The choice is made: every human client learns the pending question is gone. */
    void startChoiceClosed(ForgeBackend chooser) {
        for (ForgeBackend b : humans) if (b != null) b.clearStartPending(chooser.player());
    }

    /** The hand or mulligan count of {@code changed} moved: the other human clients see the opponent's new hand size. */
    void refreshOthers(ForgeBackend changed) {
        for (ForgeBackend b : humans) if (b != null && b != changed) b.pushDiff();
    }

    /** A best-of-three that keeps drawing ends after this many games. */
    private static final int MAX_GAMES = 5;

    /** The main deck can't fall below this when sideboarding (a 40-card draft deck vs a 60-card constructed one). */
    private static int minDeck(Map<String, Integer> deck) { return Math.min(60, deck.values().stream().mapToInt(Integer::intValue).sum()); }

    private void run() {
        try {
            runMatch();
        } catch (Throwable t) {
            if (t instanceof InterruptedException || t.getCause() instanceof InterruptedException) return;
            if (t instanceof forge.game.player.PlayerDecisionCancelled) {
                System.getLogger(ForgeMatch.class.getName()).log(System.Logger.Level.WARNING,
                        "Hosted match stopped because a player left during a decision Forge could not safely continue.");
            }
            System.out.println("[mtga] game thread died: " + t);
            t.printStackTrace(System.out);
            for (ForgeBackend b : humans) if (b != null) {
                if (b.isHosted()) b.closeHostedSeat();
                else b.matchAborted();
            }
        } finally {
            for (ForgeBackend b : humans) if (b != null) b.retireHostedSeat();
        }
    }

    private void runMatch() throws Throwable {
        // a deck with a commander makes it a Brawl game (25 life, the command zone, commander tax)
        boolean brawl = false;
        for (Seat seat : seats) brawl |= seat.commanders() != null && !seat.commanders().isEmpty();
        // a seat with a scheme deck is the Archenemy (Archenemy: Sparky); the game is a Brawl game with that variant on top
        boolean archenemy = false;
        for (Seat seat : seats) archenemy |= seat.schemes() != null && !seat.schemes().isEmpty();
        if (momir) brawl = archenemy = false;      // Momir Basic is its own game: 24 life from the avatar, no command zone cards
        GameType type = brawl ? (commanderGame && !archenemy ? GameType.Commander : GameType.Brawl) : GameType.Constructed;
        EnumSet<GameType> variants = EnumSet.of(type);
        if (archenemy) variants.add(GameType.Archenemy);
        if (momir) variants.add(GameType.MomirBasic);
        GameRules rules = new GameRules(type);
        rules.setAppliedVariants(variants);
        // the avatar copies a creature the client can draw: only cards it has a row for (Arena's own cards and the generated ones)
        if (momir) rules.setRandomCopyPool(pc -> db.grpId(pc.getName()) != 0);
        rules.setGamesPerMatch(gamesToWin * 2 - 1);
        List<RegisteredPlayer> players = new ArrayList<>();
        Map<String, Integer>[] main = new Map[seats.length];
        for (int i = 0; i < seats.length; i++) {
            main[i] = new LinkedHashMap<>(seats[i].deck());
            forge.deck.Deck deck = ForgeSmoke.deck(i == 0 ? "You" : "Opponent", seats[i].deck());
            // the sideboard is Forge's Sideboard zone in the game: Wish / Burning Wish / Learn reach "outside the game" there
            addSideboard(deck, seats[i].sideboard(), seats[i].companion());
            // a companion waits in the sideboard; Forge's Match moves it to the command zone before the first game (Player.assignCompanion)
            String companion = seats[i].companion();
            if (companion != null && !companion.isBlank()) {
                forge.item.PaperCard pc = forge.StaticData.instance().getCommonCards().getUniqueByName(companion);
                if (pc != null) deck.getOrCreate(forge.deck.DeckSection.Sideboard).add(pc, 1);
            }
            if (brawl) {
                for (String commander : seats[i].commanders()) {
                    forge.item.PaperCard pc = forge.StaticData.instance().getCommonCards().getUniqueByName(commander);
                    if (pc != null) deck.getOrCreate(forge.deck.DeckSection.Commander).add(pc, 1);
                }
            }
            boolean boss = seats[i].schemes() != null && !seats[i].schemes().isEmpty();
            List<forge.item.PaperCard> schemes = new ArrayList<>();
            if (boss) {
                for (String scheme : seats[i].schemes()) {
                    forge.item.PaperCard pc = forge.StaticData.instance().getVariantCards().getUniqueByName(scheme);
                    if (pc == null) System.out.println("[mtga] Archenemy: Forge has no scheme " + scheme);
                    else schemes.add(pc);
                }
            }
            if (momir) {
                forge.item.PaperCard avatar = forge.StaticData.instance().getVariantCards().getUniqueByName(MOMIR_AVATAR);
                if (avatar == null) throw new IllegalStateException("Forge has no card " + MOMIR_AVATAR);
                deck.getOrCreate(forge.deck.DeckSection.Avatar).add(avatar, 1);
            }
            if (roster != null) {
                String problem = forge.deck.DeckFormat.Commander.getDeckConformanceProblem(deck);
                if (problem != null) throw new IllegalStateException("Probe seat " + (i + 1) + ": " + problem);
            }
            RegisteredPlayer rp = brawl || archenemy || momir ? RegisteredPlayer.forVariants(seats.length, variants, deck, schemes, boss, null, null) : new RegisteredPlayer(deck);
            if (seats[i].life() > 0) rp.setStartingLife(seats[i].life());
            String aiProfile = roster == null ? null : roster.get(i).aiProfile();
            rp.setPlayer(humans[i] != null ? humans[i].newLobbyPlayer() : GamePlayerUtil.createAiPlayer(aiNames[i], 1, aiProfile));
            players.add(rp);
        }
        Match match = new Match(rules, players, "MTGA");

        for (int gameNo = 1; ; gameNo++) {
            Map<String, Integer> grpByName = new HashMap<>();
            for (int i = 0; i < seats.length; i++) {
                for (String n : main[i].keySet()) grpByName.put(n, db.grpId(n));
                for (String n : seats[i].sideboard().keySet()) grpByName.put(n, db.grpId(n));
                if (seats[i].companion() != null) grpByName.put(seats[i].companion(), db.grpId(seats[i].companion()));
                for (String commander : seats[i].commanders()) grpByName.put(commander, db.grpId(commander));
            }
            Game game = match.createGame();
            this.game = game;
            List<Player> logicalPlayers = players.stream().map(registered ->
                    game.getPlayers().stream().filter(p -> p.getLobbyPlayer() == registered.getPlayer())
                            .findFirst().orElseThrow()).toList();
            for (int i = 0; i < seats.length; i++) {
                if (humans[i] == null) continue;
                // the printings the viewer chose win over the opponent's for a card both play
                Map<String, Integer> view = new HashMap<>(grpByName);
                for (int j = 0; j < seats.length; j++) {
                    if (j != i && seats[j].overrides() != null) view.putAll(seats[j].overrides());
                }
                if (seats[i].overrides() != null) view.putAll(seats[i].overrides());
                Player me = logicalPlayers.get(i);
                humans[i].setDeclaredCompanion(seats[i].companion());
                humans[i].bind(game, me, logicalPlayers, view, StateSync.matchInfo(gameNo, gamesToWin, minDeck(seats[i].deck()), brawl));
            }
            if (usesSharedPresentation()) game.subscribeToEvents(new Object() {
                @Subscribe @AllowConcurrentEvents public void on(GameEvent event) { publish(event); }
            });
            game.setNoGUIUser();
            mulliganOpened = false;
            try {
                match.startGame(game);
                System.out.println("[mtga] game " + gameNo + " over");
            } catch (Throwable t) {
                if (t instanceof InterruptedException || t.getCause() instanceof InterruptedException) return;
                if (!game.isGameOver()) throw t;
                System.out.println("[mtga] game " + gameNo + " over (conceded)");     // a concession ended the game while someone was being asked
            }
            // a best of three goes on after a game concession; a match concession (or a single game) ends it
            boolean matchConceded = false;
            for (ForgeBackend b : humans) matchConceded |= b != null && b.concedeMatchAsked();
            if (!matchConceded) for (ForgeBackend b : humans) if (b != null) b.clearConcessions();
            boolean matchOver = gamesToWin <= 1 || matchConceded || match.isMatchOver() || gameNo >= MAX_GAMES;
            for (ForgeBackend b : humans) if (b != null) b.sendGameEnd(matchOver);
            if (matchOver) return;

            // every human seat sideboards at once (each client has its own timer); a seat that concedes or leaves ends the match
            Map<String, Integer>[] chosen = new Map[seats.length];
            Thread[] threads = new Thread[seats.length];
            for (int i = 0; i < seats.length; i++) {
                if (humans[i] == null) continue;
                // the sideboard is every card of the deck and sideboard that the main deck doesn't play now
                Map<String, Integer> side = new LinkedHashMap<>(seats[i].deck());
                seats[i].sideboard().forEach((n, c) -> side.merge(n, c, Integer::sum));
                main[i].forEach((n, c) -> side.merge(n, -c, Integer::sum));
                side.values().removeIf(n -> n <= 0);
                final int seat = i;
                final Map<String, Integer> curMain = main[i];
                threads[i] = new Thread(() -> {
                    chosen[seat] = humans[seat].sideboard(curMain, side);
                    if (chosen[seat] == null) seatLeft(humans[seat]);      // wake the other seat's screen
                }, "forge-sideboard-" + i);
                threads[i].setDaemon(true);
                threads[i].start();
            }
            for (Thread t : threads) if (t != null) t.join();
            boolean ended = false;
            for (int i = 0; i < seats.length; i++) ended |= humans[i] != null && chosen[i] == null;
            if (ended) {
                // a seat that is still here wins the match by forfeit
                for (int i = 0; i < seats.length; i++) if (humans[i] != null && chosen[i] != null && !humans[i].isDisconnected()) humans[i].matchWonByForfeit();
                return;
            }
            for (int i = 0; i < seats.length; i++) {
                if (humans[i] == null) continue;
                main[i] = chosen[i];
                CardPool pool = players.get(i).getDeck().getMain();
                pool.clear();
                pool.addAll(ForgeSmoke.deck("deck", chosen[i]).getMain());
                // what the main deck no longer plays is now outside the game (the companion stays there too)
                Map<String, Integer> out = new LinkedHashMap<>(seats[i].deck());
                seats[i].sideboard().forEach((n, c) -> out.merge(n, c, Integer::sum));
                chosen[i].forEach((n, c) -> out.merge(n, -c, Integer::sum));
                out.values().removeIf(n -> n <= 0);
                forge.deck.Deck d = players.get(i).getDeck();
                if (d.has(forge.deck.DeckSection.Sideboard)) d.get(forge.deck.DeckSection.Sideboard).clear();
                String companion = seats[i].companion();
                addSideboard(d, out, companion);
                if (companion != null && !companion.isBlank()) {
                    forge.item.PaperCard pc = forge.StaticData.instance().getCommonCards().getUniqueByName(companion);
                    if (pc != null) d.getOrCreate(forge.deck.DeckSection.Sideboard).add(pc, 1);
                }
            }
        }
    }

    /**
     * The seat's sideboard into the Forge deck (Forge puts it in the Sideboard zone, where Wish, Burning Wish and Learn look). One copy of
     * the companion is left out: it is added on its own (Forge moves it to the command zone).
     */
    private static void addSideboard(forge.deck.Deck deck, Map<String, Integer> sideboard, String companion) {
        if (sideboard == null) return;
        for (Map.Entry<String, Integer> e : sideboard.entrySet()) {
            int n = e.getValue() - (e.getKey().equals(companion) ? 1 : 0);
            if (n <= 0) continue;
            forge.item.PaperCard pc = forge.StaticData.instance().getCommonCards().getUniqueByName(e.getKey());
            if (pc == null) { System.out.println("[mtga] sideboard: Forge has no card " + e.getKey()); continue; }
            deck.getOrCreate(forge.deck.DeckSection.Sideboard).add(pc, n);
        }
    }
}
