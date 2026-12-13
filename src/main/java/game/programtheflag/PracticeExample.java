package game.programtheflag;

import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Drive a runner in Practice. */
public final class PracticeExample {
    /** Construct the Practice example entry point. */
    public PracticeExample() {}

    private static final BufferedReader INPUT = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    private static String prompt(String label, boolean secret) throws Exception {
        var console = System.console();
        if (console != null) {
            if (secret) {
                var chars = console.readPassword("%s", label);
                if (chars == null) throw new IllegalStateException("Input closed");
                try { return new String(chars); } finally { java.util.Arrays.fill(chars, '\0'); }
            }
            return console.readLine("%s", label);
        }
        System.out.print(label);
        System.out.flush();
        var value = INPUT.readLine();
        if (value == null) throw new IllegalStateException("Input closed");
        return value;
    }
    private static List<Protocol.UnitInput> controls(Protocol.StateSnapshot state, String team) {
        var unit = state.units().stream().filter(u -> u.teamId().equals(team)).findFirst();
        if (unit.isEmpty() || unit.get().jailed()) return List.of();
        // The last input is turn. Set it to zero to drive straight on the next run.
        return List.of(new Protocol.UnitInput(unit.get().id(), 0.5f, 0, 0.75f));
    }

    /** Run the circle-driving Practice example.
     * @param args use --local-practice for a browser listener
     * @throws Exception if setup or play fails
     */
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--local-practice")) {
            var closed = new CompletableFuture<Void>();
            var moved = new AtomicBoolean();
            var teamId = System.getenv("PTF_TEAM_ID");
            var invite = System.getenv("PTF_LOCAL_INVITE");
            if (invite == null) throw new IllegalArgumentException("Open Local Practice and run the command shown for your team");
            try (var bot = new ProgramTheFlagClient("", teamId, "local", "java-practice")) {
                bot.lobbySetup(state -> new Protocol.ConfigureTeamPayload(null, List.of()))
                  .onSnapshot((state,tick) -> {
                      if (state.phase().equals("running")) bot.sendInputs(controls(state, teamId));
                  }).onAck((ack, tick) -> {
                      if (ack.appliedTick() != null && moved.compareAndSet(false, true)) System.out.println("Input acknowledged at tick " + ack.appliedTick());
                  }).onClose(() -> closed.complete(null)).onClientError(closed::completeExceptionally);
                try (var listener = bot.listenLocalPractice(System.getenv().getOrDefault("PTF_LOCAL_ORIGIN", "https://programtheflag.dev"), invite)) {
                    listener.code().get();
                    System.out.println("Listening for browser");
                    closed.get();
                }
            }
            return;
        }
        if (args.length != 0) throw new IllegalArgumentException("Usage: ptf-practice-example");
        var player = new PlayerClient(System.getenv().getOrDefault("PTF_SERVER_URL","https://programtheflag.dev"));
        player.onCapacityRetry(seconds -> System.err.println("Server is at capacity. Retrying in " + seconds + "s."));
        long duration = Long.parseLong(System.getenv().getOrDefault("PTF_MATCH_SECONDS", "0"));
        if (duration < 0) throw new IllegalArgumentException("PTF_MATCH_SECONDS must be nonnegative");
        if (player.account().path("enabled").asBoolean()) {
            boolean signup = "signup".equals(prompt("Sign in [Enter] or create an account [signup]: ",false));
            var email = prompt("Email: ",false);
            var password = prompt("Password: ",true);
            if (signup) player.signup(email,password,prompt("Beta key: ",true));
            else player.login(email,password);
        }
        var arena = player.createPractice(new JsonMapper().createObjectNode().put("mapId", "grass_field"));
        var id = arena.required("arenaId").asText();
        var cleanup = new Thread(() -> {
            try { player.endPractice(id); }
            catch (Exception e) { System.err.println("Could not end arena: " + e.getMessage()); }
        });
        Runtime.getRuntime().addShutdownHook(cleanup);
        try (var bot = player.practiceController(arena)) {
            play(bot, duration, player.uri(arena.required("watchPath").asText()).toString());
        } finally {
            try {
                if (Runtime.getRuntime().removeShutdownHook(cleanup)) player.endPractice(id);
            } catch (IllegalStateException shuttingDown) {
                // The JVM is already running the registered arena cleanup.
            }
        }
    }

    private static void play(ProgramTheFlagClient bot, long duration, String watch) throws Exception {
        String team = "player";
        var running = new CompletableFuture<Void>();
        var failure = new CompletableFuture<Void>();
        var scores = new AtomicReference<List<Protocol.TeamScore>>(List.of());
        var nextInput = new java.util.concurrent.atomic.AtomicLong();
        var interval = new java.util.concurrent.atomic.AtomicLong(100_000_000L);
        bot.onError(e -> {
            // A reset can return the arena to the lobby with an input still in flight.
            if (e.recoverable() && e.code().equals("invalid_phase")) return;
            if (e.recoverable() && e.code().equals("rate_limited")) nextInput.set(System.nanoTime() + interval.get()*2);
            else failure.completeExceptionally(new IllegalStateException(e.code()+": "+e.message()));
        }).onClientError(failure::completeExceptionally)
                .onClose(() -> failure.completeExceptionally(new IllegalStateException("Arena connection closed")));
        bot.lobbySetup(state -> {
            var scout = state.units().stream().filter(u -> u.teamId().equals(team)).findFirst().orElseThrow();
            return new Protocol.ConfigureTeamPayload(null,List.of(new Protocol.UnitSetup(scout.id(),"Scout",null)));
        });
        bot.onConfig(cfg -> {
            interval.set((long)Math.ceil(1e9/Math.min(20,cfg.required("maxInputRateHz").asDouble())));
        });
        bot.onSnapshot((state,tick) -> {
            if (!state.phase().equals("running")) return;
            scores.set(state.scores());
            running.complete(null);
            long now = System.nanoTime();
            if (now >= nextInput.get()) {
                nextInput.set(now + interval.get());
                bot.sendInputs(controls(state,team));
            }
        });
        bot.connect().join();
        System.out.println("Watch practice: " + watch);
        CompletableFuture.anyOf(running,failure).get();
        if (duration == 0) failure.get();
        else try { failure.get(duration, TimeUnit.SECONDS); } catch (TimeoutException done) { System.out.println("Final score: " + scores.get()); }
    }
}
