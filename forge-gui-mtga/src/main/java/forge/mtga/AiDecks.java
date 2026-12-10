package forge.mtga;

import forge.deck.CardArchetypeLDAGenerator;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.deck.DeckgenUtil;
import forge.deck.io.Archetype;
import forge.deck.io.DeckSerializer;
import forge.game.GameFormat;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeConstants;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Predicate;

/**
 * Decks for the Forge AI in Front Door matches. {@code -Dmtga.aideck=} a .dck path, a precon name from
 * res/quest/precons ("MTGA Chaos and Mayhem"), or "random" (default: a random "MTGA ..." precon, whose cards all
 * exist in the client).
 */
public final class AiDecks {
    private static final Random RND = new Random();

    private AiDecks() { }

    /** {@code companion}: the deck's companion card (Forge name) or null; a match does not play it yet. */
    public record Choice(String name, Map<String, Integer> cards, String companion, List<String> commanders, List<String> schemes, int life) {
        /** {@code schemes}: the AI's scheme deck (Archenemy); {@code life}: its starting life, 0 = what the rules give. */
        public Choice(String name, Map<String, Integer> cards) { this(name, cards, null, List.of(), List.of(), 0); }
        public Choice(String name, Map<String, Integer> cards, String companion) { this(name, cards, companion, List.of(), List.of(), 0); }
        public Choice(String name, Map<String, Integer> cards, String companion, List<String> commanders) { this(name, cards, companion, commanders, List.of(), 0); }
    }

    /**
     * A Brawl deck for the AI: Forge's Commander deck builder around a random legendary commander the client has, 99 cards. Of 60 tries the one
     * missing the fewest cards wins; its missing cards become basic lands. {@code onClient}: the cards the deck may hold (the client has them and,
     * for a queue, the format allows them).
     */
    public static Choice brawl(Predicate<String> onClient) { return commander(onClient, "Brawl"); }

    /**
     * The same for a format named {@code label} (Brawl, Commander): the commander and the cards it is built from are drawn from
     * {@code onClient} up front, so one deck is built (Forge's generic Commander generator draws from every card Forge has: against
     * Brawl's Arena-only pool a third of each deck was missing, and 60 such decks took long enough for the client to give up on joining).
     */
    public static Choice commander(Predicate<String> onClient, String label) {
        boolean brawl = !forge.mtga.fd.ForgeFormats.COMMANDER.equals(label);
        java.util.function.Predicate<forge.card.CardRules> aiCanPlay = forge.deck.generation.DeckGeneratorBase.AI_CAN_PLAY;
        List<PaperCard> pool = new ArrayList<>();
        for (PaperCard pc : forge.model.FModel.getMagicDb().getCommonCards().getUniqueCards()) {
            if (onClient.test(pc.getName()) && aiCanPlay.test(pc.getRules())) pool.add(pc);
        }
        List<PaperCard> leaders = new ArrayList<>();
        for (PaperCard pc : pool) if (brawl ? pc.getRules().canBeBrawlCommander() : pc.getRules().canBeCommander()) leaders.add(pc);
        if (leaders.isEmpty()) throw new IllegalStateException("no " + label + " commander the client can show");
        forge.deck.DeckFormat format = forge.deck.DeckFormat.Commander;      // 99 cards + the commander (Forge's Brawl format is 59 + 1)
        Choice best = null;
        int bestMissing = Integer.MAX_VALUE;
        for (int i = 0; i < 5 && bestMissing > 0; i++) {
            PaperCard leader = leaders.get(RND.nextInt(leaders.size()));
            forge.card.ColorSet identity = leader.getRules().getColorIdentity();
            java.util.function.Predicate<forge.card.CardRules> colors = new forge.deck.generation.DeckGeneratorBase.MatchColorIdentity(identity)
                    .or(forge.deck.generation.DeckGeneratorBase.COLORLESS_CARDS);
            List<PaperCard> candidates = new ArrayList<>();
            for (PaperCard pc : pool) if (pc != leader && !pc.getName().equals(leader.getName()) && colors.test(pc.getRules())) candidates.add(pc);
            java.util.Collections.shuffle(candidates, RND);
            if (candidates.size() > 400) candidates = new ArrayList<>(candidates.subList(0, 400));
            Map<String, Integer> cards;
            try {
                forge.gamemodes.limited.CardThemedCommanderDeckBuilder gen = new forge.gamemodes.limited.CardThemedCommanderDeckBuilder(leader, null, candidates, true, format);
                gen.setSingleton(true);
                Deck d = new Deck();
                d.getMain().addAll(gen.getDeck(format.getMainRange().getMaximum(), true));
                cards = mainCards(d);
            } catch (RuntimeException e) {
                System.out.println("[mtga] AI " + label + " deck around " + leader.getName() + " failed: " + e);
                continue;
            }
            int total = cards.values().stream().mapToInt(Integer::intValue).sum();
            if (total != 99) {      // the builder fills up with basic lands; trim or pad to exactly 99
                cards = fitTo99(cards, identity);
                if (cards == null) continue;
            }
            int missing = 0;
            for (Map.Entry<String, Integer> e : cards.entrySet()) if (!onClient.test(e.getKey())) missing += e.getValue();
            if (missing < bestMissing) {
                bestMissing = missing;
                best = new Choice(leader.getName() + " (" + label + ")", cards, null, List.of(leader.getName()));
            }
        }
        if (best == null) throw new IllegalStateException("no " + label + " deck the client can show");
        if (bestMissing > 0) System.out.println("[mtga] AI " + label + " deck " + best.name() + ": " + bestMissing + " cards not on the client -> basic lands");
        return new Choice(best.name(), replaceMissing(best.cards(), onClient), null, best.commanders());
    }

    /** A commander deck's main cards at exactly 99: basic lands of the commander's colors added or taken away; null if that can't be done. */
    private static Map<String, Integer> fitTo99(Map<String, Integer> cards, forge.card.ColorSet identity) {
        Map<String, Integer> out = new LinkedHashMap<>(cards);
        int total = out.values().stream().mapToInt(Integer::intValue).sum();
        List<String> basics = new ArrayList<>();
        String[] names = {"Plains", "Island", "Swamp", "Mountain", "Forest"};
        byte[] masks = forge.card.mana.ManaAtom.MANACOLORS;      // W U B R G, in the order of names
        for (int i = 0; i < names.length; i++) if (identity.hasAnyColor(masks[i])) basics.add(names[i]);
        if (basics.isEmpty()) basics.add("Wastes");
        for (int i = 0; total < 99; i++, total++) out.merge(basics.get(i % basics.size()), 1, Integer::sum);
        while (total > 99) {
            String cut = null;
            for (String b : names) if (out.getOrDefault(b, 0) > 0 && (cut == null || out.get(b) > out.get(cut))) cut = b;
            if (cut == null) return null;
            if (out.merge(cut, -1, Integer::sum) == 0) out.remove(cut);
            total--;
        }
        return out;
    }

    public static Choice pick(String spec) {
        File precons = new File(ForgeConstants.QUEST_PRECON_DIR);
        File f = null;
        if (spec != null && !spec.isBlank() && !spec.equalsIgnoreCase("random")) {
            f = new File(spec);
            if (!f.isFile()) f = new File(precons, spec.endsWith(".dck") ? spec : spec + ".dck");
            if (!f.isFile()) {
                System.out.println("[mtga] AI deck '" + spec + "' not found; using a random MTGA precon");
                f = null;
            }
        }
        if (f == null) {
            File[] all = precons.listFiles((d, n) -> n.startsWith("MTGA ") && n.endsWith(".dck"));
            if (all == null || all.length == 0) all = precons.listFiles((d, n) -> n.endsWith(".dck"));
            if (all == null || all.length == 0) throw new IllegalStateException("no precons in " + precons);
            Arrays.sort(all);
            f = all[RND.nextInt(all.length)];
        }
        Deck d = DeckSerializer.fromFile(f);
        Map<String, Integer> cards = mainCards(d);
        String name = d.getName() == null ? f.getName().replace(".dck", "") : d.getName();
        return new Choice(name.replaceFirst("^MTGA ", ""), cards);
    }

    /** A random built-in deck of the format (DefaultDecks) that {@code playable} accepts; null if there is none. */
    public static Choice fromDefaults(String format, Predicate<DefaultDecks.Entry> playable) {
        List<DefaultDecks.Entry> ok = new ArrayList<>();
        for (DefaultDecks.Entry e : DefaultDecks.botPool(format == null ? "" : format)) if (playable.test(e)) ok.add(e);
        if (ok.isEmpty()) return null;
        DefaultDecks.Entry d = ok.get(RND.nextInt(ok.size()));
        return new Choice(d.name() + " (" + d.format() + ")", d.main(), d.companion());
    }

    /**
     * A deck for the AI in a Forge format, made only of cards the client can show: Forge's archetype generator
     * (res/deckgendecks) first, keeping the try with the fewest cards the client lacks and replacing those by basic
     * lands; a random color deck from the format's cards on the client if the format has no archetypes.
     */
    public static Choice forFormat(GameFormat format, Predicate<String> onClient) {
        String key = format.getName();
        try {
            if (!CardArchetypeLDAGenerator.ldaArchetypes.containsKey(key)) CardArchetypeLDAGenerator.initializeFormat(key);
            List<Archetype> archetypes = CardArchetypeLDAGenerator.ldaArchetypes.get(key);
            Choice best = null;
            int bestMissing = Integer.MAX_VALUE;
            for (int i = 0; archetypes != null && !archetypes.isEmpty() && i < 20 && bestMissing > 0; i++) {
                Archetype a = archetypes.get(RND.nextInt(archetypes.size()));
                Map<String, Integer> cards = mainCards(DeckgenUtil.buildLDACArchetypeDeck(a, format, true));
                int missing = 0;
                for (Map.Entry<String, Integer> e : cards.entrySet()) if (!onClient.test(e.getKey())) missing += e.getValue();
                if (missing < bestMissing) {
                    bestMissing = missing;
                    best = new Choice(a.getName() + " (" + key + ")", cards);
                }
            }
            if (best != null && bestMissing <= 12) {
                if (bestMissing > 0) System.out.println("[mtga] AI deck " + best.name() + ": " + bestMissing + " cards not on the client -> basic lands");
                return new Choice(best.name(), replaceMissing(best.cards(), onClient));
            }
        } catch (Exception e) {
            System.out.println("[mtga] AI archetype deck for " + key + " failed: " + e);
        }
        Deck d = DeckgenUtil.getRandomColorDeck(format.getFilterRules().and(pc -> onClient.test(pc.getName())), true);
        return new Choice("Random " + key, mainCards(d));
    }

    private static Map<String, Integer> mainCards(Deck d) {
        Map<String, Integer> cards = new LinkedHashMap<>();
        for (Map.Entry<PaperCard, Integer> e : d.getOrCreate(DeckSection.Main)) cards.merge(e.getKey().getName(), e.getValue(), Integer::sum);
        return cards;
    }

    /** Cards the client lacks become copies of the deck's most common basic land (Wastes if it has none). */
    private static Map<String, Integer> replaceMissing(Map<String, Integer> cards, Predicate<String> onClient) {
        Map<String, Integer> out = new LinkedHashMap<>();
        int missing = 0;
        String basic = null;
        for (Map.Entry<String, Integer> e : cards.entrySet()) {
            if (!onClient.test(e.getKey())) { missing += e.getValue(); continue; }
            out.put(e.getKey(), e.getValue());
            boolean isBasic = e.getKey().matches("Plains|Island|Swamp|Mountain|Forest");
            if (isBasic && (basic == null || e.getValue() > out.get(basic))) basic = e.getKey();
        }
        if (missing > 0) out.merge(basic == null ? "Wastes" : basic, missing, Integer::sum);
        return out;
    }

    /** Names of all precons (for logs / docs). */
    public static List<String> names() {
        File[] all = new File(ForgeConstants.QUEST_PRECON_DIR).listFiles((d, n) -> n.endsWith(".dck"));
        List<String> out = new ArrayList<>();
        if (all != null) for (File f : all) out.add(f.getName().replace(".dck", ""));
        return out;
    }
}
