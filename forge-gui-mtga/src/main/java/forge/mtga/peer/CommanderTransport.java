package forge.mtga.peer;

import io.netty.handler.ssl.util.SelfSignedCertificate;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/** Secures Commander peer sockets without changing the lobby or Forge game protocol. */
final class CommanderTransport {
    private static final InetAddress LOOPBACK = new InetSocketAddress("127.0.0.1", 0).getAddress();
    private static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int COMPACT_BYTES = 16;
    private static final HexFormat HEX = HexFormat.of();
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();

    record Invitation(String credential, String code, String legacyCode) {}
    record DirectInvite(String credential, String pin) {}

    record Listener(InetAddress address, SSLContext tls, String pin) {
        ServerSocket bind(int port) throws IOException {
            ServerSocket listener = tls == null ? new ServerSocket() : tls.getServerSocketFactory().createServerSocket();
            try {
                if (listener instanceof SSLServerSocket secure) secure.setEnabledProtocols(PROTOCOLS);
                listener.bind(new InetSocketAddress(address, port));
                return listener;
            } catch (IOException | RuntimeException failure) {
                listener.close();
                throw failure;
            }
        }

        Invitation invitation(int slot) {
            byte[] secret = new byte[pin == null ? 32 : COMPACT_BYTES];
            RANDOM.nextBytes(secret);
            if (pin == null) {
                String credential = slot + "-" + HEX.formatHex(secret);
                return new Invitation(credential, credential, null);
            }
            String credential = compactCredential(slot, secret);
            byte[] packed = Arrays.copyOf(secret, 2 * COMPACT_BYTES);
            System.arraycopy(HEX.parseHex(pin), 0, packed, COMPACT_BYTES, COMPACT_BYTES);
            return new Invitation(credential, slot + "-" + BASE64.encodeToString(packed), credential + "." + pin);
        }

        Endpoint endpoint() throws IOException { return pin == null ? localEndpoint() : pinned(address, pin); }
    }

    static DirectInvite decodeInvitation(String code) {
        if (code.matches("[2-4]-[A-Za-z0-9_-]{43}")) {
            byte[] packed = Base64.getUrlDecoder().decode(code.substring(2));
            if (packed.length == 2 * COMPACT_BYTES && BASE64.encodeToString(packed).equals(code.substring(2))) {
                return new DirectInvite(compactCredential(code.charAt(0) - '0', Arrays.copyOf(packed, COMPACT_BYTES)),
                        HEX.formatHex(packed, COMPACT_BYTES, packed.length));
            }
        }
        if (code.matches("[2-4]-[0-9a-f]{64}\\.[0-9a-f]{64}"))
            return new DirectInvite(code.substring(0, 66), code.substring(67));
        throw new IllegalArgumentException("Paste the complete invitation from the host's Direct LAN room.");
    }

    private static String compactCredential(int slot, byte[] secret) {
        // Preserve the lobby protocol's credential format for older clients.
        return slot + "-" + HEX.formatHex(digest(secret));
    }

    record Endpoint(InetAddress address, SSLContext tls) {
        Socket connect(int port, int timeout) throws IOException {
            Socket socket = tls == null ? new Socket() : tls.getSocketFactory().createSocket();
            try {
                socket.connect(new InetSocketAddress(address, port), timeout);
                socket.setSoTimeout(timeout);
                if (socket instanceof SSLSocket secure) {
                    secure.setEnabledProtocols(PROTOCOLS);
                    secure.startHandshake();
                }
                return socket;
            } catch (IOException failure) {
                socket.close();
                if (failure instanceof SSLException) {
                    throw new IOException("Commander TLS check failed. Use the intended host's current invitation.", failure);
                }
                throw new IOException("Could not reach the Commander listener on port " + port
                        + ". Check the host address, network and port.", failure);
            }
        }
    }

    static Listener localListener() { return new Listener(LOOPBACK, null, null); }
    static Endpoint localEndpoint() { return new Endpoint(LOOPBACK, null); }
    static Listener relayListener() throws IOException { return secureListener(LOOPBACK); }
    static Endpoint relayEndpoint(String pin) throws IOException { return pinned(LOOPBACK, pin); }

    static Listener lanListener(String host) throws IOException {
        InetAddress address = privateIpv4(host);
        if (NetworkInterface.getByInetAddress(address) == null)
            throw new IllegalArgumentException("Enter a private IPv4 address assigned to this host PC.");
        return secureListener(address);
    }

    private static Listener secureListener(InetAddress address) throws IOException {
        try {
            var certificate = new SelfSignedCertificate("commander-lan");
            try {
                var keys = KeyStore.getInstance("PKCS12");
                var password = new char[0];
                keys.load(null, password);
                keys.setKeyEntry("commander", certificate.key(), password, new Certificate[]{certificate.cert()});
                var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                managers.init(keys, password);
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(managers.getKeyManagers(), null, null);
                return new Listener(address, context, HEX.formatHex(digest(certificate.cert().getEncoded())));
            } finally {
                certificate.delete();
            }
        } catch (GeneralSecurityException failure) {
            throw new IOException("Could not create the private room certificate.", failure);
        }
    }

    static Endpoint lanEndpoint(String host, String pin) throws IOException { return pinned(privateIpv4(host), pin); }

    private static InetAddress privateIpv4(String literal) throws IOException {
        if (!literal.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))
            throw new IllegalArgumentException("Enter the host's private IPv4 address.");
        byte[] octets = new byte[4];
        String[] parts = literal.split("\\.");
        for (int i = 0; i < parts.length; i++) {
            int value = Integer.parseInt(parts[i]);
            if (value > 255) throw new IllegalArgumentException("Enter a valid IPv4 address.");
            octets[i] = (byte) value;
        }
        InetAddress address = InetAddress.getByAddress(octets);
        if (!address.isSiteLocalAddress()) throw new IllegalArgumentException("Direct LAN requires a private IPv4 address.");
        return address;
    }

    private static Endpoint pinned(InetAddress address, String pin) throws IOException {
        if (!pin.matches("[0-9a-f]{32}|[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid Direct LAN certificate pin.");
        byte[] expected = HEX.parseHex(pin);
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{new X509TrustManager() {
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    if (chain == null || chain.length == 0 || !MessageDigest.isEqual(expected,
                            Arrays.copyOf(digest(chain[0].getEncoded()), expected.length)))
                        throw new CertificateException("The host certificate does not match the invitation.");
                    chain[0].checkValidity();
                }

                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    throw new CertificateException("Commander clients authenticate with their seat invitation.");
                }

                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, null);
            return new Endpoint(address, context);
        } catch (GeneralSecurityException failure) {
            throw new IOException("Could not configure Direct LAN TLS.", failure);
        }
    }

    static byte[] digest(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("SHA-256 is unavailable.", failure);
        }
    }
}
