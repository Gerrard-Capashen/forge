package forge.mtga.peer;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Cryptography for the friend-message grant and the independent lobby possession check. */
final class CommanderInviteCrypto {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] SALT = bytes("mtga-forge/commander-friends/1 grant");
    private static final byte[] SIGNING_CONTEXT = bytes("mtga-forge/commander-friends/1 lobby");

    private CommanderInviteCrypto() {}

    static KeyPair keys(String algorithm) throws GeneralSecurityException {
        return KeyPairGenerator.getInstance(algorithm).generateKeyPair();
    }

    static PublicKey publicKey(String algorithm, String encoded) throws GeneralSecurityException {
        return KeyFactory.getInstance(algorithm).generatePublic(new X509EncodedKeySpec(decode(encoded, 64)));
    }

    static String encode(byte[] value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value); }

    static byte[] decode(String value, int max) {
        if (value.length() > (max * 4 + 2) / 3 || !value.matches("[A-Za-z0-9_-]+"))
            throw new IllegalArgumentException("Invalid encoded invitation field.");
        byte[] result = Base64.getUrlDecoder().decode(value);
        if (result.length > max || !encode(result).equals(value))
            throw new IllegalArgumentException("Invalid encoded invitation field.");
        return result;
    }

    static byte[] random(int size) {
        byte[] out = new byte[size];
        RANDOM.nextBytes(out);
        return out;
    }

    static byte[] bytes(String string) { return string.getBytes(StandardCharsets.UTF_8); }

    static byte[] grant(int mode, PrivateKey local, PublicKey peer, byte[] nonce, byte[] context, byte[] body)
            throws GeneralSecurityException {
        if (nonce.length != 12) throw new GeneralSecurityException("Invalid grant nonce.");
        var agreement = KeyAgreement.getInstance("X25519");
        agreement.init(local);
        agreement.doPhase(peer, true);
        byte[] shared = agreement.generateSecret();
        var mac = Mac.getInstance("HmacSHA256");
        byte[] prk = null;
        byte[] key = null;
        try {
            mac.init(new SecretKeySpec(SALT, "HmacSHA256"));
            prk = mac.doFinal(shared);
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(context);
            key = mac.doFinal(new byte[]{1});
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(context);
            return cipher.doFinal(body);
        } finally {
            Arrays.fill(shared, (byte) 0);
            if (prk != null) Arrays.fill(prk, (byte) 0);
            if (key != null) Arrays.fill(key, (byte) 0);
        }
    }

    static byte[] sign(PrivateKey key, byte[] challenge) throws GeneralSecurityException {
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(key);
        signature.update(SIGNING_CONTEXT);
        signature.update(challenge);
        return signature.sign();
    }

    static boolean verify(PublicKey key, byte[] challenge, byte[] proof) throws GeneralSecurityException {
        var signature = Signature.getInstance("Ed25519");
        signature.initVerify(key);
        signature.update(SIGNING_CONTEXT);
        signature.update(challenge);
        return signature.verify(proof);
    }
}
