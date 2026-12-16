package game.programtheflag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** One WebSocket connection controlling one complete team. */
public final class ProgramTheFlagClient implements AutoCloseable {
    private static final String CONTROLLER_CREDENTIAL_HEADER = "X-PTF-Controller-Credential";
    private static final String CONTROLLER_TEAM_HEADER = "X-PTF-Team-Id";
    private static final int TIMEOUT_SECONDS = 5;
    private static final int MAX_PENDING_SENDS = 16;
    private static final long KEYFRAME_RETRY_NANOS = TimeUnit.SECONDS.toNanos(1);

    /** Origin of a local connection failure reported to onClientError. */
    public enum ErrorKind {
        /** WebSocket I/O, handshake or connection timeout. */
        TRANSPORT,
        /** Received data could not be decoded as a valid game message. */
        PROTOCOL,
        /** A user-supplied callback threw an exception. */
        CALLBACK
    }

    /** Local failure with its category and optional underlying cause. */
    public static final class ClientException extends IllegalStateException {
        /** Local failure category retained with the exception. */
        private final ErrorKind kind;

        ClientException(ErrorKind kind, String message, Throwable cause) {
            super(message, cause);
            this.kind = kind;
        }

        /**
         * Identify the source of this local client failure.
         * @return Transport, protocol or callback failure category.
         */
        public ErrorKind kind() {
            return kind;
        }
    }

    private final URI uri;
    private final String teamId;
    private volatile String assignedTeamId;

    /**
     * Returns the team identifier assigned by the server.
     * @return Team identifier from the welcome message, or null before assignment.
     */
    public String assignedTeamId() { return assignedTeamId; }
    private final String clientName;
    private final String role;
    private final String credential;
    private Map<String,String> hostHeaders = Map.of();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build();
    private final ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final AtomicReference<Attempt> active = new AtomicReference<>();

    private volatile java.util.function.Function<Protocol.StateSnapshot, Protocol.ConfigureTeamPayload> lobbySetup;

    /**
     * Build a team configuration from the first lobby roster. The SDK sends readiness after the server acknowledges the configuration.
     * @param setup Function that builds overrides from a lobby snapshot.
     * @return This client for chaining callback registration.
     */
    public ProgramTheFlagClient lobbySetup(java.util.function.Function<Protocol.StateSnapshot, Protocol.ConfigureTeamPayload> setup) {
        lobbySetup = Objects.requireNonNull(setup);
        return this;
    }

    private volatile Consumer<JsonNode> configHandler = ignored -> {};
    private volatile BiConsumer<Protocol.StateSnapshot, Long> snapshotHandler = (ignored, tick) -> {};
    private volatile BiConsumer<Protocol.GameEvent, Long> eventHandler = (ignored, tick) -> {};
    private volatile Runnable readyHandler = () -> {};
    private volatile BiConsumer<JsonNode, Long> resultHandler = (ignored, tick) -> {};
    private volatile BiConsumer<Protocol.AckPayload, Long> ackHandler = (ignored, tick) -> {};
    private volatile BiConsumer<Protocol.PongPayload, Long> pongHandler = (ignored, tick) -> {};
    private volatile BiConsumer<Protocol.ScoreBreakPayload, Long> scoreBreakHandler = (ignored, tick) -> {};
    private volatile Consumer<Protocol.ServerError> errorHandler = ignored -> {};
    private volatile Consumer<ClientException> clientErrorHandler = ignored -> {};
    private volatile Runnable closeHandler = () -> {};

    /**
     * Prepare a team connection. Register callbacks, then call connect().
     * @param url Controller WebSocket URL issued by the game.
     * @param teamId Team identifier from the match or bracket.
     * @param credential Issued team-specific controller key.
     * @param clientName Diagnostic name sent in the join message.
     */
    public ProgramTheFlagClient(String url, String teamId, String credential, String clientName) {
        this(url, requireText(teamId, "teamId"), credential, clientName, "controller");
    }

    private ProgramTheFlagClient(String url, String teamId, String credential, String clientName, String role) {
        uri = URI.create(Objects.requireNonNull(url));
        this.teamId = teamId;
        this.credential = role.equals("host") ? null : requireText(credential, "credential");
        this.clientName = requireText(clientName, "clientName");
        this.role = role;
    }

    /**
     * Prepare a player connection using a private practice URL and key.
     * @param url Controller WebSocket URL issued by the game.
     * @param credential Issued team-specific controller key.
     * @param clientName Diagnostic name sent in the join message.
     * @return A disconnected client ready to configure and connect.
     */
    public static ProgramTheFlagClient practice(String url, String credential, String clientName) {
        return new ProgramTheFlagClient(url, null, credential, clientName, "practice");
    }

    /**
     * Prepare a controller for a browser-hosted Practice session.
     * @param name Client name sent in the Practice join.
     * @return A client ready to register callbacks and open a loopback listener.
     */
    public static ProgramTheFlagClient localPractice(String name) {
        return practice("", "local-practice", name);
    }

    /**
     * Listen for the official Local Practice page on an ephemeral loopback port.
     * @return A listener exposing the pairing code. Close it after play.
     */
    public LocalPracticeListener listenLocalPractice() {
        return listenLocalPractice("https://programtheflag.dev");
    }

    /**
     * Listen for a Local Practice page at a specific origin.
     * @param origin Exact trusted page origin, including the port when required.
     * @return A single-use listener. Close it to cancel pairing or end play.
     */
    public LocalPracticeListener listenLocalPractice(String origin) {
        return listenLocalPractice(origin, null);
    }

    LocalPracticeListener listenLocalPractice(String origin, String invite) {
        Objects.requireNonNull(origin);
        if (!role.equals(invite == null ? "practice" : "controller")) throw new IllegalStateException("Practice client required");
        var attempt = new Attempt(true);
        if (!active.compareAndSet(null, attempt)) throw new IllegalStateException("Client already active");
        attempt.local = true;
        try {
            return new LocalPracticeListener(origin, invite, attempt, error -> {
                if (error == null) attempt.finish(null, false);
                else attempt.fail(ErrorKind.TRANSPORT, "Local Practice listener failed", error);
            });
        } catch (RuntimeException error) {
            attempt.fail(ErrorKind.TRANSPORT, "could not start Local Practice listener", error);
            throw error;
        }
    }

    CompletableFuture<Void> awaitLocalWelcome() {
        var attempt = active.get();
        if (attempt == null || !attempt.local) return CompletableFuture.failedFuture(new IllegalStateException("Local listener closed"));
        return attempt.welcome.copy();
    }

    /**
     * Open the socket and wait for the server welcome. A duplicate attempt, rejected join or five-second welcome timeout completes the future exceptionally.
     * @return Future completed after the welcome message.
     */
    public CompletableFuture<Void> connect() {
        return connect(Map.of());
    }

    /**
     * Open the socket and wait for the server welcome. A duplicate attempt, rejected join or five-second welcome timeout completes the future exceptionally.
     * @param headers Additional headers for this handshake.
     * @return Future completed after the welcome message.
     */
    public CompletableFuture<Void> connect(Map<String, String> headers) {
        return connect(headers, false);
    }

    /**
     * Open the socket and wait for the server welcome. A duplicate attempt, rejected join or five-second welcome timeout completes the future exceptionally.
     * @param headers Additional headers for this handshake.
     * @param scoreBreaks True to request score countdown messages.
     * @return Future completed after the welcome message.
     */
    public CompletableFuture<Void> connect(Map<String, String> headers, boolean scoreBreaks) {
        Objects.requireNonNull(headers);
        var attempt = new Attempt(scoreBreaks);
        if (!active.compareAndSet(null, attempt)) {
            return CompletableFuture.failedFuture(new IllegalStateException("client already connecting or connected"));
        }
        var result = attempt.welcome.copy();
        result.whenComplete((ignored, failure) -> {
            if (result.isCancelled()) attempt.fail(ErrorKind.TRANSPORT, "connection attempt canceled", failure);
        });
        CompletableFuture.delayedExecutor(TIMEOUT_SECONDS, TimeUnit.SECONDS).execute(() -> {
            if (!attempt.welcome.isDone()) attempt.fail(ErrorKind.TRANSPORT, "timed out waiting for welcome", null);
        });
        try {
            var builder = httpClient.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS));
            if (scoreBreaks) builder.subprotocols("ptf-score-break-v2");
            headers.forEach((name, value) -> {
                if (!name.equalsIgnoreCase(CONTROLLER_CREDENTIAL_HEADER) && !name.equalsIgnoreCase(CONTROLLER_TEAM_HEADER)) {
                    builder.header(name, value);
                }
            });
            hostHeaders.forEach(builder::header);
            if (credential != null) builder.header(CONTROLLER_CREDENTIAL_HEADER, credential);
            if (teamId != null) {
                builder.header(CONTROLLER_TEAM_HEADER, URLEncoder.encode(teamId, StandardCharsets.UTF_8).replace("+", "%20"));
            }
            var querySeparator = uri.getRawQuery() == null ? "?" : "&";
            var metricsQuery = role.equals("controller") ? "&connectionMetrics=1&matchResult=1" : "";
            var stateUri = URI.create(uri.toASCIIString() + querySeparator + "asymmetricMaps=1&diagonalJails=1&stateFrame=4" + metricsQuery);
            builder.buildAsync(stateUri, attempt)
                    .whenComplete((socket, failure) -> {
                        if (failure != null) attempt.fail(ErrorKind.TRANSPORT, "could not open WebSocket", failure);
                    });
        } catch (RuntimeException failure) {
            attempt.fail(ErrorKind.TRANSPORT, "could not open WebSocket", failure);
        }
        return result;
    }

    /**
     * Test whether the socket has been welcomed and is open.
     * @return True while the accepted connection is open.
     */
    public boolean isConnected() {
        var attempt = active.get();
        return attempt != null && attempt.connected();
    }

    /**
     * Send one replacement batch during running play. Refresh active controls within 250 ms of
     * simulation time and respect maxInputRateHz. In hosted matches and tournaments, when all
     * IDs belong to your current roster, the SDK automatically omits commands with three zero
     * axes. Omitted units become neutral. An all-neutral batch still sends an empty input list.
     * Practice, unknown rosters and unverified batches retain every command.
     * @param inputs Commands for distinct units on your team. Each axis must be finite and within [-1, 1].
     * @throws IllegalStateException if disconnected
     * @throws IllegalArgumentException if a unit ID appears twice
     */
    public void sendInputs(List<Protocol.UnitInput> inputs) {
        var attempt = connectedAttempt();
        Objects.requireNonNull(inputs);
        var ids = new HashSet<String>();
        for (var input : inputs) {
            if (!ids.add(input.unitId())) throw new IllegalArgumentException("duplicate unit '" + input.unitId() + "'");
        }
        attempt.sendBatch(inputs, ids);
    }

    /**
     * Set your team's lobby display name and unit names, starting positions and headings. Omitted fields keep their current values. During a round-ending countdown only formation changes are allowed.
     * @param setup Lobby overrides for your team's name and units.
     * @throws IllegalStateException if disconnected
     */
    public void configureTeam(Protocol.ConfigureTeamPayload setup) {
        var attempt = connectedAttempt();
        attempt.send("configure_team", mapper.valueToTree(Objects.requireNonNull(setup)));
    }

    /**
     * Set or clear your team's lobby readiness. In practice, setting true starts play, including after a reset.
     * @param ready True when this team is ready to play.
     * @throws IllegalStateException if disconnected
     */
    public void setTeamReady(boolean ready) {
        var attempt = connectedAttempt();
        var payload = mapper.createObjectNode();
        payload.put("ready", ready);
        attempt.send("set_team_ready", payload);
    }

    static ProgramTheFlagClient host(String url, Map<String,String> headers) {
        var host = new ProgramTheFlagClient(url, null, null, "java-host", "host");
        host.hostHeaders = Map.copyOf(headers);
        return host;
    }

    /**
     * As host, apply a complete match configuration in the lobby. Fetch the defaults before editing field, teams, roster or timing.
     * @param config Complete match configuration, as returned by matchDefaults().
     * @throws IllegalStateException if disconnected or used on a non-host socket
     */
    public void configureMatch(JsonNode config) { hostCommand("configure_match", mapper.createObjectNode().set("config", config)); }
    /**
     * As host, start a standard match from its lobby. Check team readiness first if desired.
     * @throws IllegalStateException if disconnected or used on a non-host socket
     */
    public void startMatch() { hostCommand("start_match", mapper.createObjectNode()); }
    /**
     * As host, pause a running standard match and retain the current field state.
     * @throws IllegalStateException if disconnected or used on a non-host socket
     */
    public void pauseMatch() { hostCommand("pause_match", mapper.createObjectNode()); }
    /**
     * As host, continue a paused standard match.
     * @throws IllegalStateException if disconnected or used on a non-host socket
     */
    public void resumeMatch() { hostCommand("resume_match", mapper.createObjectNode()); }
    /**
     * As host, reset a standard match to its lobby, clearing scores and team readiness.
     * @throws IllegalStateException if disconnected or used on a non-host socket
     */
    public void resetMatch() { hostCommand("reset_match", mapper.createObjectNode()); }
    /**
     * As practice host, reset the arena with the supplied radius, movement stats and flagSpeedMultiplier. Released-stage presets have fixed stats.
     * @param stats Practice unit stats with radius, topSpeed, forwardAcceleration, rearwardAcceleration, lateralAcceleration, angularAcceleration and flagSpeedMultiplier.
     * @throws IllegalStateException if disconnected or used on a non-host socket
     */
    public void resetPractice(JsonNode stats) { hostCommand("reset_practice", mapper.createObjectNode().set("stats", stats)); }

    private void hostCommand(String type, ObjectNode payload) {
        if (!role.equals("host")) throw new IllegalStateException("a host connection is required");
        connectedAttempt().send(type, payload);
    }

    /**
     * Send a nonce to be echoed in a pong. Use the matching nonce to measure round-trip time.
     * @param nonce Nonblank token to correlate the pong.
     * @throws IllegalStateException if disconnected
     */
    public void ping(String nonce) {
        var attempt = connectedAttempt();
        var payload = mapper.createObjectNode();
        payload.put("nonce", requireText(nonce, "nonce"));
        attempt.send("ping", payload);
    }

    /**
     * Receive the authoritative match configuration, including roster, field and simulation rates.
     * @param handler Callback invoked when this notification arrives.
     * @return This client for chaining callback registration.
     */
    public ProgramTheFlagClient onConfig(Consumer<JsonNode> handler) {
        configHandler = Objects.requireNonNull(handler);
        return this;
    }

    /**
     * Receive the reconstructed state and its server tick. Use this callback to compute inputs for your own units during running play.
     * @param handler Callback invoked when this notification arrives.
     * @return This client for chaining callback registration.
     */
    public ProgramTheFlagClient onSnapshot(BiConsumer<Protocol.StateSnapshot, Long> handler) {
        snapshotHandler = Objects.requireNonNull(handler);
        return this;
    }

    /**
     * Receive a game event and its server tick, for example a tag, jailbreak or capture.
     * @param handler Callback invoked when this notification arrives.
     * @return This client for chaining callback registration.
     */
    public ProgramTheFlagClient onEvent(BiConsumer<Protocol.GameEvent, Long> handler) {
        eventHandler = Objects.requireNonNull(handler);
        return this;
    }

    /** Receive acknowledgement of team readiness.
     * @param handler callback
     * @return this client
     */
    public ProgramTheFlagClient onReady(Runnable handler) {
        readyHandler = Objects.requireNonNull(handler);
        return this;
    }

    /** Receive the authoritative result when a hosted match or fixture ends.
     * @param handler callback receiving the result payload and final tick
     * @return this client
     */
    public ProgramTheFlagClient onMatchResult(BiConsumer<JsonNode, Long> handler) {
        resultHandler = Objects.requireNonNull(handler);
        return this;
    }

    /**
     * Receive the accepted command sequence and server tick. For inputs, {@code appliedTick} is the earliest
     * eligible tick. A newer batch from the same team can supersede the accepted inputs.
     * @param handler Callback invoked when this notification arrives.
     * @return This client for chaining callback registration.
     */
    public ProgramTheFlagClient onAck(BiConsumer<Protocol.AckPayload, Long> handler) {
        ackHandler = Objects.requireNonNull(handler);
        return this;
    }

    /**
     * Receive the echoed ping nonce and server tick.
     * @param handler Callback invoked when this notification arrives.
     * @return This client for chaining callback registration.
     */
    public ProgramTheFlagClient onPong(BiConsumer<Protocol.PongPayload, Long> handler) {
        pongHandler = Objects.requireNonNull(handler);
        return this;
    }

    /**
     * Receive countdown updates and their server tick when enabled at connection time. A null countdown clears the display.
     * @param handler Callback invoked when this notification arrives.
     * @return This client for chaining callback registration.
     */
    public ProgramTheFlagClient onScoreBreak(BiConsumer<Protocol.ScoreBreakPayload, Long> handler) {
        scoreBreakHandler = Objects.requireNonNull(handler);
        return this;
    }

    /**
     * Receive a server rejection. Inspect code, relatedSequence, fieldPath and recoverable to decide whether to correct and retry a command.
     * @param handler Callback invoked when this notification arrives.
     * @return This client for chaining callback registration.
     */
    public ProgramTheFlagClient onError(Consumer<Protocol.ServerError> handler) {
        errorHandler = Objects.requireNonNull(handler);
        return this;
    }

    /**
     * Receive local transport, protocol or callback failures. Inspect the error category and cause.
     * @param handler Callback invoked when this notification arrives.
     * @return This client for chaining callback registration.
     */
    public ProgramTheFlagClient onClientError(Consumer<ClientException> handler) {
        clientErrorHandler = Objects.requireNonNull(handler);
        return this;
    }

    /**
     * Receive notification when this connection attempt ends. Reconnect with valid credentials if play should continue.
     * @param handler Callback invoked when this notification arrives.
     * @return This client for chaining callback registration.
     */
    public ProgramTheFlagClient onClose(Runnable handler) {
        closeHandler = Objects.requireNonNull(handler);
        return this;
    }

    /** Close this connection and release its transport. A subsequent connection starts a new command sequence. */
    @Override
    public void close() {
        var attempt = active.get();
        if (attempt != null) attempt.close();
    }

    private Attempt connectedAttempt() {
        var attempt = active.get();
        if (attempt == null || !attempt.connected()) throw new IllegalStateException("client is not connected");
        return attempt;
    }

    private record QueuedCommand(String text, long inputSequence) {}

    private enum ResetOrder { UNPAIRED, EVENT_FIRST, SNAPSHOT_FIRST }

    private final class Attempt implements WebSocket.Listener {
        private final boolean scoreBreaks;
        private volatile ConnectionMetrics metrics;
        private boolean local;
        private long setupSequence;
        private boolean expectingConfigFrame;
        private boolean reportedReady;
        private ResetOrder resetOrder = ResetOrder.UNPAIRED;
        private long readySequence;
        private final CompletableFuture<Void> welcome = new CompletableFuture<>();
        private StateFrameDecoder decoder = new StateFrameDecoder();
        private final StringBuilder partialText = new StringBuilder();
        private final ByteArrayOutputStream partialBinary = new ByteArrayOutputStream();
        private final ArrayDeque<QueuedCommand> sends = new ArrayDeque<>();
        private final Set<String> ownedUnits = new HashSet<>();
        private long sequence;
        private volatile long latestTick;
        private Long lastKeyframeRequest;
        private volatile WebSocket socket;
        private volatile boolean closing;

        Attempt(boolean scoreBreaks) { this.scoreBreaks = scoreBreaks; }

        boolean connected() {
            var current = socket;
            return welcome.isDone() && !welcome.isCompletedExceptionally() &&
                    !closing && current != null && !current.isOutputClosed();
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            socket = webSocket;
            if (active.get() != this) {
                webSocket.abort();
                return;
            }
            var payload = mapper.createObjectNode();
            payload.put("role", role);
            payload.put("teamId", teamId);
            payload.put("clientName", clientName);
            if (!local) payload.put("credential", credential);
            else CompletableFuture.delayedExecutor(TIMEOUT_SECONDS, TimeUnit.SECONDS).execute(() -> {
                if (!welcome.isDone()) fail(ErrorKind.TRANSPORT, "timed out waiting for welcome", null);
            });
            try {
                if (local && role.equals("controller")) webSocket.sendText("stateFrame=4", true);
                send("join", payload);
                webSocket.request(1);
            } catch (RuntimeException failure) {
                fail(ErrorKind.TRANSPORT, "could not send join", failure);
            }
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            if (active.get() != this) return null;
            if (closing) {
                webSocket.request(1);
                return null;
            }
            try {
                if (data.length() > StateFrameDecoder.MAX_BYTES - partialText.length()) {
                    throw new IllegalArgumentException("server control message is too large");
                }
                partialText.append(data);
                if (last) {
                    var message = partialText.toString();
                    partialText.setLength(0);
                    receive(mapper.readTree(message));
                }
                if (active.get() == this) webSocket.request(1);
            } catch (ClientException failure) {
                finish(failure, true);
            } catch (Exception failure) {
                fail(ErrorKind.PROTOCOL, "invalid server message", failure);
            }
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            if (active.get() != this) return null;
            if (closing) {
                webSocket.request(1);
                return null;
            }
            try {
                if (!connected()) throw new IllegalStateException("state arrived before welcome or after close");
                long receivedAt = metrics == null ? 0 : System.nanoTime();
                if (data.remaining() > StateFrameDecoder.MAX_BYTES - partialBinary.size()) {
                    throw new IllegalArgumentException("server state frame is too large");
                }
                var bytes = new byte[data.remaining()];
                data.get(bytes);
                partialBinary.writeBytes(bytes);
                if (last) {
                    var decoded = decoder.decode(partialBinary.toByteArray());
                    partialBinary.reset();
                    if (decoded == null) {
                        updateRoster(null);
                        long now = System.nanoTime();
                        if (lastKeyframeRequest == null || now - lastKeyframeRequest >= KEYFRAME_RETRY_NANOS) {
                            send("request_keyframe", mapper.createObjectNode());
                            lastKeyframeRequest = now;
                        }
                    } else {
                        lastKeyframeRequest = null;
                        if (decoded.fresh()) {
                            if (decoded.keyframe()) updateRoster(decoded.snapshot());
                            latestTick = decoded.tick();
                            measureSnapshot(decoded.snapshot(), receivedAt);
                            invoke(() -> snapshot(decoded.snapshot(), decoded.tick()));
                        }
                    }
                }
                if (active.get() == this) webSocket.request(1);
            } catch (ClientException failure) {
                finish(failure, true);
            } catch (Exception failure) {
                fail(ErrorKind.PROTOCOL, "invalid server state frame", failure);
            }
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            var error = welcome.isDone() && (statusCode == 1000 || statusCode == 1005)
                    ? null : new ClientException(ErrorKind.TRANSPORT, "WebSocket closed (" + statusCode + "): " + reason, null);
            finish(error, false);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable failure) {
            fail(ErrorKind.TRANSPORT, "WebSocket connection failed", failure);
        }

        void close() {
            var current = socket;
            if (!connected() && !closing) {
                fail(ErrorKind.TRANSPORT, "connection attempt canceled", null);
                return;
            }
            if (closing || current == null) return;
            closing = true;
            try {
                current.sendClose(WebSocket.NORMAL_CLOSURE, "client closed").whenComplete((ignored, failure) -> {
                    if (failure != null) fail(ErrorKind.TRANSPORT, "could not close WebSocket", failure);
                });
                CompletableFuture.delayedExecutor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .execute(() -> fail(ErrorKind.TRANSPORT, "WebSocket close timed out", null));
            } catch (RuntimeException failure) {
                fail(ErrorKind.TRANSPORT, "could not close WebSocket", failure);
            }
        }

        void fail(ErrorKind kind, String message, Throwable cause) {
            finish(new ClientException(kind, message, cause), true);
        }

        void finish(ClientException failure, boolean abort) {
            if (!active.compareAndSet(this, null)) return;
            var current = socket;
            if (abort && current != null) current.abort();
            if (!welcome.isDone()) {
                welcome.completeExceptionally(failure == null
                        ? new IllegalStateException("connection closed before welcome") : failure);
            }
            if (failure != null) report(failure);
            invoke(closeHandler);
        }

        // Only keyframes and full JSON snapshots establish ownership. Copy the
        // IDs before user callbacks can mutate the snapshot's lists.
        private synchronized void updateRoster(Protocol.StateSnapshot state) {
            ownedUnits.clear();
            if (local || !role.equals("controller") || state == null || state.units() == null) return;
            for (var unit : state.units()) {
                if (unit != null && teamId.equals(unit.teamId()) && unit.id() != null) ownedUnits.add(unit.id());
            }
        }

        private synchronized void sendBatch(List<Protocol.UnitInput> inputs, Set<String> ids) {
            // Validate membership before filtering so the server still sees unowned and oversized batches.
            if (!ownedUnits.isEmpty() && inputs.size() <= ownedUnits.size() && ownedUnits.containsAll(ids)) {
                inputs = inputs.stream().filter(u -> u.forward() != 0 || u.lateral() != 0 || u.turn() != 0).toList();
            }
            // Serialize the records directly into the outbound frame. Building
            // a second JSON tree for every unit dominated input allocations.
            send("unit_inputs", mapper.createObjectNode().putPOJO("inputs", inputs));
        }

        synchronized long send(String type, ObjectNode payload) {
            var current = socket;
            if (active.get() != this || closing || current == null || current.isOutputClosed()) {
                throw new ClientException(ErrorKind.TRANSPORT, "WebSocket is not open", null);
            }
            if (sends.size() >= MAX_PENDING_SENDS) {
                throw new ClientException(ErrorKind.TRANSPORT, "WebSocket send queue is full", null);
            }
            var envelope = mapper.createObjectNode();
            envelope.put("type", type);
            envelope.put("sequence", sequence + 1);
            envelope.put("tick", latestTick);
            envelope.set("payload", payload);
            String text;
            try {
                text = mapper.writeValueAsString(envelope);
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException(e.getMessage(), e);
            }
            sequence++;
            sends.addLast(new QueuedCommand(text, type.equals("unit_inputs") ? sequence : 0));
            if (sends.size() == 1) sendNext(current);
            return sequence;
        }

        private void sendNext(WebSocket current) {
            try {
                var command = sends.getFirst();
                var currentMetrics = metrics;
                if (currentMetrics != null && command.inputSequence() != 0) {
                    currentMetrics.sent(command.inputSequence(), System.nanoTime());
                }
                current.sendText(command.text(), true).orTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .whenComplete((ignored, failure) -> {
                            if (failure != null) {
                                fail(ErrorKind.TRANSPORT, "could not send WebSocket message", failure);
                                return;
                            }
                            synchronized (this) {
                                sends.removeFirst();
                                if (!sends.isEmpty() && active.get() == this && !closing) sendNext(current);
                            }
                        });
            } catch (RuntimeException failure) {
                fail(ErrorKind.TRANSPORT, "could not send WebSocket message", failure);
            }
        }

        private synchronized void reportMetrics(ConnectionMetrics current, long receivedAt) {
            if (!connected() || sends.size() >= MAX_PENDING_SENDS) return;
            var report = current.takeReport(mapper, receivedAt);
            if (report != null) send("connection_samples", report);
        }

        private void measureSnapshot(Protocol.StateSnapshot snapshot, long receivedAt) {
            var current = metrics;
            if (current != null) {
                current.snapshot(snapshot.phase().equals("running"), receivedAt);
                reportMetrics(current, receivedAt);
            }
        }

        void snapshot(Protocol.StateSnapshot state, long tick) {
            var setup = lobbySetup;
            expectingConfigFrame = false;
            if (!state.phase().equals("lobby")) {
                resetOrder = ResetOrder.UNPAIRED;
                setupSequence = 0;
                readySequence = 0;
            }
            else if (setup != null && setupSequence == 0) {
                setupSequence = send("configure_team", mapper.valueToTree(setup.apply(state)));
                resetOrder = resetOrder == ResetOrder.EVENT_FIRST ? ResetOrder.UNPAIRED : ResetOrder.SNAPSHOT_FIRST;
            }
            snapshotHandler.accept(state, tick);
        }

        private void receive(JsonNode envelope) throws Exception {
            if (envelope == null || !envelope.isObject() ||
                    StateFrameDecoder.jsonInteger(envelope.get("sequence")) == 0 ||
                    !envelope.path("type").isTextual() || !envelope.path("payload").isObject()) {
                throw new IllegalArgumentException("invalid server envelope");
            }
            var type = envelope.get("type").textValue();
            var tick = StateFrameDecoder.jsonInteger(envelope.get("tick"));
            var payload = envelope.get("payload");
            if (!welcome.isDone() && !type.equals("welcome") && !type.equals("error")) {
                throw new IllegalStateException("server message arrived before welcome");
            }
            var currentMetrics = metrics;
            long receivedAt = currentMetrics == null ? 0 : System.nanoTime();
            switch (type) {
                case "welcome" -> {
                    if (welcome.isDone() || !payload.path("connectionId").isTextual() ||
                            payload.get("connectionId").textValue().isEmpty() ||
                            !role.equals(payload.path("role").textValue()) ||
                            (role.equals("practice") ? payload.path("teamId").asText("").isEmpty() : !Objects.equals(teamId, payload.path("teamId").textValue()))) {
                        throw new IllegalArgumentException("unexpected welcome");
                    }
                    StateFrameDecoder.phase(payload.path("phase").textValue());
                    latestTick = tick;
                    if (role.equals("controller") && payload.path("connectionMetrics").asBoolean(false)) {
                        metrics = new ConnectionMetrics();
                    }
                    assignedTeamId = payload.path("teamId").textValue();
                    // The terminal relay forwards the browser's welcome unchanged.
                    if (role.equals("controller") && ("local-bot:" + assignedTeamId).equals(payload.get("connectionId").textValue())) {
                        decoder = new StateFrameDecoder(true);
                    }
                    welcome.complete(null);
                }
                case "match_result" -> {
                    var teams = payload.path("teams");
                    var winner = payload.path("winner");
                    if (!role.equals("controller") || !teams.isArray() || teams.size() < 2 || teams.size() > 8) {
                        throw new IllegalArgumentException("invalid match result");
                    }
                    boolean found = winner.isNull();
                    for (var team : teams) {
                        if (!team.path("id").isTextual() || !team.path("name").isTextual()
                                || !team.path("color").isTextual()
                                || StateFrameDecoder.jsonInteger(team.get("score")) > 0xffffffffL
                                || (team.has("flagPickups") && StateFrameDecoder.jsonInteger(team.get("flagPickups")) > 0xffffffffL)) {
                            throw new IllegalArgumentException("invalid final team score");
                        }
                        found |= winner.equals(team.get("id"));
                    }
                    if (!found) throw new IllegalArgumentException("invalid winner");
                    invoke(() -> resultHandler.accept(payload, tick));
                }
                case "match_config" -> {
                    updateRoster(null);
                    StateFrameDecoder.jsonInteger(payload.get("seed"));
                    if (payload.has("jailbreakCooldownSeconds")) {
                        long duration = StateFrameDecoder.jsonInteger(payload.get("jailbreakCooldownSeconds"));
                        if (duration < 1 || duration > 65535) throw new IllegalArgumentException("invalid jailbreak cooldown");
                    }
                    if (!payload.path("field").isObject() || !payload.path("teams").isArray() ||
                            !payload.path("roster").isArray() || !payload.path("terrain").isArray()) {
                        throw new IllegalArgumentException("invalid match configuration");
                    }
                    boolean ready = payload.path("teamSetup").path(assignedTeamId == null ? "" : assignedTeamId).path("ready").asBoolean(false);
                    if (reportedReady && !ready) {
                        setupSequence = 0;
                        readySequence = 0;
                    }
                    reportedReady = ready;
                    expectingConfigFrame = true;
                    if (currentMetrics != null) currentMetrics.resetSnapshot();
                    invoke(() -> configHandler.accept(payload));
                }
                case "state_snapshot" -> {
                    var snapshot = mapper.treeToValue(payload, Protocol.StateSnapshot.class);
                    updateRoster(snapshot);
                    latestTick = tick;
                    measureSnapshot(snapshot, receivedAt);
                    invoke(() -> snapshot(snapshot, tick));
                }
                case "game_event" -> {
                    if (StateFrameDecoder.jsonInteger(payload.get("eventId")) == 0 ||
                            !payload.path("kind").isTextual() || !payload.path("message").isTextual()) {
                        throw new IllegalArgumentException("invalid game event");
                    }
                    var event = mapper.treeToValue(payload, Protocol.GameEvent.class);
                    if (event.kind().equals("match_reset")) {
                        // A hosted reset can arrive after the lobby frame that already sent setup.
                        if (expectingConfigFrame || resetOrder != ResetOrder.SNAPSHOT_FIRST) {
                            setupSequence = 0;
                            readySequence = 0;
                            resetOrder = ResetOrder.EVENT_FIRST;
                        } else {
                            resetOrder = ResetOrder.UNPAIRED;
                        }
                    }
                    invoke(() -> eventHandler.accept(event, tick));
                }
                case "error" -> {
                    if (!payload.path("code").isTextual() || !payload.path("message").isTextual() ||
                            !payload.path("recoverable").isBoolean()) {
                        throw new IllegalArgumentException("invalid server error");
                    }
                    var error = mapper.treeToValue(payload, Protocol.ServerError.class);
                    if (currentMetrics != null && error.relatedSequence() != null) {
                        currentMetrics.ack(error.relatedSequence(), receivedAt, false);
                    }
                    invoke(() -> errorHandler.accept(error));
                    if (!error.recoverable() || !welcome.isDone()) {
                        var failure = new ClientException(ErrorKind.PROTOCOL, error.code() + ": " + error.message(), null);
                        finish(failure, true);
                    }
                }
                case "ack" -> {
                    var sequence = StateFrameDecoder.jsonInteger(payload.get("acknowledgedSequence"));
                    var applied = payload.get("appliedTick");
                    if (sequence == setupSequence) {
                        readySequence = send("set_team_ready", mapper.createObjectNode().put("ready", true));
                    }
                    if (sequence == readySequence) invoke(readyHandler);
                    var ack = new Protocol.AckPayload(sequence, applied == null || applied.isNull()
                            ? null : StateFrameDecoder.jsonInteger(applied));
                    if (currentMetrics != null) {
                        currentMetrics.ack(sequence, receivedAt, ack.appliedTick() != null);
                        reportMetrics(currentMetrics, receivedAt);
                    }
                    invoke(() -> ackHandler.accept(ack, tick));
                }
                case "pong" -> {
                    if (!payload.path("nonce").isTextual()) throw new IllegalArgumentException("invalid pong");
                    var pong = new Protocol.PongPayload(payload.get("nonce").textValue());
                    invoke(() -> pongHandler.accept(pong, tick));
                }
                case "score_break" -> {
                    var countdown = payload.path("countdown");
                    if (!countdown.isNull()) {
                        var teams = countdown.path("teamIds");
                        var seconds = StateFrameDecoder.jsonInteger(countdown.get("secondsRemaining"));
                        if (!teams.isArray() || teams.isEmpty() || teams.size() > 8 ||
                                seconds < 1 || seconds > 5 || !countdown.path("resetsField").isBoolean()) {
                            throw new IllegalArgumentException("invalid score countdown");
                        }
                        for (var team : teams) {
                            if (!team.isTextual() || team.textValue().isEmpty())
                                throw new IllegalArgumentException("invalid scoring team");
                        }
                    }
                    var scoreBreak = mapper.treeToValue(payload, Protocol.ScoreBreakPayload.class);
                    if (currentMetrics != null) currentMetrics.countdown(!countdown.isNull());
                    if (currentMetrics == null || scoreBreaks) invoke(() -> scoreBreakHandler.accept(scoreBreak, tick));
                }
                default -> throw new IllegalArgumentException("unknown server message: " + type);
            }
        }
    }

    private void invoke(Runnable callback) {
        try {
            callback.run();
        } catch (ClientException failure) {
            report(failure);
        } catch (RuntimeException failure) {
            report(new ClientException(ErrorKind.CALLBACK, "client callback threw", failure));
        }
    }

    private void report(ClientException error) {
        try {
            clientErrorHandler.accept(error);
        } catch (RuntimeException ignored) {
            // An error observer cannot interrupt connection cleanup or recursively report itself.
        }
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
        return value;
    }
}
