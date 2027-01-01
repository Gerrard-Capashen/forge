package forge.mtga.peer;

import com.google.gson.JsonObject;
import forge.StaticData;
import forge.card.ColorSet;
import forge.deck.CardPool;
import forge.deck.Deck;
import forge.deck.DeckFormat;
import forge.deck.DeckSection;
import forge.deck.io.DeckSerializer;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeConstants;
import forge.model.FModel;
import forge.mtga.forge.CardDb;
import forge.mtga.forge.ForgeMatch;
import forge.util.FileSection;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Random;
import java.util.regex.Pattern;

final class CommanderDecks {
    private static final List<DeckSection> SECTIONS =
            List.of(DeckSection.Main, DeckSection.Commander, DeckSection.Sideboard);
    private static final Pattern ARENA_CARD = Pattern.compile(
            "^(\\d+)x?\\s+(.+?)(?:\\s+\\(([A-Za-z0-9]+)\\)\\s+(\\S+))?$");
    private final CardDb db;
    private List<Choice> presets;

    CommanderDecks(CardDb db) { this.db = db; }

    record Choice(String name, Map<String, Integer> main, Map<String, Integer> command,
                  Map<String, Integer> side, String companion, Map<String, Integer> printings) {
        Choice(String name, Map<String, Integer> main, Map<String, Integer> command, Map<String, Integer> side, String companion) {
            this(name, main, command, side, companion, Map.of());
        }

        private Contents contents() { return new Contents(main, command, side, companion); }
        ForgeMatch.Seat seat(String player) {
            return new ForgeMatch.Seat(player, main, printings, side, companion, List.copyOf(command.keySet()));
        }

        String description() {
            int colors = 0;
            for (String card : command.keySet()) colors |= lookup(card).getRules().getColorIdentity().getColor();
            var identity = ColorSet.fromMask(colors).toEnumSet();
            return name + " | " + String.join(" / ", command.keySet()) + " | "
                    + (identity.isEmpty() ? "Colorless" : identity) + " | Valid";
        }
    }

    private record Contents(Map<String, Integer> main, Map<String, Integer> command,
                            Map<String, Integer> side, String companion) {}

    synchronized List<Choice> presets() {
        if (presets != null) return presets;
        var valid = new ArrayList<Choice>();
        File[] files = new File(ForgeConstants.COMMANDER_PRECON_DIR).listFiles((dir, file) -> file.endsWith(".dck"));
        if (files != null) for (File file : files) {
            try { valid.add(fromFile(file.toPath())); }
            catch (IOException | IllegalArgumentException ignored) { /* Omit unsupported presets. */ }
        }
        valid.sort(Comparator.comparing(Choice::name));
        return presets = List.copyOf(valid);
    }

    static List<Choice> randomPresets(List<Choice> pool, List<Choice> selected, int count, Random random) {
        if (count == 0) return List.of();
        if (pool.isEmpty()) throw new IllegalArgumentException("No compatible Forge Commander presets are available for random AI decks.");
        var candidates = new ArrayList<>(pool);
        Collections.shuffle(candidates, random);
        var used = new HashSet<Contents>();
        var choices = new ArrayList<Choice>();
        // Prefer all unique random choices, then prefer decks not explicitly selected at the table.
        var fixed = new HashSet<>(selected.stream().map(Choice::contents).toList());
        for (boolean includeFixed : new boolean[]{false, true}) {
            for (Choice candidate : candidates) {
                var contents = candidate.contents();
                if ((!includeFixed && fixed.contains(contents)) || !used.add(contents)) continue;
                choices.add(candidate);
                if (choices.size() == count) return choices;
            }
        }
        while (choices.size() < count) choices.add(candidates.get(random.nextInt(candidates.size())));
        return choices;
    }

    Choice fromFile(Path path) throws IOException {
        if (Files.size(path) > 65536) throw new IllegalArgumentException("Deck file exceeds 64 KiB");
        return fromText(Files.readString(path));
    }

    Choice fromText(String text) {
        var lines = new java.util.ArrayList<>(text.lines().toList());
        if (!lines.isEmpty()) lines.set(0, lines.get(0).replaceFirst("^\uFEFF", ""));
        var sections = new java.util.TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
        sections.putAll(FileSection.parseSections(lines));
        Deck parsed = DeckSerializer.fromSections(sections);
        if (parsed == null) throw new IllegalArgumentException("Choose a Forge .dck file with metadata and a Commander section");
        for (String section : sections.keySet()) {
            DeckSection type = DeckSection.smartValueOf(section);
            if (type != null && !SECTIONS.contains(type) && !sections.get(section).isEmpty())
                throw new IllegalArgumentException("This lobby cannot import the " + section + " deck section");
        }
        var piles = new java.util.ArrayList<Map<String, Integer>>();
        var printings = new LinkedHashMap<String, Integer>();
        for (DeckSection section : SECTIONS) {
            var rows = sections.getOrDefault(section.name(), List.of());
            var requests = CardPool.processCardList(rows);
            int expected = requests.stream().mapToInt(card -> count(card.getRight())).sum();
            var counts = new LinkedHashMap<String, Integer>();
            for (var entry : CardPool.fromCardList(rows))
                counts.merge(entry.getKey().getName(), entry.getValue(), Integer::sum);
            if (counts.values().stream().mapToInt(Integer::intValue).sum() != expected)
                throw new IllegalArgumentException("Unrecognized card or printing in the " + section + " section");
            for (var row : requests) {
                String spec = row.getLeft();
                if (forge.card.CardDb.CardRequest.fromString(spec).edition == null) continue;
                var card = StaticData.instance().getCommonCards().getCard(spec);
                if (card != null) rememberPrinting(printings, card.getName(), db.printingId(card.getName(), card.getEdition(), card.getCollectorNumber()));
            }
            piles.add(counts);
        }
        return validate(new Choice(parsed.getName(), piles.get(0), piles.get(1), piles.get(2), null, printings));
    }

    Choice fromSaved(JsonObject saved) {
        if (saved == null) throw new IllegalArgumentException("That saved deck is no longer in this collection. Refresh the list.");
        var deck = saved.getAsJsonObject("Deck");
        var printings = new LinkedHashMap<String, Integer>();
        var main = savedPile(deck, "MainDeck", printings);
        var side = savedPile(deck, "Sideboard", printings);
        var companion = savedPile(deck, "Companions", printings);
        var command = savedPile(deck, "CommandZone", printings);
        if (companion.values().stream().mapToInt(Integer::intValue).sum() > 1)
            throw new IllegalArgumentException("Only one companion is allowed");
        return validate(new Choice(saved.getAsJsonObject("Summary").get("Name").getAsString(),
                main, command, side, companion.keySet().stream().findFirst().orElse(null), printings));
    }

    boolean hasCommander(JsonObject saved) {
        var zone = saved.getAsJsonObject("Deck").getAsJsonArray("CommandZone");
        return zone != null && !zone.isEmpty();
    }

    Choice fromArena(String text) {
        var main = new LinkedHashMap<String, Integer>();
        var command = new LinkedHashMap<String, Integer>();
        var side = new LinkedHashMap<String, Integer>();
        var printings = new LinkedHashMap<String, Integer>();
        Map<String, Integer> pile = null;
        String companion = null;
        boolean companionSection = false;
        for (String raw : text.replaceFirst("^\uFEFF", "").lines().toList()) {
            String line = raw.strip();
            if (line.isEmpty()) continue;
            switch (line.toLowerCase(java.util.Locale.ROOT)) {
                case "commander", "commanders" -> { pile = command; companionSection = false; continue; }
                case "deck" -> { pile = main; companionSection = false; continue; }
                case "sideboard" -> { pile = side; companionSection = false; continue; }
                case "companion" -> { companionSection = true; continue; }
            }
            var row = ARENA_CARD.matcher(line);
            if ((!companionSection && pile == null) || !row.matches())
                throw new IllegalArgumentException("Expected Arena Commander and Deck headings and card lines such as 1 Plains (DMU) 262.");
            int quantity = count(Integer.parseInt(row.group(1)));
            String title = row.group(2).strip();
            // Arena exports double-faced cards with both titles, while Forge resolves rules from the front.
            PaperCard card = lookup(title);
            int split = title.indexOf(" // ");
            if (card == null && split > 0) {
                var front = lookup(title.substring(0, split));
                var back = front == null ? null : front.getRules().getOtherPart();
                if (back != null && back.getName().equalsIgnoreCase(title.substring(split + 4))) card = front;
            }
            if (card == null) throw new IllegalArgumentException("Forge does not recognize " + label(title, "card"));
            String name = available(card.getName()).getName();
            rememberPrinting(printings, name, db.printingId(name, row.group(3), row.group(4)));
            if (companionSection) {
                if (quantity != 1 || companion != null) throw new IllegalArgumentException("Only one companion is allowed");
                companion = name;
            } else {
                pile.merge(name, quantity, Math::addExact);
            }
        }
        return validate(new Choice("Imported Arena deck", main, command, side, companion, printings));
    }

    private Map<String, Integer> savedPile(JsonObject deck, String section, Map<String, Integer> printings) {
        var pile = new LinkedHashMap<String, Integer>();
        if (deck.has(section)) for (var item : deck.getAsJsonArray(section)) {
            var card = item.getAsJsonObject();
            int grp = card.get("cardId").getAsInt();
            String name = db.name(grp);
            if (name == null) throw new IllegalArgumentException("Missing card data for Arena group ID " + grp);
            rememberPrinting(printings, name, grp);
            pile.merge(name, count(card.get("quantity").getAsInt()), Math::addExact);
        }
        return pile;
    }

    private void rememberPrinting(Map<String, Integer> printings, String name, int id) {
        int primary = db.primaryPrinting(id);
        if (db.isDeckPrinting(primary) && name.equalsIgnoreCase(db.name(primary))) printings.putIfAbsent(name, primary);
    }

    Choice validate(Choice choice) {
        String name = label(choice.name(), "Deck");
        Deck deck = new Deck(name);
        Map<String, Integer> main = add(deck, DeckSection.Main, choice.main());
        Map<String, Integer> command = add(deck, DeckSection.Commander, choice.command());
        Map<String, Integer> side = add(deck, DeckSection.Sideboard, choice.side());
        if (command.values().stream().anyMatch(n -> n != 1))
            throw new IllegalArgumentException("Every commander must appear exactly once");
        String companion = choice.companion();
        if (companion != null) {
            companion = available(companion).getName();
            deck.getOrCreate(DeckSection.Sideboard).add(lookup(companion), 1);
        }
        String problem = DeckFormat.Commander.getDeckConformanceProblem(deck);
        if (problem != null) throw new IllegalArgumentException("Commander deck " + problem);
        var format = FModel.getFormats().get("Commander");
        for (DeckSection section : SECTIONS) for (var entry : deck.getOrCreate(section))
            if (format != null && !format.getFilterRules().test(entry.getKey()))
                throw new IllegalArgumentException("Commander format does not allow " + entry.getKey().getName());
        var printings = new LinkedHashMap<String, Integer>();
        if (choice.printings() != null) {
            var cards = new HashSet<>(main.keySet());
            cards.addAll(command.keySet());
            cards.addAll(side.keySet());
            if (companion != null) cards.add(companion);
            for (String card : cards) {
                Integer id = choice.printings().get(card);
                if (id != null) rememberPrinting(printings, card, id);
            }
        }
        return new Choice(name, main, command, side, companion, Map.copyOf(printings));
    }

    private Map<String, Integer> add(Deck deck, DeckSection section, Map<String, Integer> cards) {
        if (cards == null || cards.size() > 500) throw new IllegalArgumentException("Invalid deck section");
        var out = new LinkedHashMap<String, Integer>();
        cards.forEach((name, quantity) -> {
            var card = available(name);
            int n = count(quantity);
            out.merge(card.getName(), n, Math::addExact);
            deck.getOrCreate(section).add(card, n);
        });
        return java.util.Collections.unmodifiableMap(out);
    }

    private PaperCard available(String name) {
        PaperCard card = lookup(name);
        if (card == null) throw new IllegalArgumentException("Forge does not recognize " + label(name, "card"));
        if (db.grpId(card.getName()) == 0)
            throw new IllegalArgumentException("Arena card data is missing for " + card.getName());
        return card;
    }

    private static PaperCard lookup(String name) { return StaticData.instance().getCommonCards().getUniqueByName(name); }

    private static int count(int n) {
        if (n < 1 || n > 500) throw new IllegalArgumentException("Card quantity must be between 1 and 500");
        return n;
    }

    static String label(String value, String fallback) {
        if (value == null || value.isBlank()) return fallback;
        String result = value.strip();
        if (result.length() > 120 || result.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Name must contain at most 120 printable characters");
        return result;
    }
}
