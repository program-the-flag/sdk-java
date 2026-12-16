package game.programtheflag;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.junit.jupiter.api.Test;
import org.msgpack.core.MessagePack;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

final class ClientLifecycleTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void jailbreakCooldownState() throws Exception {
        var decoder = new StateFrameDecoder();
        assertEquals(Map.of("blue", 450), decoder.decode(state("cooldown")).snapshot().jailbreakCooldownTicks());
        var next = decoder.decode(state("cooldownDynamic")).snapshot();
        assertEquals(Map.of("blue", 447), next.jailbreakCooldownTicks());
        assertEquals(89, next.clock().secondsRemaining());
    }

    @Test
    void overtimeState() throws Exception {
        var decoder = new StateFrameDecoder();
        var first = decoder.decode(state("overtime")).snapshot();
        assertTrue(first.clock().overtime());
        assertEquals(90, first.clock().secondsRemaining());
        assertEquals(3, first.scores().get(1).flagPickups());
        var next = decoder.decode(state("overtimeDynamic")).snapshot();
        assertEquals(89, next.clock().secondsRemaining());
        assertEquals(4, next.scores().get(1).flagPickups());
    }

    private record Headers(String access, String credential, String team) {}

    @Test
    void delayedTournamentFramesCannotSpendIdleTimeOnABurst() {
        var loop = new BotRunner.InputLoop();
        loop.period = Math.ceilDiv(1_000_000_000L, 15);
        long now = loop.nextInput + 5_000_000_000L;
        for (int i = 0; i < 300; i++, now += loop.period) {
            assertTrue(loop.canSend(now));
            loop.sent(now);
            assertFalse(loop.canSend(now));
            assertFalse(loop.canSend(now + loop.period / 2));
        }
    }

    @Test
    void runnerRepeatsOpeningAndDeliversOneCallbackPerReset() throws Exception {
        record Call(String action, long tick, double seconds) {}
        var calls = new LinkedBlockingQueue<Call>();
        var lifecycle = new BotRunner.Lifecycle(new BotRunner.Strategy() {
            @Override public void onReset(BotRunner.ResetReason reason, BotRunner.Context context) {
                calls.add(new Call(reason.name(), context.tick(), context.elapsedSeconds()));
            }

            @Override public Protocol.ConfigureTeamPayload setup(Protocol.StateSnapshot state, BotRunner.Context context) {
                calls.add(new Call("setup", context.tick(), context.elapsedSeconds()));
                return BotRunner.Strategy.super.setup(state, context);
            }

            @Override public List<Protocol.UnitInput> inputs(Protocol.StateSnapshot state, BotRunner.Context context) {
                String action = context.elapsedSeconds() < 3 ? "hold" : "attack";
                calls.add(new Call(action, context.tick(), context.elapsedSeconds()));
                return List.of();
            }
        });
        String config = """
                {"seed":1,"field":{},"teams":[],"roster":[],"terrain":[],"tickRateHz":%d,"maxInputRateHz":20}
                """;
        String running = """
                {"phase":"running","scores":[],"teams":[],"units":[],"flags":[]}
                """;
        String lobby = running.replace("running", "lobby");
        String paused = running.replace("running", "paused");
        String reset = "{\"eventId\":4,\"kind\":\"match_reset\",\"message\":\"reset\"}";
        String round = "{\"eventId\":3,\"kind\":\"round_reset\",\"message\":\"reset\"}";
        try (var server = new Fixture(); var client = server.client()) {
            lifecycle.bind(client, "red", "Runners", false);
            var connected = client.connect();
            var peer = server.join();
            welcome(peer);
            connected.get(2, TimeUnit.SECONDS);
            send(peer, "match_config", 0, config.formatted(20));
            send(peer, "state_snapshot", 0, lobby);
            send(peer, "state_snapshot", 0, lobby);
            assertEquals(new Call("setup", 0, 0), calls.poll(2, TimeUnit.SECONDS));
            for (int hz : List.of(20, 60)) {
                send(peer, "state_snapshot", hz / 2, running);
                send(peer, "state_snapshot", hz / 2, paused);
                send(peer, "state_snapshot", hz / 2, running);
                send(peer, "state_snapshot", 3 * hz, running);
                assertEquals(new Call("hold", hz / 2, 0.5), calls.poll(2, TimeUnit.SECONDS));
                assertEquals(new Call("hold", hz / 2, 0.5), calls.poll(2, TimeUnit.SECONDS));
                assertEquals(new Call("attack", 3 * hz, 3), calls.poll(2, TimeUnit.SECONDS));
                send(peer, "game_event", 4 * hz, round.replace("round_reset", "scored"));
                send(peer, "game_event", 5 * hz, round);
                send(peer, "game_event", 5 * hz, round);
                send(peer, "state_snapshot", 6 * hz, running);
                assertEquals(new Call("ROUND", 5 * hz, 5), calls.poll(2, TimeUnit.SECONDS));
                assertEquals(new Call("attack", 6 * hz, 6), calls.poll(2, TimeUnit.SECONDS));

                if (hz == 20) send(peer, "game_event", 0, reset);
                send(peer, "match_config", 0, config.formatted(60));
                send(peer, "state_snapshot", 0, lobby);
                if (hz == 60) send(peer, "game_event", 0, reset);
                send(peer, "state_snapshot", 0, lobby);
                assertEquals(new Call("MATCH", 0, 0), calls.poll(2, TimeUnit.SECONDS));
                assertEquals(new Call("setup", 0, 0), calls.poll(2, TimeUnit.SECONDS));
            }
            send(peer, "state_snapshot", 90, running);
            assertEquals(new Call("hold", 90, 1.5), calls.poll(2, TimeUnit.SECONDS));
        }
        // A reconnect in play preserves memory. A missed lobby with a tick rewind starts a new fixture.
        for (int tick : List.of(120, 30, 0)) {
            try (var server = new Fixture(); var client = server.client()) {
                lifecycle.bind(client, "red", "Runners", false);
                var connected = client.connect();
                var peer = server.join();
                welcome(peer);
                connected.get(2, TimeUnit.SECONDS);
                send(peer, "match_config", tick, config.formatted(60));
                send(peer, "state_snapshot", tick, tick == 0 ? lobby : running);
                if (tick < 120) assertEquals(new Call("MATCH", tick, tick / 60.0), calls.poll(2, TimeUnit.SECONDS));
                assertEquals(new Call(tick == 0 ? "setup" : "hold", tick, tick / 60.0), calls.poll(2, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void lobbySetupSurvivesEitherResetDeliveryOrder() throws Exception {
        try (var server = new Fixture(); var client = server.client()) {
            client.lobbySetup(state -> new Protocol.ConfigureTeamPayload("Runners", List.of()));
            var connected = client.connect();
            var peer = server.join();
            welcome(peer);
            connected.get(2, TimeUnit.SECONDS);
            String state = "{\"phase\":\"%s\",\"scores\":[],\"teams\":[],\"units\":[],\"flags\":[]}";
            String reset = "{\"eventId\":1,\"kind\":\"match_reset\",\"message\":\"match reset\"}";
            for (boolean snapshotFirst : List.of(true, false)) {
                send(peer, "state_snapshot", 8, state.formatted("running"));
                if (!snapshotFirst) send(peer, "game_event", 0, reset);
                send(peer, "state_snapshot", 0, state.formatted("lobby"));
                var setup = server.next().message();
                assertEquals("configure_team", setup.get("type").asText());
                if (snapshotFirst) send(peer, "game_event", 0, reset);
                send(peer, "ack", 0, "{\"acknowledgedSequence\":" + setup.get("sequence") + "}");
                var ready = server.next().message();
                assertEquals("set_team_ready", ready.get("type").asText());
                var acknowledged = new CompletableFuture<Void>();
                client.onReady(() -> acknowledged.complete(null));
                send(peer, "ack", 0, "{\"acknowledgedSequence\":" + ready.get("sequence") + "}");
                acknowledged.get(2, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void canceledLocalPairingReleasesTheClient() throws Exception {
        try (var client = ProgramTheFlagClient.localPractice("fixture")) {
            var first = client.listenLocalPractice();
            var firstCode = first.code().get(2, TimeUnit.SECONDS);
            first.close();
            try (var second = client.listenLocalPractice()) {
                assertNotEquals(firstCode, second.code().get(2, TimeUnit.SECONDS));
            }
            var pending = client.listenLocalPractice();
            var code = pending.code();
            pending.close();
            assertTrue(code.isDone());
            try (var retry = client.listenLocalPractice()) {
                assertNotNull(retry.code().get(2, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void sendsExtraHeadersOnlyOnTheRequestedHandshake() throws Exception {
        try (var server = new Fixture(); var client = server.client()) {
            var first = client.connect(Map.of(
                    "Cf-Access-Token", "fixture-token",
                    "x-ptf-controller-credential", "cannot-override",
                    "x-ptf-team-id", "cannot-override"));
            var join = server.next();
            assertEquals(new Headers("fixture-token", "fixture", "red"), server.headers.poll(2, TimeUnit.SECONDS));
            assertEquals("fixture", join.message().get("payload").get("credential").textValue());
            assertFalse(join.message().toString().contains("fixture-token"));
            join.socket().close(1000);
            assertThrows(ExecutionException.class, () -> first.get(2, TimeUnit.SECONDS));

            var second = client.connect();
            var peer = server.join();
            assertEquals(new Headers("", "fixture", "red"), server.headers.poll(2, TimeUnit.SECONDS));
            welcome(peer);
            second.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void negotiatesScoreBreaksAndDispatchesControllerEvents() throws Exception {
        try (var server = new Fixture(); var client = server.client()) {
            var received = new LinkedBlockingQueue<JsonNode>();
            java.util.function.BiConsumer<Object, Long> collect = (payload, tick) -> {
                var event = JSON.createObjectNode().put("tick", tick);
                event.set("payload", JSON.valueToTree(payload));
                received.add(event);
            };
            client.onAck(collect::accept).onPong(collect::accept).onScoreBreak(collect::accept);
            var connected = client.connect(Map.of("Cf-Access-Token", "test"), true);
            var peer = server.join();
            assertEquals("ptf-score-break-v2", peer.getProtocol().getProvidedProtocol());
            assertEquals(new Headers("test", "fixture", "red"), server.headers.poll(2, TimeUnit.SECONDS));
            welcome(peer);
            connected.get(2, TimeUnit.SECONDS);
            for (var message : fixture("controller-events")) {
                peer.send(message.toString());
                var result = received.poll(2, TimeUnit.SECONDS);
                assertNotNull(result);
                assertEquals(message.get("tick").longValue(), result.get("tick").longValue());
                assertEquals(message.get("payload"), JSON.readTree(result.get("payload").toString()));
            }
            var baseline = new CompletableFuture<Void>();
            client.onSnapshot((state, tick) -> baseline.complete(null));
            peer.send(state("keyframe"));
            baseline.get(2, TimeUnit.SECONDS);
            var closed = new CompletableFuture<Void>();
            client.onClose(() -> closed.complete(null));
            peer.send("""
                    {"type":"score_break","sequence":6,"tick":14,"payload":{}}
                    """);
            closed.get(2, TimeUnit.SECONDS);
            var second = client.connect();
            peer = server.join();
            assertEquals("", peer.getProtocol().getProvidedProtocol());
            welcome(peer);
            second.get(2, TimeUnit.SECONDS);
            peer.send(state("dynamic"));
            assertEquals("request_keyframe", server.next().message().get("type").textValue());
        }
    }

    @Test
    void receivesFinalResultBeforeClose() throws Exception {
        try (var server = new Fixture(); var client = server.client()) {
            var result = new CompletableFuture<String>();
            client.onMatchResult((payload, tick) -> result.complete(payload.path("winner").asText() + "@" + tick));
            var connected = client.connect();
            var peer = server.join();
            welcome(peer);
            connected.get(2, TimeUnit.SECONDS);
            send(peer, "match_result", 45, """
                    {"winner":"red","decision":"pickups","tournament":null,"teams":[
                    {"id":"red","name":"Red","color":"#ff0000","score":0,"flagPickups":2},
                    {"id":"blue","name":"Blue","color":"#0000ff","score":0,"flagPickups":1}]}
                    """);
            peer.close();
            assertEquals("red@45", result.get(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void controllersSendTeamSetupBeforeReadiness() throws Exception {
        for (var role : List.of("controller", "practice")) {
            try (var server = new Fixture();
                    var client = role.equals("practice") ? server.practiceClient() : server.client()) {
                var connected = client.connect();
                var peer = server.join();
                var teamId = role.equals("practice") ? "player" : "red";
                var query = List.of(java.net.URI.create(peer.getResourceDescriptor()).getRawQuery().split("&"));
                assertTrue(query.contains("asymmetricMaps=1"));
                assertTrue(query.contains("diagonalJails=1"));
                assertEquals(role.equals("controller"), query.contains("connectionMetrics=1"));
                assertEquals(role.equals("controller"), query.contains("matchResult=1"));
                assertEquals(new Headers("", "fixture", role.equals("practice") ? "" : teamId),
                        server.headers.poll(2, TimeUnit.SECONDS));
                peer.send("""
                        {"type":"welcome","sequence":1,"tick":10,
                        "payload":{"connectionId":"fixture","role":"%s","teamId":"%s","phase":"lobby"}}
                        """.formatted(role, teamId));
                connected.get(2, TimeUnit.SECONDS);
                client.configureTeam(new Protocol.ConfigureTeamPayload("The Runners", List.of(
                        new Protocol.UnitSetup("red-runner-1", "Scout", new Protocol.Vec2(16.5f, 24.5f), -0.5f),
                        new Protocol.UnitSetup("red-runner-2", "Guard", null))));
                client.setTeamReady(true);
                assertEquals(fixture("configure-team"), server.next().message());
                assertEquals(fixture("set-team-ready"), server.next().message());
            }
        }
    }

    @Test
    void sendInputsValidatesBeforeOmittingNeutralRowsAndPreservesOrdering() throws Exception {
        var idle = new Protocol.UnitInput("red-1", -0.0f, 0, 0);
        var turn = new Protocol.UnitInput("red-2", 0, 0, -0.5f);
        var sidestep = new Protocol.UnitInput("red-3", 0, 0.25f, 0);
        var foreign = new Protocol.UnitInput("blue-1", 0, 0, 0);
        var unknown = new Protocol.UnitInput("unknown", 0, 0, 0);
        try (var server = new Fixture(); var client = server.client()) {
            assertThrows(IllegalStateException.class, () -> client.sendInputs(List.of()));
            var ready = client.connect();
            var peer = server.join();
            welcome(peer);
            ready.get(2, TimeUnit.SECONDS);
            client.sendInputs(List.of(idle));
            assertInputs(server, 2, 10, List.of(idle)); // no roster yet

            var batch = List.of(turn, idle, sidestep);
            client.onSnapshot((state, tick) -> {
                state.units().clear(); // User edits cannot change which IDs the server assigned.
                client.sendInputs(batch);
            });
            send(peer, "state_snapshot", 11, """
                    {"phase":"running","scores":[],"teams":[],"flags":[],"units":[
                      {"id":"red-1","teamId":"red"},
                      {"id":"red-2","teamId":"red","jailed":true},
                      {"id":"red-3","teamId":"red"},
                      {"id":"blue-1","teamId":"blue"}]}
                    """);
            assertInputs(server, 3, 11, List.of(turn, sidestep));
            assertThrows(IllegalArgumentException.class, () -> client.sendInputs(List.of(idle, idle)));
            assertThrows(IllegalArgumentException.class, () -> client.sendInputs(List.of(unknown, unknown)));
            assertThrows(IllegalArgumentException.class, () -> new Protocol.UnitInput("red-1", 0, Float.NaN, 0));
            assertThrows(IllegalArgumentException.class, () -> new Protocol.UnitInput("red-1", 0, 0, 1.01f));
            client.sendInputs(List.of(idle));
            client.sendInputs(List.of());
            var forward = new Protocol.UnitInput("red-1", Float.MIN_VALUE, 0, 0);
            var active = List.of(turn, forward, sidestep);
            client.sendInputs(active);
            assertInputs(server, 4, 11, List.of());
            assertInputs(server, 5, 11, List.of());
            assertInputs(server, 6, 11, active);
            int seq = 7;
            for (var invalid : List.of(List.of(idle, foreign), List.of(unknown, idle), List.of(idle, turn, sidestep, foreign))) {
                client.sendInputs(invalid);
                assertInputs(server, seq++, 11, invalid);
            }
            var escaped = List.of(new Protocol.UnitInput("é\"\\\n", -0.0f, Float.MIN_VALUE, 0.9234567f));
            client.sendInputs(escaped);
            assertInputs(server, seq, 11, escaped);
        }
    }

    @Test
    void inputRosterFollowsBinaryStateAndExpiresOnConfigurationAndReconnect() throws Exception {
        var idle = List.of(new Protocol.UnitInput("red-runner-1", 0, 0, 0));
        try (var server = new Fixture(); var client = server.client()) {
            var ready = client.connect();
            var peer = server.join();
            welcome(peer);
            ready.get(2, TimeUnit.SECONDS);
            client.onSnapshot((state, tick) -> client.sendInputs(idle));
            peer.send(state("keyframe"));
            peer.send(state("dynamic"));
            assertInputs(server, 2, 20, List.of());
            assertInputs(server, 3, 23, List.of());

            client.onConfig(config -> client.sendInputs(idle));
            send(peer, "match_config", 23, """
                    {"seed":1,"field":{},"teams":[],"roster":[],"terrain":[]}
                    """);
            assertInputs(server, 4, 23, idle);
            send(peer, "state_snapshot", 24, """
                    {"phase":"running","scores":[],"teams":[],"flags":[],"units":[{"id":"red-runner-1","teamId":"red"}]}
                    """);
            assertInputs(server, 5, 24, List.of());
            var closed = new CompletableFuture<Void>();
            client.onClose(() -> closed.complete(null));
            peer.close(1000);
            closed.get(2, TimeUnit.SECONDS);
            ready = client.connect();
            welcome(server.join());
            ready.get(2, TimeUnit.SECONDS);
            client.sendInputs(idle);
            assertInputs(server, 2, 10, idle);
        }
    }

    @Test
    void sendInputsKeepsPracticeCommandsEvenOnInvitedControllerSockets() throws Exception {
        var idle = List.of(new Protocol.UnitInput("red-runner-1", 0, 0, 0));
        try (var server = new Fixture(); var client = server.practiceClient()) {
            var ready = client.connect();
            var peer = server.join();
            send(peer, "welcome", 0, """
                    {"connectionId":"fixture","role":"practice","teamId":"red","phase":"running"}
                    """);
            ready.get(2, TimeUnit.SECONDS);
            client.onSnapshot((state, tick) -> client.sendInputs(idle));
            peer.send(state("keyframe"));
            assertInputs(server, 2, 20, idle);
        }

        // The second Local Practice bot uses the controller role.
        int port;
        try (var reservation = new ServerSocket()) {
            reservation.bind(new InetSocketAddress("127.0.0.1", 0));
            port = reservation.getLocalPort();
        }
        String secret = "a".repeat(48), origin = "http://127.0.0.1:3000";
        try (var client = new ProgramTheFlagClient("", "red", "fixture", "invited");
                var listener = client.listenLocalPractice(origin, port + "." + secret)) {
            listener.code().get(2, TimeUnit.SECONDS);
            client.onSnapshot((state, tick) -> client.sendInputs(idle));
            var messages = new LinkedBlockingQueue<String>();
            var browser = new org.java_websocket.client.WebSocketClient(
                    URI.create("ws://127.0.0.1:" + port + "/practice/" + secret), Map.of("Origin", origin)) {
                @Override public void onOpen(org.java_websocket.handshake.ServerHandshake handshake) {}
                @Override public void onMessage(String message) { messages.add(message); }
                @Override public void onClose(int code, String reason, boolean remote) {}
                @Override public void onError(Exception error) { messages.add(error.toString()); }
            };
            try {
                assertTrue(browser.connectBlocking(2, TimeUnit.SECONDS));
                assertEquals("stateFrame=4", messages.poll(2, TimeUnit.SECONDS));
                assertEquals("join", JSON.readTree(messages.poll(2, TimeUnit.SECONDS)).path("type").asText());
                browser.send("""
                        {"type":"welcome","sequence":1,"tick":0,
                        "payload":{"connectionId":"fixture","role":"controller","teamId":"red","phase":"running"}}
                        """);
                browser.send(state("keyframe"));
                assertEquals(1, JSON.readTree(messages.poll(2, TimeUnit.SECONDS)).at("/payload/inputs").size());
            } finally {
                browser.closeBlocking();
            }
        }
    }

    private static void assertInputs(Fixture server, int sequence, long tick, List<Protocol.UnitInput> expected)
            throws Exception {
        // Compare the entire frame with the original tree-based encoding.
        var envelope = JSON.createObjectNode().put("type", "unit_inputs").put("sequence", sequence).put("tick", tick);
        envelope.putObject("payload").set("inputs", JSON.valueToTree(expected));
        assertEquals(envelope.toString(), server.next().raw());
    }

    @Test
    void decodesJailLockAndRecoversItsOwnBaseline() throws Exception {
        var decoder = new StateFrameDecoder();
        assertNull(decoder.decode(state("dynamic")));
        assertTrue(decoder.decode(state("keyframe")).snapshot().units().get(1).jailLocked());
        var unlocked = decoder.decode(state("dynamic")).snapshot().units().get(1);
        assertTrue(unlocked.jailed());
        assertFalse(unlocked.jailLocked());
    }

    @Test
    void decodesSharedBinaryFixtureAndPreservesBaseline() throws Exception {
        var decoder = new StateFrameDecoder();
        var keyframe = state("keyframe");
        var dynamic = state("dynamic");
        assertNull(decoder.decode(dynamic));

        var first = decoder.decode(keyframe);
        assertEquals(20, first.tick());
        assertEquals("red-flag", first.snapshot().units().getFirst().carryingFlagId());
        assertEquals("blue-runner-1", first.snapshot().flags().get(1).carrierUnitId());
        assertNull(first.snapshot().units().get(1).carryingFlagId());
        assertEquals(8L, first.snapshot().teams().getFirst().lastProcessedSequence());
        assertEquals(0xffff_ffffL, first.snapshot().scores().getFirst().score());

        var malformed = keyframe.clone();
        try (var input = MessagePack.newDefaultUnpacker(keyframe)) {
            input.unpackArrayHeader();
            input.skipValue(2);
            malformed[(int) input.getTotalReadBytes()] = 3;
            input.skipValue(7);
            input.unpackArrayHeader();
            input.unpackArrayHeader();
            input.skipValue(7);
            malformed[(int) input.getTotalReadBytes()] = 9;
        }
        assertThrows(IllegalArgumentException.class, () -> decoder.decode(malformed));
        assertEquals(1.5f, decoder.decode(dynamic).snapshot().units().getFirst().position().x());
        assertFalse(decoder.decode(keyframe).fresh());
        var oversizedExtension = HexFormat.of().parseHex("c97fffffff00");
        assertThrows(Exception.class, () -> decoder.decode(oversizedExtension));
    }

    @Test
    void retriesRejectedAndCanceledAttemptsAndSendsCanonicalInputs() throws Exception {
        try (var server = new Fixture(); var client = server.client()) {
            var rejected = client.connect();
            var first = server.join();
            assertThrows(ExecutionException.class, () -> client.connect().get(2, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> client.sendInputs(List.of()));
            first.send("""
                    {"type":"error","sequence":1,"tick":0,
                    "payload":{"code":"invalid_credential","message":"fixture","recoverable":false}}
                    """);
            assertThrows(ExecutionException.class, () -> rejected.get(2, TimeUnit.SECONDS));

            var canceled = client.connect();
            server.join();
            assertTrue(canceled.cancel(false));

            var ready = client.connect();
            var third = server.join();
            assertFalse(client.isConnected());
            assertFalse(ready.isDone());
            welcome(third);
            ready.get(2, TimeUnit.SECONDS);
            assertTrue(client.isConnected());
            client.sendInputs(List.of(new Protocol.UnitInput("red-runner-1", 1, 0, -0.25f)));
            assertEquals(fixture("unit-inputs"), server.next().message());

            var closed = new CompletableFuture<Void>();
            client.onClose(() -> closed.complete(null));
            client.close();
            closed.get(2, TimeUnit.SECONDS);
            var reconnected = client.connect();
            var fourth = server.join();
            assertFalse(reconnected.isDone());
            welcome(fourth);
            reconnected.get(2, TimeUnit.SECONDS);
            assertTrue(client.isConnected());
        }
    }

    @Test
    void callbackFailuresAreSeparateFromProtocolFailuresAndSendsStayOrdered() throws Exception {
        try (var server = new Fixture(); var client = server.client()) {
            var errors = new LinkedBlockingQueue<ProgramTheFlagClient.ErrorKind>();
            var snapshot = new CompletableFuture<Protocol.StateSnapshot>();
            client.onClientError(error -> errors.add(error.kind()));
            client.onSnapshot((state, tick) -> {
                if (tick == 20) throw new IllegalStateException("fixture callback");
                snapshot.complete(state);
            });

            var ready = client.connect();
            var peer = server.join();
            welcome(peer);
            ready.get(2, TimeUnit.SECONDS);
            peer.send(state("dynamic"));
            peer.send(state("dynamic"));
            assertEquals("request_keyframe", server.next().message().get("type").textValue());
            peer.send(state("keyframe"));
            peer.send(state("dynamic"));
            assertEquals(1.5f, snapshot.get(2, TimeUnit.SECONDS).units().getFirst().position().x());
            assertEquals(ProgramTheFlagClient.ErrorKind.CALLBACK, errors.poll(2, TimeUnit.SECONDS));

            for (var index = 0; index < 5; index++) client.ping("fixture-" + index);
            for (var index = 0; index < 5; index++) {
                var message = server.next().message();
                assertEquals(3 + index, message.get("sequence").asInt());
                assertEquals("fixture-" + index, message.get("payload").get("nonce").textValue());
            }
            assertTrue(client.isConnected());
            peer.send("malformed");
            assertEquals(ProgramTheFlagClient.ErrorKind.PROTOCOL, errors.poll(2, TimeUnit.SECONDS));
            assertFalse(client.isConnected());
        }
    }

    @Test
    void openSocketThatNeverWelcomesHasABoundedHandshake() throws Exception {
        try (var server = new Fixture(); var client = server.client()) {
            var ready = client.connect();
            server.join();
            var error = assertThrows(ExecutionException.class, () -> ready.get(7, TimeUnit.SECONDS));
            var failure = assertInstanceOf(ProgramTheFlagClient.ClientException.class, error.getCause());
            assertEquals(ProgramTheFlagClient.ErrorKind.TRANSPORT, failure.kind());
            assertTrue(failure.getMessage().contains("timed out"));
            assertFalse(client.isConnected());
        }
    }

    @Test
    void reportsMatchingAcksAndRunningStateGaps() throws Exception {
        try (var server = new Fixture(); var client = server.client()) {
            var connected = client.connect();
            var peer = server.join();
            send(peer, "welcome", 10, """
                    {"connectionId":"fixture","role":"controller","teamId":"red","phase":"running","connectionMetrics":true}
                    """);
            connected.get(2, TimeUnit.SECONDS);
            client.sendInputs(List.of());
            var input = server.next().message();
            assertEquals("unit_inputs", input.path("type").textValue());
            String running = """
                    {"phase":"running","scores":[],"teams":[],"units":[],"flags":[]}
                    """;
            send(peer, "state_snapshot", 11, running);
            Thread.sleep(120);
            send(peer, "state_snapshot", 15, running);
            send(peer, "ack", 15, "{\"acknowledgedSequence\":" + input.path("sequence").longValue() + ",\"appliedTick\":16}");
            send(peer, "state_snapshot", 16, running.replace("running", "paused"));
            Thread.sleep(2_000);
            send(peer, "state_snapshot", 17, running);
            var report = server.next().message();
            assertEquals("connection_samples", report.path("type").textValue());
            var ack = report.path("payload").path("ackMs");
            var gaps = report.path("payload").path("stateGapMs");
            assertEquals(1, ack.size());
            assertEquals(1, gaps.size());
            assertTrue(ack.get(0).intValue() >= 100);
            assertTrue(gaps.get(0).intValue() >= 100);
        }
    }

    private static void send(WebSocket peer, String kind, long tick, String payload) {
        peer.send("""
                {"sequence":1,"type":"%s","tick":%d,"payload":%s}
                """.formatted(kind, tick, payload));
    }

    private static void welcome(WebSocket socket) {
        socket.send("""
                {"type":"welcome","sequence":1,"tick":10,
                "payload":{"connectionId":"fixture","role":"controller","teamId":"red","phase":"running"}}
                """);
    }

    private static JsonNode fixture(String name) throws Exception {
        try (var source = ClientLifecycleTest.class.getResourceAsStream("/v2/" + name + ".json")) {
            return JSON.readTree(java.util.Objects.requireNonNull(source, name));
        }
    }

    private static byte[] state(String kind) throws Exception {
        return HexFormat.of().parseHex(fixture("state-frames").get(kind).textValue());
    }

    private record Incoming(WebSocket socket, JsonNode message, String raw) {}

    private static final class Fixture extends WebSocketServer implements AutoCloseable {
        private final CompletableFuture<Void> listening = new CompletableFuture<>();
        private final LinkedBlockingQueue<Incoming> incoming = new LinkedBlockingQueue<>();
        private final LinkedBlockingQueue<Headers> headers = new LinkedBlockingQueue<>();

        Fixture() throws Exception {
            super(new InetSocketAddress("127.0.0.1", 0), 1, List.of(
                    new org.java_websocket.drafts.Draft_6455(List.of(), List.of(
                            new org.java_websocket.protocols.Protocol("ptf-score-break-v2"),
                            new org.java_websocket.protocols.Protocol("")))));
            start();
            listening.get(2, TimeUnit.SECONDS);
        }

        ProgramTheFlagClient client() {
            return new ProgramTheFlagClient("ws://127.0.0.1:" + getPort(), "red", "fixture", "java-test");
        }

        ProgramTheFlagClient practiceClient() {
            return ProgramTheFlagClient.practice("ws://127.0.0.1:" + getPort(), "fixture", "java-test");
        }

        WebSocket join() throws Exception {
            var message = next();
            assertEquals("join", message.message().get("type").textValue());
            assertEquals(1, message.message().get("sequence").intValue());
            assertEquals(0, message.message().get("tick").intValue());
            return message.socket();
        }

        Incoming next() throws Exception {
            var message = incoming.poll(2, TimeUnit.SECONDS);
            assertNotNull(message, "expected a WebSocket message");
            return message;
        }

        @Override public void onStart() { listening.complete(null); }
        @Override public void onOpen(WebSocket socket, ClientHandshake handshake) {
            headers.add(new Headers(handshake.getFieldValue("Cf-Access-Token"),
                    handshake.getFieldValue("X-PTF-Controller-Credential"),
                    handshake.getFieldValue("X-PTF-Team-Id")));
        }
        @Override public void onClose(WebSocket socket, int code, String reason, boolean remote) {}
        @Override public void onError(WebSocket socket, Exception failure) { listening.completeExceptionally(failure); }

        @Override
        public void onMessage(WebSocket socket, String message) {
            try {
                incoming.add(new Incoming(socket, JSON.readTree(message), message));
            } catch (Exception failure) {
                throw new IllegalArgumentException("bad fixture message", failure);
            }
        }

        @Override public void close() throws InterruptedException { stop(1_000); }
    }
}
