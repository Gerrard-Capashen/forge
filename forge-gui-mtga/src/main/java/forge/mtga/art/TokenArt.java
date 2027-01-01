package forge.mtga.art;

import forge.StaticData;
import forge.item.IPaperCard;
import forge.localinstance.properties.ForgeConstants;
import forge.mtga.forge.CardDb;
import forge.util.ImageUtil;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;

/** An art crop for a generated token, resolved by its script rules and actual printed token edition. */
record TokenArt(String set, String collector) {
    static Map<Integer, TokenArt> resolve(Map<Integer, String> keysByArtId) {
        if (keysByArtId.isEmpty()) return Map.of();
        var pending = new HashSet<>(keysByArtId.values());
        var tokens = StaticData.instance().getAllTokens();
        var editions = StaticData.instance().getEditions();
        var byKey = new HashMap<String, TokenArt>();
        for (String script : tokens.getRules().keySet().stream().sorted().toList()) {
            String key = CardDb.tokenKey(tokens.getRules().get(script));
            if (!pending.contains(key)) continue;
            var token = tokens.getToken(script);
            if (token == null) continue;
            String collector = token.getCollectorNumber();
            if (collector.isBlank() || IPaperCard.NO_COLLECTOR_NUMBER.equals(collector)) continue;
            var edition = editions.get(token.getEdition());
            if (edition == null || edition.getTokensCode().isBlank()) continue;
            byKey.put(key, new TokenArt(edition.getTokensCode(), collector));
            pending.remove(key);
        }
        var resolved = new HashMap<Integer, TokenArt>();
        keysByArtId.forEach((id, key) -> {
            TokenArt art = byKey.get(key);
            if (art != null) resolved.put(id, art);
        });
        return Map.copyOf(resolved);
    }

    String url() {
        String path = ImageUtil.getScryfallTokenDownloadUrl(collector, set, "en", "");
        return ForgeConstants.URL_PIC_SCRYFALL_DOWNLOAD + path.replace("version=normal", "version=art_crop");
    }

    File cacheFile() {
        String key = HexFormat.of().formatHex((set + "/" + collector).getBytes(StandardCharsets.UTF_8));
        return new File(ForgeConstants.CACHE_TOKEN_PICS_DIR, "MTGA/" + key + ".artcrop.jpg");
    }
}
