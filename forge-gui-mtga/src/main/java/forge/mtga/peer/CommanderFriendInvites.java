package forge.mtga.peer;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;
import javax.crypto.Cipher;

/** State for friend rendezvous. CommanderMenu serializes calls, including callbacks from the Hub. */
final class CommanderFriendInvites {
    static final String PREFIX = "mtga-forge/commander-friends:";
    private static final String VERSION = "1";
    private static final int MAX_WIRE = 3072;
    private static final int MAX_INCOMING = 24;
    static final long OFFER_MS = 300_000;
    static final long GRANT_MS = 210_000;
    private static final long SEND_INTERVAL_MS = 3_000;

    private enum Stage {
        Pending, Delivered, Accepted, Granted, Joining, Connected, Disconnected, Declined, Expired, Canceled, Incompatible;

        boolean reservesSeat() {
            return this == Pending || this == Delivered || this == Accepted || this == Granted
                    || this == Joining || this == Connected || this == Disconnected;
        }
    }

    private record Offer(String id, String room, int slot, String host, String guest, String build, long until) {
        JsonObject wire(String type) {
            JsonObject body = new JsonObject();
            body.addProperty("v", VERSION);
            body.addProperty("type", type);
            body.addProperty("id", id);
            body.addProperty("room", room);
            body.addProperty("slot", slot);
            body.addProperty("host", host);
            body.addProperty("guest", guest);
            body.addProperty("build", build);
            body.addProperty("until", until);
            return body;
        }

        static Offer read(JsonObject body) {
            int slot = Integer.parseInt(value(body, "slot"));
            if (slot < 2 || slot > 4) throw new IllegalArgumentException("Invalid friend seat.");
            String build = value(body, "build");
            if (!build.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid friend build.");
            return new Offer(uuid(value(body, "id")), uuid(value(body, "room")), slot,
                    uuid(value(body, "host")), uuid(value(body, "guest")), build, Long.parseLong(value(body, "until")));
        }

        byte[] context(long expires, String hostKey, String guestKey, String seatKey) {
            return CommanderInviteCrypto.bytes(String.join("\n", PREFIX, VERSION, id, room, Integer.toString(slot),
                    host, guest, build, Long.toString(until), Long.toString(expires), hostKey, guestKey, seatKey));
        }
    }

    private static final class Outgoing {
        final Offer offer;
        Stage stage = Stage.Pending;
        PublicKey encryption;
        PublicKey possession;
        long lastSend;
        long expires;

        Outgoing(Offer offer) { this.offer = offer; }
    }

    private static final class Incoming {
        final Offer offer;
        Stage stage = Stage.Pending;
        KeyPair encryption;
        KeyPair possession;
        String invitation;
        long expires;

        Incoming(Offer offer) { this.offer = offer; }

        void clearKeys() {
            invitation = null;
            encryption = possession = null;
        }
    }

    record HostView(int slot, String account, String state, boolean reserved) {}
    record GuestView(String id, String account, String state, long expires) {}
    record SeatGrant(String invitation, PrivateKey possession, String source, String offer) {}
    record SeatBinding(PublicKey possession, long expires, Clock clock) {
        boolean expired() { return clock.millis() >= expires; }
    }

    private final String self;
    private final String build;
    private final Clock clock;
    private final BiFunction<String, String, Boolean> transmit;
    private final Consumer<List<GuestView>> changed;
    private final Map<Integer, Outgoing> sent = new LinkedHashMap<>();
    private final Map<String, Incoming> received = new LinkedHashMap<>();
    private String room = UUID.randomUUID().toString();

    CommanderFriendInvites(String self, String build, Clock clock, BiFunction<String, String, Boolean> transmit,
                           Consumer<List<GuestView>> changed) {
        this.self = uuid(self);
        this.build = build;
        this.clock = clock;
        this.transmit = transmit;
        this.changed = changed;
    }

    List<HostView> hostView() {
        expire();
        return sent.values().stream().map(item -> new HostView(item.offer.slot, item.offer.guest,
                item.stage.name(), item.stage.reservesSeat())).toList();
    }

    void offer(int slot, String account) {
        expire();
        uuid(account);
        if (self.equals(account)) throw new IllegalArgumentException("Choose another account.");
        if (sent.values().stream().anyMatch(item -> item.offer.slot != slot && item.offer.guest.equals(account) && item.stage.reservesSeat()))
            throw new IllegalArgumentException("This friend already has a seat.");
        Outgoing previous = sent.get(slot);
        if (previous != null && previous.stage.reservesSeat()) {
            if (!previous.offer.guest.equals(account) || previous.stage != Stage.Pending && previous.stage != Stage.Delivered)
                throw new IllegalArgumentException("Cancel this seat's invitation first.");
            if (clock.millis() - previous.lastSend < SEND_INTERVAL_MS)
                throw new IllegalArgumentException("Wait a moment before resending the invitation.");
        }
        var item = previous != null && previous.stage.reservesSeat() ? previous
                : new Outgoing(new Offer(UUID.randomUUID().toString(), room, slot, self, account, build, clock.millis() + OFFER_MS));
        sent.put(slot, item);
        item.lastSend = clock.millis();
        if (!send(account, item.offer.wire("offer")))
            throw new IllegalArgumentException("Social service is disconnected. Reconnect and resend the invitation.");
    }

    void cancel(int slot) {
        Outgoing item = sent.get(slot);
        if (item != null && item.stage.reservesSeat()) {
            item.stage = Stage.Canceled;
            item.encryption = item.possession = null;
            send(item.offer.guest, item.offer.wire("cancel"));
        }
    }

    void resetHost() {
        sent.keySet().forEach(this::cancel);
        sent.clear();
        room = UUID.randomUUID().toString();
    }

    boolean reserved(int slot) {
        var item = sent.get(slot);
        return item != null && item.stage.reservesSeat();
    }

    void checkGather(Predicate<String> online) {
        expire();
        for (var item : sent.values()) {
            if (!item.stage.reservesSeat()) continue;
            if (item.stage != Stage.Accepted || item.offer.until - clock.millis() < 15_000)
                throw new IllegalArgumentException("Wait for outstanding friend acceptances, or cancel and resend those invitations.");
            if (!online.test(item.offer.guest))
                throw new IllegalArgumentException("An invited friend is offline. Wait for them or change the seat before gathering.");
        }
    }

    void grant(int slot, String invitation, Consumer<SeatBinding> bind) throws GeneralSecurityException {
        var item = sent.get(slot);
        if (item == null || item.stage != Stage.Accepted || clock.millis() >= item.offer.until) return;
        var hostKey = CommanderInviteCrypto.keys("X25519");
        String hostPublic = encoded(hostKey);
        long expires = clock.millis() + GRANT_MS;
        byte[] nonce = CommanderInviteCrypto.random(12);
        var body = item.offer.wire("grant");
        body.addProperty("key", hostPublic);
        body.addProperty("expires", expires);
        body.addProperty("nonce", CommanderInviteCrypto.encode(nonce));
        byte[] context = item.offer.context(expires, hostPublic, CommanderInviteCrypto.encode(item.encryption.getEncoded()),
                CommanderInviteCrypto.encode(item.possession.getEncoded()));
        byte[] cipher = CommanderInviteCrypto.grant(Cipher.ENCRYPT_MODE, hostKey.getPrivate(), item.encryption, nonce,
                context, CommanderInviteCrypto.bytes(invitation));
        body.addProperty("cipher", CommanderInviteCrypto.encode(cipher));
        // Install the one-use lobby challenge before the room can accept this credential.
        bind.accept(new SeatBinding(item.possession, expires, clock));
        if (send(item.offer.guest, body)) {
            item.stage = Stage.Granted;
            item.expires = expires;
        }
    }

    void connected(int slot, boolean connected) {
        var item = sent.get(slot);
        if (item == null) return;
        if (connected && (item.stage == Stage.Granted || item.stage == Stage.Joining)) item.stage = Stage.Connected;
        if (!connected && item.stage == Stage.Connected) item.stage = Stage.Disconnected;
    }

    void respond(String id, boolean accept) throws GeneralSecurityException {
        expire();
        Incoming item = received.get(id);
        if (item == null || item.stage != Stage.Pending) throw new IllegalArgumentException("This invitation is no longer available.");
        if (!accept) {
            item.stage = Stage.Declined;
            send(item.offer.host, item.offer.wire("decline"));
        } else {
            if (received.values().stream().anyMatch(other -> other.stage == Stage.Accepted || other.stage == Stage.Granted || other.stage == Stage.Joining))
                throw new IllegalArgumentException("Another Commander invitation is already active.");
            var encryption = CommanderInviteCrypto.keys("X25519");
            var possession = CommanderInviteCrypto.keys("Ed25519");
            var message = item.offer.wire("accept");
            message.addProperty("key", encoded(encryption));
            message.addProperty("seatKey", encoded(possession));
            if (!send(item.offer.host, message))
                throw new IllegalArgumentException("Social service is disconnected. Reconnect and try again.");
            item.stage = Stage.Accepted;
            item.encryption = encryption;
            item.possession = possession;
        }
        publish();
    }

    SeatGrant take(String id) {
        expire();
        var item = received.get(id);
        if (item == null || item.stage != Stage.Granted)
            throw new IllegalArgumentException("This seat grant is no longer available.");
        var grant = new SeatGrant(item.invitation, item.possession.getPrivate(), item.offer.host, item.offer.id);
        item.stage = Stage.Joining;
        item.clearKeys();
        send(item.offer.host, item.offer.wire("joining"));
        publish();
        return grant;
    }

    void guestConnected(String offer) {
        var item = received.get(offer);
        if (item != null && item.stage == Stage.Joining) {
            item.stage = Stage.Connected;
            publish();
        }
    }

    void guestAbandon(String offer) {
        var item = received.get(offer);
        if (item != null && item.stage == Stage.Joining) {
            item.stage = Stage.Canceled;
            publish();
        }
    }

    boolean canceledByHost(String offer, String host) {
        var item = received.get(offer);
        return item != null && item.offer.host.equals(host) && item.stage == Stage.Canceled;
    }

    void receive(String from, String payload) {
        if (!payload.startsWith(PREFIX) || payload.length() > MAX_WIRE) return;
        try {
            JsonObject body = JsonParser.parseString(payload.substring(PREFIX.length())).getAsJsonObject();
            if (!VERSION.equals(value(body, "v"))) return;
            Offer offer = Offer.read(body);
            String type = value(body, "type");
            long now = clock.millis();
            if (offer.until > now + OFFER_MS + 15_000 || offer.until < now - GRANT_MS) return;
            expire();
            if (self.equals(offer.guest) && from.equals(offer.host)) incoming(offer, type, body, now);
            else if (self.equals(offer.host) && from.equals(offer.guest)) outgoing(offer, type, body);
        } catch (GeneralSecurityException | RuntimeException ignored) {
            // Untrusted messages are length limited and never logged.
        }
    }

    private void outgoing(Offer offer, String type, JsonObject body) throws GeneralSecurityException {
        Outgoing item = sent.get(offer.slot);
        if (item == null || !item.offer.equals(offer)) return;
        if (item.stage == Stage.Pending || item.stage == Stage.Delivered) {
            switch (type) {
                case "seen" -> item.stage = Stage.Delivered;
                case "incompatible" -> item.stage = Stage.Incompatible;
                case "decline" -> item.stage = Stage.Declined;
                case "accept" -> {
                    PublicKey key = CommanderInviteCrypto.publicKey("X25519", value(body, "key"));
                    PublicKey proof = CommanderInviteCrypto.publicKey("Ed25519", value(body, "seatKey"));
                    item.encryption = key;
                    item.possession = proof;
                    item.stage = Stage.Accepted;
                }
                default -> { }
            }
        } else if (item.stage == Stage.Granted && "joining".equals(type)) {
            item.stage = Stage.Joining;
        }
    }

    private void incoming(Offer offer, String type, JsonObject body, long now) throws GeneralSecurityException {
        Incoming item = received.get(offer.id);
        if (item != null && !item.offer.equals(offer)) return;
        if ("cancel".equals(type)) {
            if (item == null && received.size() < MAX_INCOMING) {
                item = new Incoming(offer);
                received.put(offer.id, item);
            }
            if (item != null && item.stage != Stage.Connected) {
                item.stage = Stage.Canceled;
                item.clearKeys();
                publish();
            }
        } else if ("offer".equals(type) && now < offer.until && item == null && received.size() < MAX_INCOMING) {
            item = new Incoming(offer);
            received.put(offer.id, item);
            if (!build.equals(offer.build)) {
                item.stage = Stage.Incompatible;
                send(offer.host, offer.wire("incompatible"));
            } else {
                send(offer.host, offer.wire("seen"));
                publish();
            }
        } else if ("grant".equals(type) && item != null && item.stage == Stage.Accepted) {
            long expires = Long.parseLong(value(body, "expires"));
            if (expires <= now || expires > now + GRANT_MS + 15_000) return;
            String hostKey = value(body, "key");
            byte[] context = offer.context(expires, hostKey, encoded(item.encryption), encoded(item.possession));
            byte[] clear = CommanderInviteCrypto.grant(Cipher.DECRYPT_MODE, item.encryption.getPrivate(),
                    CommanderInviteCrypto.publicKey("X25519", hostKey),
                    CommanderInviteCrypto.decode(value(body, "nonce"), 12), context,
                    CommanderInviteCrypto.decode(value(body, "cipher"), 512));
            String invitation = new String(clear, java.nio.charset.StandardCharsets.UTF_8);
            if (!invitation.matches("fc1\\.[A-Za-z0-9_-]{22}\\." + build + "\\." + offer.slot + "-[A-Za-z0-9_-]{43}")) return;
            item.invitation = invitation;
            item.encryption = null;
            item.expires = expires;
            item.stage = Stage.Granted;
            publish();
        }
    }

    void expire() {
        long now = clock.millis();
        for (var item : sent.values()) {
            if (item.stage.reservesSeat() && item.stage != Stage.Connected && item.stage != Stage.Disconnected &&
                    now >= (item.expires != 0 ? item.expires : item.offer.until)) {
                item.stage = Stage.Expired;
                item.encryption = item.possession = null;
            }
        }
        boolean update = false;
        for (var item : received.values()) {
            if ((item.stage == Stage.Pending || item.stage == Stage.Accepted || item.stage == Stage.Granted) &&
                    now >= (item.expires != 0 ? item.expires : item.offer.until)) {
                item.stage = Stage.Expired;
                item.clearKeys();
                update = true;
            }
        }
        boolean removed = received.values().removeIf(item -> now >= Math.max(item.offer.until, item.expires) + GRANT_MS);
        if (update || removed) publish();
    }

    private void publish() {
        changed.accept(received.values().stream()
                .filter(item -> item.stage == Stage.Pending || item.stage == Stage.Accepted || item.stage == Stage.Granted)
                .map(item -> new GuestView(item.offer.id, item.offer.host, item.stage.name(),
                        item.expires == 0 ? item.offer.until : item.expires)).toList());
    }

    private boolean send(String target, JsonObject body) {
        return transmit.apply(target, PREFIX + body);
    }

    private static String encoded(KeyPair pair) { return CommanderInviteCrypto.encode(pair.getPublic().getEncoded()); }
    private static String value(JsonObject body, String key) { return body.get(key).getAsString(); }
    private static String uuid(String value) {
        if (!value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw new IllegalArgumentException("Invalid account or invitation ID.");
        return value;
    }
}
