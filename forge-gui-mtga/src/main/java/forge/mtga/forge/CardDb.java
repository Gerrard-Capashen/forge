package forge.mtga.forge;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Read-only view of the client's SQLite card database: GrpId &lt;-&gt; English card name, card abilities, prompts. */
public final class CardDb {
    private final File file;
    private final Map<Integer, String> nameByGrp = new HashMap<>();
    private final Map<String, Integer> grpByName = new HashMap<>();
    /** Names whose entry in {@link #grpByName} is a preferred printing: no other row may replace it. */
    private final java.util.Set<String> preferredName = new java.util.HashSet<>();
    private final Map<Integer, Integer> titleByGrp = new HashMap<>();
    private final Map<Integer, String> abilityIdsByGrp = new HashMap<>();
    private final Map<Integer, List<Ability>> abilityCache = new HashMap<>();
    private final Map<String, Integer> promptByText = new HashMap<>();
    private final Map<Integer, String> linkedTokens = new HashMap<>();
    private final Map<Integer, Integer> secondFace = new HashMap<>();
    private final Map<Integer, Integer> linkedFace = new HashMap<>();      // card grpId -> first linked face (adventure half...)
    private final Map<String, Integer> keywordAbility = new HashMap<>();   // "haste" -> 9 (static keyword abilities)
    private final Map<String, List<int[]>> tokensByName = new HashMap<>();   // name -> {grpId, power, toughness}
    private final Map<String, Integer> generatedTokens = new HashMap<>();
    private final Map<Integer, String> generatedTokenArtKeys = new HashMap<>();

    /** A collectible (primary, non-token) printing: what the Front Door's collection and formats are built from. */
    public record Printing(int grpId, String name, String expansion, String digitalSet, int artId) { }

    private final List<Printing> printings = new ArrayList<>();
    private final Map<Integer, Integer> primaryOfAlternate = new HashMap<>();   // alternate printing -> primary printing of the same card
    private final Map<Integer, Integer> primaryByTitle = new HashMap<>();       // title -> its newest primary printing
    private final Map<Integer, Integer> alternateTitles = new HashMap<>();      // alternate printing -> title of the card it is a printing of

    private final Map<Integer, Integer> artByGrp = new HashMap<>();

    /** Art id of a printing (deck box art), 0 if unknown. */
    public synchronized int artId(int grpId) {
        if (artByGrp.isEmpty()) for (Printing p : printings) artByGrp.put(p.grpId(), p.artId());
        return artByGrp.getOrDefault(grpId, 0);
    }

    /** All primary non-token printings of the client's card database. */
    public List<Printing> printings() { return printings; }

    /**
     * The primary printing of a card given any printing of it. The client only owns, legalises and plays primary rows
     * (FormatManagerUtils.IsCardLegalForFormat): a deck holding an alternate printing (a Secret Lair or showcase version, an Omenpaths
     * reskin) shows its copies as missing wildcards and "not legal in this format". Faces of two-sided and split cards, tokens and
     * cards without a primary row are returned unchanged.
     */
    public int primaryPrinting(int grpId) { return primaryOfAlternate.getOrDefault(grpId, grpId); }

    /** Every card row with a title (tokens and non-primary rows included): GrpId -> plain title. */
    public Map<Integer, String> namesByGrp() { return java.util.Collections.unmodifiableMap(nameByGrp); }

    /** One printed ability of a card: client ability id, category (1 activated, 2 triggered, 3 static, 4 spell, ...), loyalty cost, English text. */
    public record Ability(int id, int category, String loyaltyCost, String text, String modalChildIds) { }

    public static File findDatabase(File clientDir) {
        File raw = new File(clientDir, "MTGA_Data/Downloads/Raw");
        File[] files = raw.listFiles((d, n) -> n.startsWith("Raw_CardDatabase_") && n.endsWith(".mtga"));
        if (files == null || files.length == 0) throw new IllegalStateException("no Raw_CardDatabase_*.mtga in " + raw);
        return files[0];
    }

    public CardDb(File dbFile) throws Exception {
        this.file = dbFile;
        try (Connection c = connect(); Statement st = c.createStatement()) {
            // Titles: Formatted=1 is the display text and the only row for most cards; when it carries markup (the
            // Alchemy "A-" sprite) there is also a plain Formatted=0 row. Split cards are titled "Commit /// Memory".
            try (ResultSet rs = st.executeQuery(
                    "select c.GrpId, coalesce(p.Loc, f.Loc), c.IsPrimaryCard, c.IsToken, c.IsDigitalOnly, c.IsRebalanced, c.TitleId, c.AbilityIds, "
                            + "c.AbilityIdToLinkedTokenGrpId, c.Power, c.Toughness, c.LinkedFaceGrpIds, c.ExpansionCode, c.DigitalReleaseSet, c.ArtId, c.InterchangeableTitleId "
                            + "from Cards c left join Localizations_enUS p on p.LocId = c.TitleId and p.Formatted = 0 "
                            + "left join Localizations_enUS f on f.LocId = c.TitleId and f.Formatted = 1 where coalesce(p.Loc, f.Loc) is not null")) {
                while (rs.next()) {
                    int grp = rs.getInt(1);
                    String name = plainTitle(rs.getString(2));
                    nameByGrp.put(grp, name);
                    titleByGrp.put(grp, rs.getInt(7));
                    abilityIdsByGrp.put(grp, rs.getString(8));
                    String faces = rs.getString(12);
                    if (faces != null && !faces.isBlank()) {
                        linkedFace.put(grp, num(faces.split(",")[0]));
                        String[] fs = faces.split(",");
                        if (fs.length == 2) secondFace.put(grp, num(fs[1]));
                    }
                    String linked = rs.getString(9);
                    if (linked != null && !linked.isBlank()) linkedTokens.put(grp, linked);
                    if (rs.getInt(4) == 1) tokensByName.computeIfAbsent(name, k -> new ArrayList<>()).add(new int[] {grp, num(rs.getString(10)), num(rs.getString(11))});
                    // preferred printing for a name: primary, not a token, not digital-only/rebalanced; highest GrpId wins
                    boolean good = rs.getInt(3) == 1 && rs.getInt(4) == 0 && rs.getInt(5) == 0 && rs.getInt(6) == 0;
                    if (rs.getInt(3) == 1 && rs.getInt(4) == 0) printings.add(new Printing(grp, name, rs.getString(13), rs.getString(14), rs.getInt(15)));
                    boolean primary = rs.getInt(3) == 1;
                    int title = rs.getInt(7);
                    if (good) primaryByTitle.merge(title, grp, Math::max);
                    else if (!primary && rs.getInt(4) == 0 && (faces == null || faces.isBlank())) alternateTitles.put(grp, rs.getInt(16) != 0 ? rs.getInt(16) : title);
                    // a fallback row seen first must never win over a preferred one (Endurance: non-primary MH3 92050 vs primary SPG 91168)
                    if (good) {
                        if (preferredName.add(name)) grpByName.put(name, grp);
                        else grpByName.merge(name, grp, Math::max);
                    } else grpByName.putIfAbsent(name, grp);
                }
            }
            for (Map.Entry<Integer, Integer> e : alternateTitles.entrySet()) {
                Integer primary = primaryByTitle.get(e.getValue());
                if (primary != null) primaryOfAlternate.put(e.getKey(), primary);
            }
            boolean hasGeneratedTokens;
            try (ResultSet rs = st.executeQuery("select 1 from sqlite_master where type = 'table' and name = 'ForgeTokenFaces'")) {
                hasGeneratedTokens = rs.next();
            }
            if (hasGeneratedTokens) try (ResultSet rs = st.executeQuery(
                    "select f.TokenKey, f.GrpId, c.ArtId from ForgeTokenFaces f join Cards c on c.GrpId = f.GrpId where c.IsToken = 1")) {
                while (rs.next()) {
                    generatedTokens.put(rs.getString(1), rs.getInt(2));
                    generatedTokenArtKeys.put(rs.getInt(3), rs.getString(1));
                }
            }
            try (ResultSet rs = st.executeQuery(
                    "select a.Id, l.Loc from Abilities a join Localizations_enUS l on l.LocId = a.TextId "
                            + "where a.Category = 3 and length(l.Loc) < 30 order by a.Id")) {
                while (rs.next()) keywordAbility.putIfAbsent(rs.getString(2).trim().toLowerCase(), rs.getInt(1));
            }
            try (ResultSet rs = st.executeQuery(
                    "select p.Id, l.Loc from Prompts p join Localizations_enUS l on l.LocId = p.LocId")) {
                while (rs.next()) promptByText.putIfAbsent(normalize(rs.getString(2)), rs.getInt(1));
            }
        }
    }

    /** The Forge printing behind an art id: card name, Forge set code and collector number, whether it is the back face, and which half
     *  of Scryfall's art crop it shows (1 left, 2 right) for the halves of a split card or Room: Scryfall has one image with both arts. */
    public record ArtRef(String name, String set, String collectorNumber, boolean back, int half) {
        public ArtRef(String name, String set, String collectorNumber, boolean back) { this(name, set, collectorNumber, back, 0); }
    }

    /**
     * Forge printing of every art id at or above {@code minArtId} (the ids CardDbBuilder generated, which have no art bundle).
     * A primary row is the card itself (split/adventure halves share its art id); a non-primary row with its own art id
     * (transform/flip back) is the back face of the primary row it links to.
     */
    public Map<Integer, ArtRef> generatedArt(int minArtId) throws Exception {
        record Row(int art, boolean primary, String set, String cn, String linked, String title) { }
        Map<Integer, Row> rows = new HashMap<>();
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "select c.GrpId, c.ArtId, c.IsPrimaryCard, c.ExpansionCode, c.CollectorNumber, c.LinkedFaceGrpIds, coalesce(p.Loc, f.Loc) "
                        + "from Cards c left join Localizations_enUS p on p.LocId = c.TitleId and p.Formatted = 0 "
                        + "left join Localizations_enUS f on f.LocId = c.TitleId and f.Formatted = 1 where c.ArtId >= ?")) {
            ps.setInt(1, minArtId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.put(rs.getInt(1), new Row(rs.getInt(2), rs.getInt(3) == 1, rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)));
                }
            }
        }
        Map<Integer, ArtRef> out = new HashMap<>();
        for (Row r : rows.values()) {
            if (r.primary() && r.title() != null) out.putIfAbsent(r.art(), new ArtRef(plainTitle(r.title()), r.set(), r.cn(), false));
        }
        for (Map.Entry<Integer, Row> e : rows.entrySet()) {
            Row r = e.getValue();
            if (r.primary() || out.containsKey(r.art()) || r.linked() == null || r.linked().isBlank()) continue;
            Row front = rows.get(num(r.linked().split(",")[0]));
            if (front == null || !front.primary() || front.title() == null) continue;
            // a split card's halves link to the card, which links back to both: left and right halves of its one art
            String[] halves = front.linked() == null ? new String[0] : front.linked().split(",");
            int half = halves.length == 2 ? (num(halves[0]) == e.getKey() ? 1 : num(halves[1]) == e.getKey() ? 2 : 0) : 0;
            out.put(r.art(), new ArtRef(plainTitle(front.title()), front.set(), front.cn(), half == 0, half));
        }
        return out;
    }

    /** Art IDs of generated token faces only, keyed to the Forge rules that define those faces. */
    public Map<Integer, String> generatedTokenArtKeys() { return Map.copyOf(generatedTokenArtKeys); }

    /** Art id of every non-primary row (game pieces CardDbBuilder added) at or above {@code minArtId} whose title is one of {@code titles}. */
    public Map<Integer, String> pieceArtIds(int minArtId, java.util.Collection<String> titles) throws Exception {
        Map<Integer, String> out = new HashMap<>();
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "select c.ArtId, coalesce(p.Loc, f.Loc) from Cards c "
                        + "left join Localizations_enUS p on p.LocId = c.TitleId and p.Formatted = 0 "
                        + "left join Localizations_enUS f on f.LocId = c.TitleId and f.Formatted = 1 "
                        + "where c.ArtId >= ? and c.IsPrimaryCard = 0")) {
            ps.setInt(1, minArtId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String title = rs.getString(2) == null ? null : plainTitle(rs.getString(2));
                    if (title != null && titles.contains(title)) out.put(rs.getInt(1), title);
                }
            }
        }
        return out;
    }

    private Connection connect() throws Exception {
        return DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
    }

    /** Card title as Forge names it: no rich-text tags, split cards "A // B" (the DB writes "A /// B"). */
    public static String plainTitle(String loc) {
        return loc.replaceAll("<[^>]+>", "").replace(" /// ", " // ").trim();
    }

    private static int num(String s) {
        try { return s == null || s.isBlank() ? -1 : Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return -1; }
    }

    public String name(int grpId) { return nameByGrp.get(grpId); }

    /** The right half of a Room / split printing ("A // B" links to both halves, left first), 0 if none. */
    public int secondFace(int grpId) { return Math.max(0, secondFace.getOrDefault(grpId, 0)); }

    /** The other face of a two-faced/adventure printing (Bonecrusher Giant -> Stomp), 0 if none. */
    public int linkedFace(int grpId) { return Math.max(0, linkedFace.getOrDefault(grpId, 0)); }

    /** Client ability id of a plain keyword ("Haste" -> 9), 0 if unknown. */
    public int keywordAbilityId(String keyword) {
        return keyword == null ? 0 : keywordAbility.getOrDefault(keyword.trim().toLowerCase(), 0);
    }

    /**
     * GrpId for a token: first a token the source card links to (Cards.AbilityIdToLinkedTokenGrpId) with that name,
     * else any token printing with that name and P/T. Forge names tokens "X Token".
     */
    public int tokenGrpId(String forgeName, int sourceGrp, int power, int toughness) {
        String name = tokenName(forgeName);
        String linked = linkedTokens.get(sourceGrp);
        if (linked != null) {
            for (String part : linked.split(",")) {
                String[] kv = part.split(":");
                if (kv.length < 2) continue;
                int tg = Integer.parseInt(kv[1].trim());
                if (name.equals(nameByGrp.get(tg))) return tg;
            }
        }
        List<int[]> cands = tokensByName.get(name);
        if (cands == null || cands.isEmpty()) return 0;
        int best = cands.get(0)[0];
        for (int[] t : cands) {
            if (t[1] == power && t[2] == toughness) { best = Math.max(best, t[0]); }
        }
        return best;
    }

    public static String tokenName(String forgeName) {
        return forgeName.endsWith(" Token") ? forgeName.substring(0, forgeName.length() - 6) : forgeName;
    }

    public static String tokenKey(forge.card.CardRules rules) {
        var face = rules.getMainPart();
        return String.join("\u001f", face.getName(), face.getType().toString(), Byte.toString(face.getColor().getColor()),
                java.util.Objects.toString(face.getPower(), ""), java.util.Objects.toString(face.getToughness(), ""),
                java.util.Objects.toString(face.getOracleText(), ""));
    }

    public int generatedTokenGrpId(forge.card.CardRules rules) {
        return generatedTokens.getOrDefault(tokenKey(rules), 0);
    }

    /** Best GrpId for a card name (0 if the client has no such card). */
    public int grpId(String name) { return grpByName.getOrDefault(name, 0); }

    /** Localization id of the card's title (GameObjectInfo.name), 0 if unknown. */
    public int titleId(int grpId) { return titleByGrp.getOrDefault(grpId, 0); }

    /** Prompt id whose English text equals the given text (ignoring case/punctuation), 0 if none. */
    public int promptId(String text) {
        return text == null ? 0 : promptByText.getOrDefault(normalize(text), 0);
    }

    static String normalize(String s) {
        return s == null ? "" : s.toLowerCase().replaceAll("<[^>]+>", "").replaceAll("[^a-z0-9{}+/-]+", " ").trim();
    }

    /**
     * Client ability id of a dungeon's room, 0 if unknown. Room abilities read "Forge — Put two +1/+1 counters...": the room name is the
     * text before the dash (Forge calls the Undercity room "Archive", the client "Archives").
     */
    public int roomAbility(int dungeonGrp, String room) {
        String name = roomKey(room);
        if (name.isEmpty()) return 0;
        for (Ability a : abilities(dungeonGrp)) {
            String[] parts = a.text() == null ? new String[0] : a.text().split("\\s[^\\w\\s]\\s", 2);
            String text = parts.length == 2 ? roomKey(parts[0]) : "";
            if (text.equals(name) || text.equals(name + "s")) return a.id();
        }
        return 0;
    }

    private static String roomKey(String s) { return s == null ? "" : s.replace('’', '\'').trim().toLowerCase(java.util.Locale.ROOT); }

    /** The printed abilities of a card (AbilityIds order), with their text. */
    public synchronized List<Ability> abilities(int grpId) {
        List<Ability> cached = abilityCache.get(grpId);
        if (cached != null) return cached;
        List<Ability> out = new ArrayList<>();
        String ids = abilityIdsByGrp.get(grpId);
        if (ids != null && !ids.isBlank()) {
            try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                    "select a.Id, a.Category, a.LoyaltyCost, l.Loc, a.ModalChildIds from Abilities a "
                            + "left join Localizations_enUS l on l.LocId = a.TextId where a.Id = ?")) {
                for (String part : ids.split(",")) {
                    String id = part.split(":")[0].trim();
                    if (id.isEmpty()) continue;
                    ps.setInt(1, Integer.parseInt(id));
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) out.add(new Ability(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5)));
                    }
                }
            } catch (Exception e) {
                System.out.println("[mtga] ability lookup failed for " + grpId + ": " + e);
            }
        }
        abilityCache.put(grpId, out);
        return out;
    }

    /** The emblem's own ability ids of a card that says "You get an emblem with ..." (Abilities.HiddenAbilityIds of that ability); empty if none. */
    public synchronized List<Integer> emblemAbilityIds(int grpId) {
        List<Integer> out = new ArrayList<>();
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "select a.HiddenAbilityIds from Abilities a join Localizations_enUS l on l.LocId = a.TextId "
                        + "where a.Id = ? and l.Loc like 'You get an emblem%' limit 1")) {
            for (Ability ab : abilities(grpId)) {
                ps.setInt(1, ab.id());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || rs.getString(1) == null) continue;
                    for (String part : rs.getString(1).split(",")) if (!part.isBlank()) out.add(Integer.parseInt(part.trim()));
                }
                if (!out.isEmpty()) break;
            }
        } catch (Exception e) {
            System.out.println("[mtga] emblem ability lookup failed for " + grpId + ": " + e);
        }
        return out;
    }

    /** An activated loyalty ability by loyalty cost and text words (a planeswalker ability granted by another card, e.g. Ichormoon Gauntlet); 0 if none matches well. */
    public synchronized int loyaltyAbilityByText(String cost, java.util.Set<String> words) {
        int best = 0;
        double bestScore = 0.6;
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "select a.Id, l.Loc from Abilities a join Localizations_enUS l on l.LocId = a.TextId where a.Category = 1 and a.LoyaltyCost = ?")) {
            ps.setString(1, cost);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    java.util.Set<String> other = new java.util.HashSet<>(java.util.Arrays.asList(rs.getString(2).toLowerCase().split("[^a-z0-9{}+/-]+")));
                    other.remove("");
                    int common = 0;
                    for (String w : words) if (other.contains(w)) common++;
                    double s = words.isEmpty() || other.isEmpty() ? 0 : (double) common / (words.size() + other.size() - common);
                    if (s > bestScore) { bestScore = s; best = rs.getInt(1); }
                }
            }
        } catch (Exception e) {
            System.out.println("[mtga] loyalty ability lookup failed: " + e);
        }
        return best;
    }

    /** Text of any ability id (modal children are not in a card's AbilityIds list). */
    public synchronized Ability ability(int abilityId) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "select a.Id, a.Category, a.LoyaltyCost, l.Loc, a.ModalChildIds from Abilities a "
                        + "left join Localizations_enUS l on l.LocId = a.TextId where a.Id = ?")) {
            ps.setInt(1, abilityId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return new Ability(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5));
            }
        } catch (Exception e) {
            System.out.println("[mtga] ability lookup failed for " + abilityId + ": " + e);
        }
        return null;
    }
}
