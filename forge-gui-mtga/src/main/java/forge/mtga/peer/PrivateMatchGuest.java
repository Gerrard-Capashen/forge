package forge.mtga.peer;

import com.google.gson.JsonObject;
import com.wizards.mtga.gre.ClientToGREMessage;
import com.wizards.mtga.gre.MatchServiceToClientMessage;
import forge.mtga.net.GameBackend;
import forge.mtga.net.MatchSession;

import java.io.IOException;
import java.net.Socket;
import java.util.function.Consumer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** A loopback Match Door attachment for one native client. A new connection may reuse its seat invite. */
public final class PrivateMatchGuest implements GameBackend, AutoCloseable {
    private static final System.Logger LOG = System.getLogger(PrivateMatchGuest.class.getName());
    private final CommanderTransport.Endpoint endpoint;
    private final int forwardedPort;
    private final int seat;
    private final String invite;
    private final String fingerprint;
    private final Consumer<Boolean> interrupted;
    private final Runnable completed;
    private volatile PeerLink link;
    private volatile MatchSession local;
    private final ArrayBlockingQueue<PeerLink.Frame> outgoing = new ArrayBlockingQueue<>(128);
    private static final PeerLink.Frame STOP = new PeerLink.Frame(-1, PrivateMatchHost.EMPTY);

    public PrivateMatchGuest(int forwardedPort, int seat, String invite, String fingerprint) {
        this(CommanderTransport.localEndpoint(), forwardedPort, seat, invite, fingerprint);
    }

    PrivateMatchGuest(CommanderTransport.Endpoint endpoint, int forwardedPort, int seat, String invite, String fingerprint) {
        this(endpoint, forwardedPort, seat, invite, fingerprint, ignored -> {});
    }

    PrivateMatchGuest(CommanderTransport.Endpoint endpoint, int forwardedPort, int seat, String invite, String fingerprint,
                      Consumer<Boolean> interrupted) {
        this(endpoint, forwardedPort, seat, invite, fingerprint, interrupted, () -> {});
    }

    PrivateMatchGuest(CommanderTransport.Endpoint endpoint, int forwardedPort, int seat, String invite, String fingerprint,
                      Consumer<Boolean> interrupted, Runnable completed) {
        this.endpoint = endpoint;
        this.forwardedPort = forwardedPort;
        this.seat = seat;
        this.invite = invite;
        this.fingerprint = fingerprint;
        this.interrupted = interrupted;
        this.completed = completed;
    }

    @Override public synchronized void onConnect(MatchSession session, ClientToGREMessage connect) {
        if (local != null) return;
        local = session;
        PrivateMatchHost.daemon("private-guest-reader", () -> run(connect));
    }

    private void run(ClientToGREMessage connect) {
        boolean admitted = false;
        boolean complete = false;
        boolean hostEnded = false;
        try (Socket socket = endpoint.connect(forwardedPort, 5000)) {
            var peer = new PeerLink(socket);
            synchronized (this) {
                if (local == null) return;
                link = peer;
            }
            peer.setReadTimeout(PrivateMatchHost.READ_TIMEOUT);
            JsonObject hello = new JsonObject();
            hello.addProperty("seat", seat);
            hello.addProperty("invite", invite);
            hello.addProperty("fp", fingerprint);
            hello.addProperty("v", PrivateMatchHost.VERSION);
            peer.sendText(PeerLink.HELLO, hello.toString());
            PeerLink.Frame response = peer.read();
            if (response == null || response.type() != PeerLink.HELLO_OK) {
                LOG.log(System.Logger.Level.WARNING, "Private host declined admission or closed the connection; check the invite and build compatibility");
                return;
            }
            admitted = true;
            peer.send(PeerLink.CONNECT, connect.toByteArray());
            PrivateMatchHost.daemon("private-guest-writer", () -> write(peer));
            PeerLink.Frame frame;
            while ((frame = peer.read()) != null) {
                if (frame.type() == PrivateMatchHost.HEARTBEAT) continue;
                if (frame.type() == PeerLink.BYE) {
                    hostEnded = true;
                    break;
                }
                if (frame.type() != PeerLink.TO_GUEST) return;
                MatchSession session = local;
                if (session == null) return;
                var message = MatchServiceToClientMessage.parseFrom(frame.body()).toBuilder();
                if (!complete && message.getMatchGameRoomStateChangedEvent().getGameRoomInfo().getStateType()
                        == com.wizards.mtga.gre.MatchGameRoomStateType.MatchGameRoomStateType_MatchCompleted) {
                    complete = true;
                    completed.run();
                }
                session.send(message, message.getRequestId());
            }
        } catch (IOException failure) {
            if (!admitted && local != null) {
                LOG.log(System.Logger.Level.WARNING, "Private game connection failed on port {0}: {1}",
                        forwardedPort, failure.getMessage());
            }
        } finally {
            if (!complete && local != null) interrupted.accept(hostEnded);
            close();
        }
    }

    private void write(PeerLink peer) {
        try {
            while (true) {
                PeerLink.Frame next = outgoing.poll(5, TimeUnit.SECONDS);
                if (next == STOP) return;
                if (next == null) peer.send(PrivateMatchHost.HEARTBEAT, PrivateMatchHost.EMPTY);
                else peer.send(next.type(), next.body());
            }
        } catch (IOException | InterruptedException ignored) {
            peer.close(); // The reader owns reporting the interruption and closing Match Door.
        }
    }

    @Override public void onClientMessage(MatchSession session, ClientToGREMessage msg) {
        if (session == local && !outgoing.offer(new PeerLink.Frame(PeerLink.MSG, msg.toByteArray()))) close();
    }

    @Override public void onDisconnect(MatchSession session) { if (session == local) close(); }

    @Override public synchronized void close() {
        MatchSession session = local;
        local = null;
        if (link != null) link.close();
        outgoing.clear();
        outgoing.offer(STOP);
        if (session != null) session.close();
    }
}
