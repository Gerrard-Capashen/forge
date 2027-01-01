package forge.mtga.art;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.mtga.forge.CardDb;
import forge.mtga.forge.HeadlessGui;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** Exercises generated token artwork through the same loopback endpoint Arena calls. */
public final class TokenArtFixture {
    public static void main(String[] args) throws Exception {
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        var generated = new CardDb(CardDb.findDatabase(new File(args[1])));
        var stock = new CardDb(new File(args[2]));
        require(stock.generatedTokenArtKeys().isEmpty(), "the unmodified database uses Arena's token art");
        boolean live = args.length > 3 && args[3].equals("--live");
        var expected = Map.of("Scrap", "tbrc/12", "Tyranid Warrior Token", "t40k/19");
        var tokenArt = TokenArt.resolve(generated.generatedTokenArtKeys());
        var requested = new LinkedHashMap<Integer, String>();
        for (var row : generated.generatedTokenArtKeys().entrySet()) {
            String name = row.getValue().split("", 2)[0];
            if (!expected.containsKey(name)) continue;
            var art = tokenArt.get(row.getKey());
            require(art != null, "no printed token art for " + name);
            require((art.set() + "/" + art.collector()).equals(expected.get(name)), "wrong printing for " + name + ": " + art);
            require(art.url().endsWith("/" + expected.get(name) + "/en?format=image&version=art_crop"), "wrong crop URL for " + name);
            if (!live) {
                File cache = art.cacheFile();
                cache.getParentFile().mkdirs();
                ImageIO.write(new BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB), "jpg", cache);
            }
            requested.put(row.getKey(), name);
        }
        require(requested.size() == 2, "fixture database must contain both generated tokens");
        var artServer = new ArtServer(generated, 0);
        var handler = ArtServer.class.getDeclaredMethod("handle", HttpExchange.class);
        handler.setAccessible(true);
        var listener = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        listener.createContext("/art/", exchange -> {
            try {
                handler.invoke(artServer, exchange);
            } catch (ReflectiveOperationException failure) {
                throw new java.io.IOException(failure);
            }
        });
        listener.start();
        int port = listener.getAddress().getPort();
        try (var client = HttpClient.newHttpClient()) {
            for (var row : requested.entrySet()) {
                var response = request(client, port, row.getKey());
                require(response.statusCode() == 200, "art endpoint for " + row.getValue() + " returned " + response.statusCode());
                var image = ImageIO.read(new java.io.ByteArrayInputStream(response.body()));
                require(image != null && (live ? image.getWidth() > 32 && image.getHeight() > 24
                        : image.getWidth() == 32 && image.getHeight() == 24), "invalid JPEG for " + row.getValue());
                require(Arrays.equals(response.body(), request(client, port, row.getKey()).body()),
                        "cached crop changed for " + row.getValue());
                System.out.println("PASS " + row.getValue() + " " + image.getWidth() + "x" + image.getHeight() + " " + (live ? "live" : "cached"));
            }
            require(request(client, port, 999_999_999).statusCode() == 404, "unmapped art should keep the placeholder");
        } finally {
            listener.stop(0);
        }
    }

    private static HttpResponse<byte[]> request(HttpClient client, int port, int id) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/art/" + id)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
