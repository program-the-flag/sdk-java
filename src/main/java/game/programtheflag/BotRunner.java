package game.programtheflag;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** Runs the strategy selected by the Program the Flag CLI. */
public final class BotRunner {
    private BotRunner() {}

    /** Assigned team.
     * @param teamId team identifier
     * @param teamName display name
     * @param config resolved fixture configuration including mirrored terrain */
    public record Context(String teamId, String teamName, JsonNode config) {
        /** Read an independent snapshot of the resolved configuration.
         * @return configuration, or null before a fixture is configured */
        @Override public JsonNode config() { return config == null ? null : config.deepCopy(); }

        /** Construct a context before a fixture is configured.
         * @param teamId team identifier
         * @param teamName display name */
        public Context(String teamId, String teamName) { this(teamId, teamName, null); }
    }

    /** Player-defined lobby setup and movement. */
    public interface Strategy {
        /** Configure the team.
         * @param state lobby snapshot
         * @param context assigned team
         * @return configuration */
        default Protocol.ConfigureTeamPayload setup(Protocol.StateSnapshot state, Context context) {
            return new Protocol.ConfigureTeamPayload(context.teamName(), List.of());
        }

        /** Compute movement.
         * @param state running snapshot
         * @param context assigned team
         * @return unit inputs */
        List<Protocol.UnitInput> inputs(Protocol.StateSnapshot state, Context context);
    }

    private static void status(String event) {
        System.out.println("PTF_STATUS {\"version\":1,\"event\":\"" + event + "\"}");
    }

    /** Run the controller.
     * @param strategy player callbacks
     * @throws Exception when connection or strategy fails */
    public static void run(Strategy strategy) throws Exception {
        try {
            play(Objects.requireNonNull(strategy));
        } catch (Exception error) {
            status("error");
            throw error;
        }
    }

    private static String required(String name) {
        var value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + name);
        return value;
    }

    private static void play(Strategy strategy) throws Exception {
        var invite = System.getenv("PTF_LOCAL_INVITE");
        var url = invite == null ? required("PTF_URL") : "ws://127.0.0.1";
        var credential = invite == null ? required("PTF_CREDENTIAL") : "local";
        var role = invite == null ? System.getenv("PTF_ROLE") : "controller";
        var practice = "practice".equals(role);
        var tournament = "tournament".equals(role) || URI.create(url).getPath().startsWith("/ws/v2/tournaments/");
        var team = practice ? "player" : required("PTF_TEAM_ID");
        var name = System.getenv("PTF_TEAM_NAME");
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        int retries = 0;
        while (true) {
            if (tournament) {
                int code;
                try {
                    code = probe(http, url, credential, team);
                } catch (IOException error) {
                    if (retries++ >= 5) throw error;
                    status("waiting");
                    Thread.sleep(2000);
                    continue;
                }
                if (code == 410) {
                    status("complete");
                    return;
                }
                if (code == 409 || code == 503) {
                    status("waiting");
                    Thread.sleep(2000);
                    continue;
                }
                if (code != 204) throw new IOException("Tournament controller rejected (HTTP " + code + ")");
            }
            var client = practice
                    ? ProgramTheFlagClient.practice(url, credential, "java-bot")
                    : new ProgramTheFlagClient(url, team, credential, "java-bot");
            var failure = new AtomicReference<RuntimeException>();
            var closed = new CompletableFuture<Void>();
            var context = new AtomicReference<>(new Context(team, name));
            client.lobbySetup(state -> strategy.setup(state, context.get()));
            client.onReady(() -> status("ready"));
            client.onClose(() -> closed.complete(null));
            client.onClientError(error -> {
                if (error.kind() != ProgramTheFlagClient.ErrorKind.TRANSPORT) {
                    failure.compareAndSet(null, error);
                    client.close();
                }
            });
            var inputs = new InputLoop();
            client.onError(error -> {
                // A reset can reach the server before an input from the last running snapshot.
                if (error.recoverable() && error.code().equals("invalid_phase")) return;
                if (error.code().equals("rate_limited")) {
                    inputs.nextInput = System.nanoTime() + 2 * inputs.period;
                } else {
                    failure.compareAndSet(null, new IllegalStateException(error.code() + ": " + error.message()));
                    client.close();
                }
            });
            client.onConfig(config -> {
                var assigned = client.assignedTeamId();
                var display = name;
                if (display == null || display.isBlank()) {
                    display = config.path("teamSetup").path(assigned).path("name").textValue();
                    if (display == null) {
                        for (var slot : config.path("teams")) {
                            if (assigned.equals(slot.path("id").asText())) display = slot.path("name").asText();
                        }
                    }
                }
                context.set(new Context(assigned, display, config.deepCopy()));
                var rate = Math.max(1, config.path("maxInputRateHz").asInt(1));
                inputs.period = Math.ceilDiv(1_000_000_000L, rate);
                inputs.interval = Math.ceilDiv(config.path("tickRateHz").asInt(1), rate);
            });
            client.onSnapshot((state, tick) -> {
                if (!state.phase().equals("running")) {
                    inputs.lastTick = -1;
                    return;
                }
                if (inputs.mapper != null && !state.scores().equals(inputs.lastScore)) {
                    inputs.lastScore = state.scores();
                    System.out.println("PTF_STATUS " + inputs.mapper.createObjectNode().put("version", 1)
                            .put("event", "score").set("scores", inputs.mapper.valueToTree(inputs.lastScore)));
                }
                if (tick >= inputs.lastTick && inputs.lastTick >= 0 && tick - inputs.lastTick < inputs.interval) return;
                long now = System.nanoTime();
                if (invite == null && !tournament && !practice && now < inputs.nextInput) return;
                var commands = strategy.inputs(state, context.get());
                if (!commands.isEmpty()) {
                    client.sendInputs(commands);
                    inputs.nextInput = Math.max(inputs.nextInput + inputs.period, now + inputs.period * 3 / 4);
                }
                inputs.lastTick = tick;
            });
            try (client; var listener = invite == null ? null : client.listenLocalPractice(
                    System.getenv().getOrDefault("PTF_LOCAL_ORIGIN", "https://programtheflag.dev"), invite)) {
                if (listener == null) client.connect().join();
                else client.awaitLocalWelcome().join();
                status("connected");
                if (tournament && awaitTournamentClose(closed, http, url, credential, team)) {
                    status("complete");
                    return;
                }
                if (!tournament) closed.join();
            } catch (CompletionException error) {
                if (failure.get() != null) throw failure.get();
                if ((!tournament && retries == 0) || retries++ >= 5) throw error;
                Thread.sleep(2000);
                continue;
            }
            status("disconnected");
            if (failure.get() != null) throw failure.get();
            if (invite != null) return;
            if (tournament) retries = 0;
            else if (++retries >= 5) throw new IOException("Controller disconnected repeatedly");
            Thread.sleep(2000);
        }
    }

    // The control endpoint can finish or replace a fixture before the old
    // socket delivers its close frame. Continue to observe tournament state.
    private static boolean awaitTournamentClose(CompletableFuture<Void> closed, HttpClient http,
            String url, String credential, String team) throws Exception {
        while (true) {
            try {
                closed.get(2, TimeUnit.SECONDS);
                return false;
            } catch (TimeoutException ignored) {
                int code;
                try {
                    code = probe(http, url, credential, team);
                } catch (IOException unavailable) {
                    // An active socket can keep playing during a failed status check.
                    continue;
                }
                if (code == 410) return true;
                if (code == 409) return false;
                if (code != 204 && code != 503) {
                    throw new IOException("Tournament controller rejected (HTTP " + code + ")");
                }
            }
        }
    }

    private static int probe(HttpClient http, String url, String credential, String team) throws IOException, InterruptedException {
        var target = URI.create("http" + url.substring(2));
        var request = HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(10))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .header("X-PTF-Controller-Credential", credential)
                .header("X-PTF-Team-Id", URLEncoder.encode(team, StandardCharsets.UTF_8).replace("+", "%20"))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static final class InputLoop {
        long interval = 1;
        long lastTick = -1;
        long period;
        long nextInput = System.nanoTime();
        List<Protocol.TeamScore> lastScore;
        final com.fasterxml.jackson.databind.ObjectMapper mapper = System.getenv("PTF_MATCH_SECONDS") == null
                ? null : new com.fasterxml.jackson.databind.ObjectMapper();
    }
}
