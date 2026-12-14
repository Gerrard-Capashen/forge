package forge.mtga.peer;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.Socket;

/** A peer socket owns exactly one pre-game slot. */
final class CommanderLobbyClient implements AutoCloseable {
    private final PeerLink link;
    private volatile CommanderLobby.View view;
    private final CommanderTransport.Endpoint endpoint;
    final int slot;

    CommanderLobbyClient(int port, String invite, String fingerprint, String name) throws IOException {
        this(CommanderTransport.localEndpoint(), port, invite, fingerprint, name);
    }

    static CommanderLobbyClient joinLan(String host, int port, String invite, String fingerprint, String name)
            throws IOException {
        return joinLan(host, port, invite, fingerprint, name, CommanderLobby.Cosmetics.DEFAULT);
    }

    static CommanderLobbyClient joinLan(String host, int port, String invite, String fingerprint, String name,
                                       CommanderLobby.Cosmetics cosmetics) throws IOException {
        var decoded = CommanderTransport.decodeInvitation(invite);
        return new CommanderLobbyClient(CommanderTransport.lanEndpoint(host, decoded.pin()), port,
                decoded.credential(), fingerprint, name, null, cosmetics);
    }

    CommanderLobbyClient(CommanderTransport.Endpoint endpoint, int port, String invite, String fingerprint,
                                 String name) throws IOException {
        this(endpoint, port, invite, fingerprint, name, null);
    }

    CommanderLobbyClient(CommanderTransport.Endpoint endpoint, int port, String invite, String fingerprint,
                         String name, java.security.PrivateKey friendKey) throws IOException {
        this(endpoint, port, invite, fingerprint, name, friendKey, CommanderLobby.Cosmetics.DEFAULT);
    }

    CommanderLobbyClient(CommanderTransport.Endpoint endpoint, int port, String invite, String fingerprint,
                         String name, java.security.PrivateKey friendKey, CommanderLobby.Cosmetics cosmetics) throws IOException {
        if (!invite.matches("[2-4]-[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid lobby invitation");
        slot = invite.charAt(0) - '0';
        this.endpoint = endpoint;
        Socket socket = endpoint.connect(port, 4000);
        try {
            link = new PeerLink(socket);
            link.setReadTimeout(5000);
            var hello = new JsonObject();
            hello.addProperty("slot", slot);
            hello.addProperty("invite", invite);
            hello.addProperty("fp", fingerprint);
            hello.addProperty("v", CommanderLobby.VERSION);
            hello.addProperty("name", CommanderDecks.label(name, "Guest"));
            hello.add("cosmetics", CommanderLobby.JSON.toJsonTree(cosmetics));
            link.sendText(PeerLink.HELLO, hello.toString());
            var frame = link.read();
            if (frame != null && frame.type() == CommanderLobby.FRIEND_CHALLENGE) {
                if (friendKey == null || frame.body().length != 43) throw new IOException("Accept the matching friend invitation first.");
                byte[] challenge = CommanderInviteCrypto.decode(frame.text(), 32);
                if (challenge.length != 32) throw new IOException("Malformed Commander seat challenge.");
                try {
                    link.sendText(CommanderLobby.FRIEND_PROOF, CommanderInviteCrypto.encode(CommanderInviteCrypto.sign(friendKey, challenge)));
                } catch (java.security.GeneralSecurityException failure) {
                    throw new IOException("Could not prove possession of the Commander seat key.");
                }
                frame = link.read();
            } else if (friendKey != null && frame != null && frame.type() != PeerLink.REJECT) {
                throw new IOException("The host did not verify the friend grant.");
            }
            receive(frame);
        } catch (IOException | RuntimeException failure) {
            socket.close();
            throw failure;
        }
    }

    CommanderLobby.View view() { return view; }
    CommanderTransport.Endpoint endpoint() { return endpoint; }

    CommanderLobby.View status() throws IOException { return send(command("status")); }

    CommanderLobby.View deck(CommanderDecks.Choice deck) throws IOException {
        return deck(deck, null);
    }

    CommanderLobby.View deck(CommanderDecks.Choice deck, CommanderLobby.Cosmetics cosmetics) throws IOException {
        var command = command("deck");
        command.add("deck", CommanderLobby.JSON.toJsonTree(deck));
        if (cosmetics != null) command.add("cosmetics", CommanderLobby.JSON.toJsonTree(cosmetics));
        return send(command);
    }

    CommanderLobby.View ready(boolean ready) throws IOException {
        var command = command("ready");
        command.addProperty("ready", ready);
        return send(command);
    }

    synchronized CommanderLobby.View send(JsonObject command) throws IOException {
        link.sendText(CommanderLobby.COMMAND, command.toString());
        return receive();
    }

    private CommanderLobby.View receive() throws IOException {
        return receive(link.read());
    }

    private CommanderLobby.View receive(PeerLink.Frame frame) throws IOException {
        if (frame == null) throw new IOException("The host closed the lobby");
        if (frame.type() == PeerLink.REJECT) throw new IllegalArgumentException(frame.text());
        if (frame.type() != CommanderLobby.STATUS || frame.body().length > 65536)
            throw new IOException("Incompatible lobby response");
        return view = CommanderLobby.JSON.fromJson(frame.text(), CommanderLobby.View.class);
    }

    private static JsonObject command(String action) {
        var command = new JsonObject();
        command.addProperty("action", action);
        return command;
    }

    @Override public void close() { link.close(); }
}
