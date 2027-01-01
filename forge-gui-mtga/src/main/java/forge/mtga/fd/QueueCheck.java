package forge.mtga.fd;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import forge.StaticData;
import forge.model.FModel;
import forge.mtga.forge.HeadlessGui;
import forge.mtga.forge.CardDb;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Headless check of the play queues (Bot Play / Casual Play x every queue format): the queue config and event list the
 * client sees, and the server's deck-format enforcement.
 * {@code java forge.mtga.fd.QueueCheck <client folder>} from forge-gui; prints QUEUE CHECK OK / FAILED.
 */
public final class QueueCheck {
    private static int failed;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) failed++;
    }

    private static Map<String, Integer> deck(Object... kv) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], (Integer) kv[i + 1]);
        return m;
    }

    public static void main(String[] args) throws Exception {
        forge.gui.GuiBase.setInterface(new HeadlessGui(new File(".")));
        FModel.initialize(null, null);
        CardDb db = new CardDb(CardDb.findDatabase(new File(args.length > 0 ? args[0] : "../../client")));
        ForgeFormats formats = new ForgeFormats(db);
        PlayQueues q = new PlayQueues();

        JsonArray cfg = q.queueConfig(), events = q.eventInfos();
        var allModes = java.util.EnumSet.allOf(PlayQueues.Mode.class);
        var edhEntries = q.queueConfig(allModes, true).asList().stream().map(JsonElement::getAsJsonObject)
                .filter(entry -> "Brawl".equals(entry.get("QueueType").getAsString()))
                .map(entry -> entry.get("EventNameBO1").getAsString()).toList();
        check(edhEntries.equals(java.util.List.of("BotPlay_Brawl", "BotPlay_Commander", "CasualPlay_Brawl",
                "CasualPlay_Commander", PlayQueues.CUSTOM_COMMANDER)), "custom Commander follows the four ordinary EDH entries");
        check(!PlayQueues.isQueueEvent(PlayQueues.CUSTOM_COMMANDER) && q.eventInfos(allModes, true).size() == events.size() + 1,
                "custom Commander has picker metadata without ordinary matchmaking registration");
        int queues = 0, bo3s = PlayQueues.FORMATS.size() * 2;       // Bot Play and Ranked offer a best-of-three event for every format but Brawl and Commander
        for (PlayQueues.Mode m : PlayQueues.Mode.values()) queues += PlayQueues.formats(m).size();
        // Bot Play and Ranked also have a best-of-three event per format
        check(cfg.size() == queues && events.size() == queues + bo3s, queues + " queues and " + (queues + bo3s) + " events");
        java.util.Map<String, JsonObject> byName = new java.util.HashMap<>();
        for (int i = 0; i < events.size(); i++) byName.put(events.get(i).getAsJsonObject().get("InternalEventName").getAsString(), events.get(i).getAsJsonObject());
        for (int i = 0; i < cfg.size(); i++) {
            JsonObject c = cfg.get(i).getAsJsonObject(), e = byName.get(cfg.get(i).getAsJsonObject().get("EventNameBO1").getAsString());
            String name = e.get("InternalEventName").getAsString();
            PlayQueues.Mode mode = PlayQueues.modeOf(name);
            boolean bot = (mode == PlayQueues.Mode.BOT || mode == PlayQueues.Mode.RANKED) && !ForgeFormats.isCommanderFormat(PlayQueues.formatOf(name));
            String bo3 = c.get("EventNameBO3").isJsonNull() ? null : c.get("EventNameBO3").getAsString();
            check(bot ? (name + PlayQueues.BO3).equals(bo3) : bo3 == null, name + (bot ? " offers a best-of-three event" : " is best-of-one only"));
            if (bot) {
                JsonObject e3 = byName.get(bo3);
                check(e3 != null && PlayQueues.isQueueEvent(bo3) && PlayQueues.modeOf(bo3) == mode && PlayQueues.isRanked(bo3) == PlayQueues.isRanked(name) && PlayQueues.formatOf(bo3).equals(PlayQueues.formatOf(name))
                        && "BestOf3".equals(e3.get("WinCondition").getAsString()) && PlayQueues.gamesToWin(bo3) == 2 && PlayQueues.gamesToWin(name) == 1,
                        bo3 + " is a best-of-three queue event of the same format");
            }
            check(c.get("EventNameBO1").getAsString().equals(name) && PlayQueues.isQueueEvent(name), "queue " + c.get("Id").getAsString() + " -> event " + name);
            String format = e.getAsJsonObject("EventUXInfo").get("DeckSelectFormat").getAsString();
            check(format.equals(PlayQueues.formatOf(name)) && PlayQueues.formats(PlayQueues.modeOf(name)).contains(format), name + " deck picker format " + format);
            check("Queue".equals(e.getAsJsonObject("EventUXInfo").get("EventBladeBehavior").getAsString()), name + " is a queue event");
            boolean ranked = PlayQueues.isRanked(name), flagged = e.getAsJsonArray("Flags").toString().contains("\"Ranked\"");
            check(ranked == "Ranked".equals(c.get("QueueType").getAsString()) && ranked == flagged, name + (ranked ? " is in the Ranked list with the Ranked flag" : " is unranked"));
        }
        check(PlayQueues.modeOf("BotPlay_Modern") == PlayQueues.Mode.BOT && PlayQueues.modeOf("CasualPlay_Pioneer") == PlayQueues.Mode.CASUAL
                && PlayQueues.modeOf("BotPlay_Pauper") == PlayQueues.Mode.BOT && PlayQueues.modeOf("RankedPlay_Vintage") == PlayQueues.Mode.RANKED && PlayQueues.modeOf("BotPlay_Brawl") == PlayQueues.Mode.BOT && PlayQueues.modeOf("CasualPlay_Brawl") == PlayQueues.Mode.CASUAL
                && PlayQueues.modeOf("RankedPlay_Brawl") == null && PlayQueues.modeOf("BotPlay_Brawl_BO3") == null
                && PlayQueues.modeOf("RankedPlay_Modern_BO3") == PlayQueues.Mode.RANKED && PlayQueues.isRanked("RankedPlay_Modern_BO3") && PlayQueues.gamesToWin("RankedPlay_Modern_BO3") == 2
                && PlayQueues.modeOf("CasualPlay_Modern_BO3") == null && PlayQueues.modeOf("QuickDraft_MID") == null && PlayQueues.modeOf("AIBotMatch") == null,
                "event names parse");

        // Archenemy: Sparky is an event page, not a queue: three stages, each with a complete deck and schemes that exist in Forge and on the client
        check(!PlayQueues.isQueueEvent(ArchenemyEvent.NAME) && ArchenemyEvent.is("Archenemy_Sparky"), "Archenemy_Sparky is an event of its own, not a queue");
        JsonObject info = new ArchenemyEvent(new File(System.getProperty("java.io.tmpdir"), "queuecheck-arch-" + System.nanoTime())).eventInfos().get(0).getAsJsonObject();
        check("EventPage".equals(info.getAsJsonObject("EventUXInfo").get("EventBladeBehavior").getAsString())
                && info.getAsJsonObject("EventUXInfo").getAsJsonObject("EventComponentData").getAsJsonObject("ByCourseObjectiveTrack").getAsJsonArray("ChestDescriptions").size() == 4, "the event page has a win track of three stages");
        for (forge.mtga.Archenemy.Stage stage : forge.mtga.Archenemy.STAGES) {
            forge.mtga.AiDecks.Choice sparky = forge.mtga.Archenemy.deck(stage, n -> db.grpId(n) != 0);
            check(sparky.cards().values().stream().mapToInt(Integer::intValue).sum() == 99 && sparky.commanders().size() == 1, stage.name() + " plays 99 cards and a commander");
            long lost = sparky.cards().keySet().stream().filter(n -> db.grpId(n) == 0 || StaticData.instance().getCommonCards().getUniqueByName(n) == null).count();
            check(lost == 0, "every card of " + stage.name() + "'s deck is known to Forge and the client");
            check(sparky.schemes().size() >= 20, stage.name() + "'s scheme deck has " + sparky.schemes().size() + " schemes");
        }
        for (String scheme : forge.mtga.Archenemy.schemeNames()) {
            check(StaticData.instance().getVariantCards().getUniqueByName(scheme) != null, "Forge has the scheme " + scheme);
            check(db.grpId(scheme) != 0, "the client card DB has a row for the scheme " + scheme + " (rebuild it with CardDbBuilder if not)");
        }

        // Momir Basic: a casual queue of its own (unranked list, best of one), 60 basics only, the avatar has a client row and art
        JsonObject momir = null;
        for (int i = 0; i < cfg.size(); i++) if ("momir-momir".equals(cfg.get(i).getAsJsonObject().get("Id").getAsString())) momir = cfg.get(i).getAsJsonObject();
        check(momir != null && "Unranked".equals(momir.get("QueueType").getAsString()) && momir.get("EventNameBO3").isJsonNull()
                && "MomirPlay_Momir".equals(momir.get("EventNameBO1").getAsString()), "momir-momir is a best-of-one unranked queue");
        check(PlayQueues.isMomir("MomirPlay_Momir") && !PlayQueues.isRanked("MomirPlay_Momir") && !PlayQueues.isMomir("CasualPlay_Modern")
                && PlayQueues.modeOf("MomirPlay_Standard") == null && PlayQueues.modeOf("CasualPlay_Momir") == null && PlayQueues.modeOf("MomirPlay_Momir_BO3") == null
                && "Momir".equals(PlayQueues.formatOf("MomirPlay_Momir")), "Momir queue names parse");
        check(formats.problem("Momir", ForgeFormats.momirDeck(), 0) == null, "Momir accepts 12 of each basic: " + formats.problem("Momir", ForgeFormats.momirDeck(), 0));
        check(formats.problem("Momir", deck("Island", 60), 0) == null, "Momir accepts 60 Islands");
        check(formats.problem("Momir", deck("Lightning Bolt", 4, "Mountain", 56), 0) != null, "Momir refuses a spell");
        check(formats.problem("Momir", deck("Island", 59), 0) != null, "Momir refuses 59 cards");
        check(StaticData.instance().getVariantCards().getUniqueByName(forge.mtga.Archenemy.MOMIR_AVATAR) != null, "Forge has Momir Vig's avatar");
        check(db.grpId(forge.mtga.Archenemy.MOMIR_AVATAR) != 0, "the client card DB has a row for the Momir avatar (rebuild it with CardDbBuilder if not)");
        check(forge.mtga.Archenemy.artDonor(forge.mtga.Archenemy.MOMIR_AVATAR) != null
                && StaticData.instance().getCommonCards().getUniqueByName(forge.mtga.Archenemy.artDonor(forge.mtga.Archenemy.MOMIR_AVATAR)) != null, "the avatar's art donor is a card Forge has");
        check(forge.mtga.DefaultDecks.of("Momir").size() == 1 && formats.problem("Momir", forge.mtga.DefaultDecks.of("Momir").get(0).main(), 0) == null, "the built-in Momir Basic deck is legal");

        // Brawl and Commander: their queues sit under the blade's Brawl tab (QueueType "Brawl", shown as EDH), best of one; a generated AI deck passes the server's own check
        for (String id : new String[] {"bot-brawl", "casual-brawl", "bot-commander", "casual-commander"}) {
            JsonObject b = null;
            for (int i = 0; i < cfg.size(); i++) if (id.equals(cfg.get(i).getAsJsonObject().get("Id").getAsString())) b = cfg.get(i).getAsJsonObject();
            check(b != null && "Brawl".equals(b.get("QueueType").getAsString()) && b.get("EventNameBO3").isJsonNull(), id + " is a best-of-one queue of the Brawl tab");
        }
        java.util.function.Predicate<String> brawlLegal = formats.legalIn("Brawl");
        long brawlStart = System.nanoTime();
        forge.mtga.AiDecks.Choice brawl = forge.mtga.AiDecks.commander(n -> db.grpId(n) != 0 && brawlLegal.test(n), "Brawl");
        long brawlMillis = (System.nanoTime() - brawlStart) / 1_000_000;
        int brawlCards = brawl.cards().values().stream().mapToInt(Integer::intValue).sum();
        int brawlBasics = 0;
        for (Map.Entry<String, Integer> e : brawl.cards().entrySet()) if (java.util.List.of("Plains", "Island", "Swamp", "Mountain", "Forest", "Wastes").contains(e.getKey())) brawlBasics += e.getValue();
        System.out.println("  AI Brawl deck: " + brawl.name() + ", " + brawlCards + " cards (" + brawlBasics + " basic lands) + " + brawl.commanders() + " in " + brawlMillis + " ms");
        check(brawl.commanders().size() == 1 && brawlCards == 99, "the AI's Brawl deck is 99 cards and a commander");
        // 2026-12-06 report: Bot Play: Brawl failed to join. The deck was built from all of Forge's cards and a third of it was missing from
        // Arena's pool, so 60 decks were built (long enough for the client to give up on EventEnterPairing) and still ended up half basic lands
        check(brawlMillis < 20_000 && brawlBasics <= 45, "the AI's Brawl deck is built quickly from Brawl cards (" + brawlMillis + " ms, " + brawlBasics + " basic lands)");
        java.util.function.Predicate<String> edhLegal = formats.legalIn("Commander");
        forge.mtga.AiDecks.Choice edh = forge.mtga.AiDecks.commander(n -> db.grpId(n) != 0 && edhLegal.test(n), "Commander");
        check(formats.problem("Commander", edh.cards(), edh.commanders(), 0) == null, "Commander accepts the generated deck: " + formats.problem("Commander", edh.cards(), edh.commanders(), 0));
        // Brawl is Arena's list (issue #12): Emrakul, the Aeons Torn is legal there and banned in Commander; Brawl's own bans and generated cards are out
        check(brawlLegal.test("Emrakul, the Aeons Torn") && !edhLegal.test("Emrakul, the Aeons Torn"), "Emrakul, the Aeons Torn: legal in Brawl, banned in Commander");
        check(!brawlLegal.test("Oko, Thief of Crowns") && !brawlLegal.test("Demonic Tutor"), "Brawl bans Oko and Demonic Tutor");
        check(!brawlLegal.test("A-Oko, Thief of Crowns"), "Brawl has no rebalanced cards");
        java.util.function.Predicate<String> sparkyLegal = formats.legalIn(ForgeFormats.ARCHENEMY);
        check(formats.problem(ForgeFormats.ARCHENEMY, brawl.cards(), brawl.commanders(), 0) == null && formats.problem(ForgeFormats.ARCHENEMY, edh.cards(), edh.commanders(), 0) == null
                && sparkyLegal.test("Emrakul, the Aeons Torn") && sparkyLegal.test("Demonic Tutor") && !sparkyLegal.test("Black Lotus"), "Archenemy: Sparky takes a Brawl deck or a Commander deck");
        check(!brawlLegal.test("Black Lotus") && !brawlLegal.test("Mox Sapphire"), "Brawl has no cube-only cards (the client has the Power Nine for cube events)");
        check(brawlLegal.test("Lightning Bolt"), "Brawl has Lightning Bolt (an Arena reprint)");
        String generatedOnly = null;
        for (String n : edhLegal.test("Pandemonium") ? java.util.List.of("Pandemonium") : java.util.List.<String>of()) if (db.grpId(n) >= forge.mtga.CardDbBuilder.GRP_BASE) generatedOnly = n;
        check(generatedOnly == null || !brawlLegal.test(generatedOnly), "a card only we generate (not on Arena) is not Brawl-legal");
        check(formats.problem("Brawl", brawl.cards(), brawl.commanders(), 0) == null, "Brawl accepts the generated deck: " + formats.problem("Brawl", brawl.cards(), brawl.commanders(), 0));
        check(formats.problem("Brawl", brawl.cards(), java.util.List.of(), 0) != null, "Brawl refuses a deck without a commander");
        check(formats.problem("Standard", deck("Mountain", 60), brawl.commanders(), 0) != null, "Standard refuses a commander");

        // the eleventh direct challenge slot ("10", issue #14): any 40+ cards, a constructed-type client format under its own alias
        String forty = ChallengeService.FORMAT_OF.get("10");
        check(ForgeFormats.DRAFT_DECK.equals(forty) && formats.problem(forty, deck("Lightning Bolt", 4, "Mountain", 36), 0) == null
                && formats.problem(forty, deck("Mountain", 39), 0) != null, "the 40-card challenge slot takes any 40 cards, not 39");
        boolean fortyFormat = false;
        for (com.wizards.mtga.fd.FormatConfigInfo f : formats.response().getFormatsList()) {
            if ("DirectGameForty".equals(f.getName())) fortyFormat = f.getMainDeckQuota().getMin() == 40 && f.getFormatTypeInternal() == 3;
        }
        check(fortyFormat, "the client gets a DirectGameForty format: 40 cards, constructed type");
        // 2026-12-06 report: drafted decks were not legal there. A constructed-type format caps each card at 4 over main deck and sideboard;
        // a drafted pool easily has 5 of a common. Limited has no copy limit: the client is told so (unrestricted counts, rarity quotas above 4)
        check(formats.problem(forty, deck("Shock", 6, "Mountain", 34), 0) == null && formats.problem("Standard", deck("Shock", 6, "Mountain", 54), 0) != null,
                "the 40-card slot takes 6 copies of a card (Standard still refuses them)");
        int unlimitedFormats = 0;
        for (com.wizards.mtga.fd.FormatConfigInfo f : formats.response().getFormatsList()) {
            if (("DirectGameForty".equals(f.getName()) || ForgeFormats.DRAFT_DECK.equals(f.getName())) && f.getCardCountRestrictionInternal() == 2
                    && f.getRarityPerCardQuotasInternalCount() == 5 && f.getRarityPerCardQuotasInternalMap().values().stream().allMatch(quota -> quota.getMax() > 4)) unlimitedFormats++;
        }
        check(unlimitedFormats == 2, "DirectGameForty and Draft tell the client there is no copy limit");

        Map<String, Integer> bolt = deck("Lightning Bolt", 4, "Mountain", 56);
        check(formats.problem("Modern", bolt, 0) == null, "Modern accepts Bolt + Mountain");
        check(formats.problem("Pioneer", bolt, 0) != null, "Pioneer refuses Lightning Bolt: " + formats.problem("Pioneer", bolt, 0));
        check(formats.problem("Standard", bolt, 0) != null, "Standard refuses Lightning Bolt");
        check(formats.problem("Modern", deck("Black Lotus", 1, "Mountain", 59), 0) != null, "Modern refuses Black Lotus");
        check(formats.problem("Modern", deck("Lightning Bolt", 4, "Mountain", 55), 0) != null, "Modern refuses 59 cards");
        check(formats.problem("Modern", deck("Lightning Bolt", 5, "Mountain", 55), 0) != null, "Modern refuses 5 Bolts");
        check(formats.problem("Modern", bolt, 1) != null, "a card Forge does not know is refused");
        check(formats.problem("Modern", deck("Relentless Rats", 30, "Mountain", 30), 0) == null, "any number of Relentless Rats is fine");
        check(formats.problem("Legacy", bolt, 0) == null, "Legacy accepts Bolt + Mountain");
        check(formats.problem("Pauper", bolt, 0) == null, "Pauper accepts Bolt + Mountain");
        check(formats.problem("Premodern", bolt, 0) == null, "Premodern accepts Bolt + Mountain");
        check(formats.problem("Premodern", deck("Arcbound Ravager", 4, "Mountain", 56), 0) != null, "Premodern refuses Arcbound Ravager (Darksteel): " + formats.problem("Premodern", deck("Arcbound Ravager", 4, "Mountain", 56), 0));
        check(formats.problem("Premodern", deck("Necropotence", 1, "Swamp", 59), 0) != null, "Premodern bans Necropotence");
        check(formats.problem("Premodern", deck("Hermit Druid", 4, "Forest", 56), 0) == null, "Premodern allows Hermit Druid (banned in Legacy)");
        check(formats.problem("Premodern", deck("Black Lotus", 1, "Mountain", 59), 0) != null, "Premodern refuses Black Lotus");
        check(formats.problem("Premodern", deck("Thoughtseize", 4, "Swamp", 56), 0) != null, "Premodern refuses Thoughtseize");
        check(formats.problem("Legacy", deck("Black Lotus", 1, "Mountain", 59), 0) != null, "Legacy refuses Black Lotus");
        check(formats.problem("Vintage", deck("Black Lotus", 1, "Mountain", 59), 0) == null, "Vintage accepts one Black Lotus");
        check(formats.problem("Vintage", deck("Brainstorm", 2, "Mountain", 58), 0) != null, "Vintage refuses 2 Brainstorm (restricted): " + formats.problem("Vintage", deck("Brainstorm", 2, "Mountain", 58), 0));
        check(formats.problem("Pauper", deck("Thoughtseize", 4, "Swamp", 56), 0) != null, "Pauper refuses Thoughtseize: " + formats.problem("Pauper", deck("Thoughtseize", 4, "Swamp", 56), 0));

        // built-in decks: every list must be playable in its own format, with every card on the client
        for (forge.mtga.DefaultDecks.Entry d : forge.mtga.DefaultDecks.all()) {
            int total = d.main().values().stream().mapToInt(Integer::intValue).sum();
            java.util.List<String> lacking = new java.util.ArrayList<>();
            for (String n : d.main().keySet()) if (db.grpId(n) == 0) lacking.add(n);
            String problem = formats.problem(d.format(), d.main(), 0);
            System.out.println("  deck " + d.format() + " / " + d.name() + ": " + total + " cards, side " + d.side().values().stream().mapToInt(Integer::intValue).sum()
                    + (lacking.isEmpty() ? "" : ", NOT ON CLIENT " + lacking) + (problem == null ? "" : ", ILLEGAL: " + problem));
            check(lacking.isEmpty() && problem == null, "built-in deck " + d.format() + " / " + d.name());
        }

        // the bots' wider pool (resources bot-decks): lists the client lacks cards for or the format refuses are skipped at play time; each format keeps a wide choice
        for (String f : PlayQueues.FORMATS) {
            java.util.List<forge.mtga.DefaultDecks.Entry> pool = forge.mtga.DefaultDecks.botPool(f);
            int ok = 0;
            for (forge.mtga.DefaultDecks.Entry d : pool) {
                java.util.List<String> lacking = new java.util.ArrayList<>();
                for (String n : d.main().keySet()) if (db.grpId(n) == 0) lacking.add(n);
                String problem = formats.problem(d.format(), d.main(), 0);
                if (lacking.isEmpty() && problem == null) ok++;
                else System.out.println("  bot pool " + f + " / " + d.name() + " skipped:" + (lacking.isEmpty() ? "" : " NOT ON CLIENT " + lacking) + (problem == null ? "" : " ILLEGAL: " + problem));
            }
            System.out.println("  bot pool " + f + ": " + ok + " playable of " + pool.size());
            check(ok >= (f.equals("Premodern") ? 6 : 8), "bot pool " + f + " has " + ok + " playable decks");   // Premodern: the six starter decks, no MTGGoldfish pool
        }

        File tmp = java.nio.file.Files.createTempDirectory("queuecheck").toFile();
        DeckStore fixtureDecks = new DeckStore(new File(tmp, "decks"));
        putFixtureDeck(fixtureDecks, "Forge: Untouched test starter", "2020-01-01T00:00:00Z");
        putFixtureDeck(fixtureDecks, "Forge: Edited test starter", "2020-01-03T00:00:00Z");
        putFixtureDeck(fixtureDecks, "Test player's deck", "2020-01-01T00:00:00Z");
        var marker = java.nio.file.Files.writeString(new File(tmp, ".seeded").toPath(), "old");
        java.nio.file.Files.setLastModifiedTime(marker, java.nio.file.attribute.FileTime.from(
                java.time.Instant.parse("2020-01-02T00:00:00Z")));
        FrontDoor fd = new FrontDoor(db, tmp, null);
        var names = fd.decks().all().stream().map(d -> d.getAsJsonObject("Summary").get("Name").getAsString()).toList();
        check(!names.contains("Forge: Untouched test starter"), "old untouched starter deck removed");
        check(names.contains("Forge: Edited test starter") && names.contains("Test player's deck"), "player-edited decks are kept");
        long seeded = forge.mtga.DefaultDecks.all().stream().filter(d -> names.contains(d.name() + " (" + d.format() + ")")).count();
        check(seeded >= forge.mtga.DefaultDecks.all().size() - 2, "built-in decks seeded: " + seeded + " of " + forge.mtga.DefaultDecks.all().size());
        for (String f : PlayQueues.FORMATS) {
            forge.mtga.AiDecks.Choice c = forge.mtga.AiDecks.fromDefaults(f, d -> formats.problem(d.format(), d.main(), 0) == null && d.main().keySet().stream().allMatch(n -> db.grpId(n) != 0));
            check(c != null && formats.problem(f, c.cards(), 0) == null, "bot deck for " + f + ": " + (c == null ? null : c.name()));
        }

        // a brand-new profile gets every built-in deck; the ledger keeps a deleted one deleted
        File fresh = java.nio.file.Files.createTempDirectory("queuecheck-new").toFile();
        int all = forge.mtga.DefaultDecks.all().size();
        FrontDoor first = new FrontDoor(db, fresh, null);
        check(first.decks().all().size() == all, "a new profile gets all " + all + " built-in decks (" + first.decks().all().size() + ")");
        JsonObject vintage = first.decks().all().stream().filter(d -> d.getAsJsonObject("Summary").get("Name").getAsString().endsWith("(Vintage)")).findFirst().orElseThrow();
        String deleted = vintage.getAsJsonObject("Summary").get("Name").getAsString();
        first.decks().delete(vintage.getAsJsonObject("Summary").get("DeckId").getAsString());
        FrontDoor second = new FrontDoor(db, fresh, null);
        check(second.decks().all().size() == all - 1 && second.decks().all().stream().noneMatch(d -> deleted.equals(d.getAsJsonObject("Summary").get("Name").getAsString())),
                "a built-in deck the player deleted is not given again (" + deleted + ")");
        // a profile seeded once by the old marker on a client without the Legacy/Vintage/Pauper cards: those come now, deleted older ones do not
        File older = java.nio.file.Files.createTempDirectory("queuecheck-v4").toFile();
        java.nio.file.Files.writeString(new File(older, ".seeded-defaults-v4").toPath(), "built-in decks seeded: 3");
        FrontDoor moved = new FrontDoor(db, older, null);
        java.util.List<String> movedNames = new java.util.ArrayList<>();
        for (JsonObject d : moved.decks().all()) movedNames.add(d.getAsJsonObject("Summary").get("Name").getAsString());
        long lvp = forge.mtga.DefaultDecks.all().stream().filter(d -> java.util.Set.of("Legacy", "Vintage", "Pauper", "Premodern", "Momir").contains(d.format())).count();
        check(movedNames.size() == lvp && movedNames.stream().allMatch(n -> n.endsWith("(Legacy)") || n.endsWith("(Vintage)") || n.endsWith("(Pauper)") || n.endsWith("(Premodern)") || n.endsWith("(Momir)")),
                "an old one-shot profile gets the missing Legacy/Vintage/Pauper/Premodern/Momir decks (" + movedNames.size() + " of " + lvp + "), not the Standard/Pioneer/Modern ones it deleted");

        // course flow
        check(q.setDeck("BotPlay_Modern", new JsonObject(), null) instanceof FrontDoor.Err, "set deck before join is an error");
        q.join("BotPlay_Modern");
        JsonObject req = new JsonObject();
        req.add("Deck", new JsonObject());
        check(q.setDeck("BotPlay_Modern", req, "nope") instanceof FrontDoor.Err, "a deck problem is returned as an error");
        check(q.setDeck("BotPlay_Modern", req, null) instanceof JsonObject, "a legal deck is stored");
        check("CreateMatch".equals(q.course("BotPlay_Modern").get("CurrentModule").getAsString()), "course ready for pairing");

        System.out.println(failed == 0 ? "QUEUE CHECK OK" : "QUEUE CHECK FAILED " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    private static void putFixtureDeck(DeckStore store, String name, String updated) throws java.io.IOException {
        String id = java.util.UUID.randomUUID().toString();
        JsonObject summary = new JsonObject();
        summary.addProperty("DeckId", id);
        summary.addProperty("Name", name);
        JsonObject date = new JsonObject();
        date.addProperty("name", "LastUpdated");
        date.addProperty("value", updated);
        JsonArray attributes = new JsonArray();
        attributes.add(date);
        summary.add("Attributes", attributes);
        store.put(id, summary, new JsonObject());
    }
}
