package game.programtheflag;

import java.net.InetSocketAddress;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.java_websocket.drafts.Draft;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.handshake.*;
import org.java_websocket.server.WebSocketServer;

/** One authenticated loopback connection to a Practice browser. */
public final class LocalPracticeListener implements AutoCloseable {
    private final CompletableFuture<String> pairing = new CompletableFuture<>();
    private final WebSocketServer server;
    private final Consumer<Exception> onStop;

    LocalPracticeListener(String origin, String invite, WebSocket.Listener listener, Consumer<Exception> onStop) {
        this.onStop = onStop;
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        String secret;
        int port = 0;
        if (invite == null) {
            secret = HexFormat.of().formatHex(bytes);
        } else {
            if (!invite.matches("[0-9]{1,5}\\.[a-f0-9]{48}")) throw new IllegalArgumentException("Invalid local invitation");
            port = Integer.parseInt(invite.substring(0, invite.indexOf('.')));
            if (port < 1024 || port > 65535) throw new IllegalArgumentException("Invalid loopback port");
            secret = invite.substring(invite.indexOf('.') + 1);
        }
        var claimed = new AtomicBoolean();
        server = new WebSocketServer(new InetSocketAddress("127.0.0.1", port), 1,
                List.of(new Draft_6455(List.of(), 512 * 1024))) {
            private Socket active;
            @Override public ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(
                    org.java_websocket.WebSocket conn, Draft draft, ClientHandshake req) throws InvalidDataException {
                if (!origin.equals(req.getFieldValue("Origin")) || !req.getResourceDescriptor().equals("/practice/" + secret)
                        || !claimed.compareAndSet(false, true)) throw new InvalidDataException(1008, "Pairing rejected");
                return super.onWebsocketHandshakeReceivedAsServer(conn, draft, req);
            }
            @Override public void onStart() { pairing.complete(getPort() + "." + secret); }
            @Override public void onOpen(org.java_websocket.WebSocket conn, ClientHandshake req) {
                active = new Socket(conn);
                listener.onOpen(active);
            }
            @Override public void onMessage(org.java_websocket.WebSocket conn, String text) { listener.onText(active, text, true); }
            @Override public void onMessage(org.java_websocket.WebSocket conn, ByteBuffer bytes) { listener.onBinary(active, bytes, true); }
            @Override public void onClose(org.java_websocket.WebSocket conn, int code, String reason, boolean remote) {
                if (active != null && active.peer == conn) listener.onClose(active, code, reason);
            }
            @Override public void onError(org.java_websocket.WebSocket conn, Exception error) {
                if (conn == null) {
                    onStop.accept(error);
                    pairing.completeExceptionally(error);
                } else if (active != null && active.peer == conn) listener.onError(active, error);
            }
        };
        server.start();
    }

    /**
     * Wait for the loopback port to be ready before displaying a code to the player.
     * @return A future containing the single-use pairing code.
     */
    public CompletableFuture<String> code() { return pairing.copy(); }
    @Override public void close() throws InterruptedException {
        try {
            server.stop(1000);
        } finally {
            onStop.accept(null);
            pairing.completeExceptionally(new CancellationException("Local Practice listener closed"));
        }
    }

    private record Socket(org.java_websocket.WebSocket peer) implements WebSocket {
        public CompletableFuture<WebSocket> sendText(CharSequence text, boolean last) {
            peer.send(text.toString()); return CompletableFuture.completedFuture(this);
        }
        public CompletableFuture<WebSocket> sendClose(int code, String reason) {
            peer.close(code, reason); return CompletableFuture.completedFuture(this);
        }
        public boolean isInputClosed() { return !peer.isOpen(); }
        public boolean isOutputClosed() { return !peer.isOpen(); }
        public void abort() { peer.closeConnection(1001, "Closed"); }
        public String getSubprotocol() { return ""; }
        public void request(long n) { /* Java-WebSocket delivers complete frames directly. */ }
        public CompletableFuture<WebSocket> sendBinary(ByteBuffer b, boolean last) { throw new UnsupportedOperationException(); }
        public CompletableFuture<WebSocket> sendPing(ByteBuffer b) { throw new UnsupportedOperationException(); }
        public CompletableFuture<WebSocket> sendPong(ByteBuffer b) { throw new UnsupportedOperationException(); }
    }
}
