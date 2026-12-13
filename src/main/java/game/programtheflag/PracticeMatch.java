package game.programtheflag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Drive a runner in hosted Practice, or use host and join to play a multiplayer match. */
public final class PracticeMatch {
    /** Construct the Practice Match entry point. */
    public PracticeMatch() {}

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
    private static JsonNode browserReservation(PlayerClient player, String id) {
        var url = System.getenv("PTF_URL");
        var watch = System.getenv("PTF_WATCH_URL");
        var team = System.getenv("PTF_TEAM_ID");
        var key = System.getenv("PTF_CREDENTIAL");
        if (url == null || watch == null || team == null || key == null || !id.matches("[0-9a-f]{32}")) return null;
        var path = "/ws/v2/matches/" + id + "/controller";
        if (!player.uri(path).toString().replaceFirst("^http","ws").equals(url)) return null;
        var watchUri = java.net.URI.create(watch);
        if (!watchUri.getPath().matches("/watch/[0-9a-f]{64}") || !player.uri(watchUri.getPath()).equals(watchUri)) return null;
        return new JsonMapper().valueToTree(Map.of("controllerWebsocketPath",path,"teamId",team,"credential",key,
                "watchPath",watchUri.getPath(),"gameId",id,"name",System.getenv().getOrDefault("PTF_TEAM_NAME","")));
    }

    private static JsonNode resolveGame(PlayerClient player, String id) throws Exception {
        if (!id.matches("(?i)[a-f0-9]{8}|[a-f0-9]{32}"))
            throw new IllegalArgumentException("Use the eight-character lobby ID from Games or the full ID.");
        JsonNode found = null;
        for (var game : player.listGames()) {
            if (!game.path("gameType").asText().equals("match") || !game.path("gameId").asText().startsWith(id.toLowerCase(java.util.Locale.ROOT))) continue;
            if (found != null) throw new IllegalArgumentException("Ambiguous lobby ID. Use the full ID.");
            found = game;
        }
        if (found == null) throw new IllegalArgumentException("Lobby not found. Check Games.");
        return found;
    }

    private static JsonNode reserve(PlayerClient player, JsonNode game, boolean replace) throws Exception {
        String id = game.required("gameId").asText();
        var slots = game.path("playerJoining");
        var own = slots.path("ownTeam");
        if (own.isObject()) {
            String path = "/ws/v2/matches/" + id + "/controller";
            String key = System.getenv("PTF_CREDENTIAL"), team = System.getenv("PTF_TEAM_ID"), url = System.getenv("PTF_URL");
            if (!replace && key != null && own.path("teamId").asText().equals(team) && player.uri(path).toString().replaceFirst("^http","ws").equals(url))
                return new JsonMapper().valueToTree(Map.of("controllerWebsocketPath",path,"teamId",team,"credential",key));
            if (replace) return player.resumeTeam(id,own.required("claimId").asText());
            throw new IllegalStateException("You already reserved this team. Copy the launch command from Games, or pass --replace to revoke its key and disconnect its bot.");
        }
        var team = slots.path("openTeams").path(0);
        if (!slots.path("phase").asText().equals("lobby") || !team.isObject())
            throw new IllegalStateException("Lobby full or already started. Choose an open lobby in Games.");
        return player.joinMatch(id,System.getenv("PTF_TEAM_NAME"),System.getenv("PTF_MATCH_PASSWORD"));
    }

    /** Play with the controller defined in controls.
     * @param args host, practice or join followed by a lobby ID, with optional --replace or --guest-link; use --local-practice for a browser listener
     * @throws Exception if setup or play fails
     */
    public static void main(String[] args) throws Exception {
        var options = Arrays.asList(args);
        String mode = options.stream().filter(s -> !s.startsWith("--")).findFirst().orElse("practice");
        if (options.contains("--local-practice")) {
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
        var player = new PlayerClient(System.getenv().getOrDefault("PTF_SERVER_URL","https://programtheflag.dev"));
        player.onCapacityRetry(seconds -> System.err.println("Server is at capacity. Retrying in " + seconds + "s."));
        long duration = Long.parseLong(System.getenv().getOrDefault("PTF_MATCH_SECONDS", "0"));
        if (duration < 0) throw new IllegalArgumentException("PTF_MATCH_SECONDS must be nonnegative");
        int index = options.indexOf("join") + 1;
        String lobbyId = index < args.length ? args[index] : "";
        var saved = mode.equals("join") && !options.contains("--replace") && !options.contains("--guest-link") ? browserReservation(player,lobbyId) : null;
        if (saved == null && player.account().path("enabled").asBoolean()) {
            boolean signup = "signup".equals(prompt("Sign in [Enter] or create an account [signup]: ",false));
            var email = prompt("Email: ",false);
            var password = prompt("Password: ",true);
            if (signup) player.signup(email,password,prompt("Beta key: ",true));
            else player.login(email,password);
        }
        if (mode.equals("join")) {
            var game = saved != null ? saved : resolveGame(player,lobbyId);
            var grant = saved != null ? saved : reserve(player,game,options.contains("--replace"));
            try (var bot = player.controller(grant)) {
                play(null,bot,grant.required("teamId").asText(),duration,() -> printWatch(player,game,false,options));
            }
            return;
        }
        boolean practice = mode.equals("practice");
        if (!practice && !mode.equals("host")) throw new IllegalArgumentException("Choose host, practice or join LOBBY_ID.");
        var mapper = new JsonMapper();
        JsonNode arena;
        String team;
        if (practice) {
            arena = player.createPractice(mapper.createObjectNode().put("mapId","grass_field"));
            team = "player";
        } else {
            var config = player.matchDefaults();
            var first = (ObjectNode)config.required("teams").required(0);
            first.put("controllerType","external");
            ((ObjectNode)config.required("teams").required(1)).put("controllerType","cpu");
            var setup = mapper.createObjectNode();
            setup.putObject("access").put("visibility","public");
            setup.set("config",config);
            setup.putObject("claimTeam").put("name", System.getenv("PTF_TEAM_NAME"));
            arena = player.createMatch(setup);
            team = arena.required("playerTeam").required("teamId").asText();
        }
        var id = arena.required(practice ? "arenaId" : "matchId").asText();
        var cleanup = new Thread(() -> {
            try { if (practice) player.endPractice(id); else player.endMatch(id); }
            catch (Exception e) { System.err.println("Could not end arena: " + e.getMessage()); }
        });
        Runtime.getRuntime().addShutdownHook(cleanup);
        try (var host = practice ? null : player.host(arena);
             var bot = practice ? player.practiceController(arena) : player.controller(arena.required("playerTeam"))) {
            play(host,bot,team,duration,() -> printWatch(player,arena,practice,options));
        } finally {
            boolean endHere;
            try {
                endHere = Runtime.getRuntime().removeShutdownHook(cleanup);
            } catch (IllegalStateException shuttingDown) {
                // The JVM is already running the registered arena cleanup.
                endHere = false;
            }
            if (endHere) {
                if (practice) player.endPractice(id); else player.endMatch(id);
            }
        }
    }

    private interface Handoff { void show() throws Exception; }
    private static void printWatch(PlayerClient player, JsonNode arena, boolean practice, List<String> options) throws Exception {
        var path = arena.hasNonNull("watchPath") ? arena.required("watchPath") : arena.required("joinPath");
        System.out.println((practice ? "Watch practice: " : "Watch your match: ") + player.uri(path.asText()));
        if (!practice && options.contains("--guest-link")) {
            var id = arena.has("matchId") ? arena.required("matchId") : arena.required("gameId");
            System.out.println("Single-use guest link: " + player.watchLink(id.asText()));
        }
    }

    private static void play(ProgramTheFlagClient host, ProgramTheFlagClient bot, String team, long duration, Handoff handoff) throws Exception {
        var running = new CompletableFuture<Void>();
        var failure = new CompletableFuture<Void>();
        var started = new AtomicBoolean();
        var scores = new AtomicReference<List<Protocol.TeamScore>>(List.of());
        var nextInput = new java.util.concurrent.atomic.AtomicLong();
        var interval = new java.util.concurrent.atomic.AtomicLong(100_000_000L);
        for (var client : host == null ? List.of(bot) : List.of(host,bot)) {
            client.onError(e -> {
                // A reset can return the arena to the lobby with an input still in flight.
                if (client == bot && e.recoverable() && e.code().equals("invalid_phase")) return;
                if (e.recoverable() && e.code().equals("rate_limited")) nextInput.set(System.nanoTime() + interval.get()*2);
                else failure.completeExceptionally(new IllegalStateException(e.code()+": "+e.message()));
            }).onClientError(failure::completeExceptionally)
                    .onClose(() -> failure.completeExceptionally(new IllegalStateException("Arena connection closed")));
        }
        bot.lobbySetup(state -> {
            var scout = state.units().stream().filter(u -> u.teamId().equals(team)).findFirst().orElseThrow();
            return new Protocol.ConfigureTeamPayload(null,List.of(new Protocol.UnitSetup(scout.id(),"Scout",null)));
        });
        bot.onConfig(cfg -> {
            interval.set((long)Math.ceil(1e9/Math.min(20,cfg.required("maxInputRateHz").asDouble())));
            if (host != null && cfg.path("teamSetup").path(team).path("ready").asBoolean() && started.compareAndSet(false,true)) host.startMatch();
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
        if (host != null) host.connect().join();
        bot.connect().join();
        handoff.show();
        CompletableFuture.anyOf(running,failure).get();
        if (duration == 0) failure.get();
        else try { failure.get(duration, TimeUnit.SECONDS); } catch (TimeoutException done) { System.out.println("Final score: " + scores.get()); }
    }
}
