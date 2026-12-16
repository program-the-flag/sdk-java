import com.fasterxml.jackson.databind.json.JsonMapper;
import game.programtheflag.PlayerClient;
import game.programtheflag.ProgramTheFlagClient;
import game.programtheflag.Protocol;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

// Two accounts, two terminals. Run with the playerExample task from PLAYER_GUIDE.md.
public final class PlayerExample {
    private static String setting(String name) {
        var value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Set " + name);
        return value;
    }

    private final PlayerClient api = new PlayerClient(setting("PTF_SERVER_URL"));
    private final String password = setting("PTF_GAME_PASSWORD");

    // A replacement fixture may assign a different roster or input rate.
    private void steer(ProgramTheFlagClient bot, String team) {
        class Rate { long period, next = System.nanoTime(); }
        var rate = new Rate();
        bot.lobbySetup(state -> new Protocol.ConfigureTeamPayload(null, List.of()));
        bot.onConfig(cfg -> rate.period = Math.ceilDiv(1_000_000_000L, cfg.required("maxInputRateHz").asInt()));
        bot.onSnapshot((state, tick) -> {
            long now = System.nanoTime();
            if (!state.phase().equals("running") || rate.period == 0 || now - rate.next < 0) return;
            rate.next = now + rate.period;
            bot.sendInputs(state.units().stream().filter(u -> u.teamId().equals(team) && !u.jailed())
                .map(u -> new Protocol.UnitInput(u.id(), 1, 0, 0)).toList());
        });
    }

    private void join(String id, String name) throws Exception {
        var grant = api.joinMatch(id, name, password);
        try (var bot = api.controller(grant)) {
            var closed = new CountDownLatch(1);
            steer(bot, grant.required("teamId").asText());
            bot.onClose(closed::countDown);
            bot.connect().join();
            closed.await();
        }
    }

    private void host() throws Exception {
        var request = new JsonMapper().createObjectNode();
        request.putObject("access").put("visibility", "private").put("password", password);
        var config = api.matchDefaults();
        for (var team : config.required("teams")) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) team).put("controllerType", "external");
        }
        request.set("config", config);
        var match = api.createMatch(request);
        var id = match.required("matchId").asText();
        try (var host = api.host(match); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var ready = new CountDownLatch(1);
            host.onConfig(cfg -> {
                for (var team : cfg.required("teams")) {
                    if (!cfg.path("teamSetup").path(team.required("id").asText()).path("ready").asBoolean()) return;
                }
                ready.countDown();
            });
            host.connect().join();
            System.out.println("Match " + id);
            // Join blocks, so use a separate thread for the host’s player.
            var player = pool.submit(() -> { join(id, "Home"); return null; });
            try {
                while (!ready.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (player.isDone()) { player.get(); return; }
                }
                host.startMatch();
                Thread.sleep(10000);
            } finally { player.cancel(true); }
        } finally { api.endMatch(id); }
    }

    private void enter(String id, String name) throws Exception {
        var grant = api.unlockTournament(id, password).required("grant").asText();
        api.enterEvent(id, name, grant);
        api.runTournament(id, (bot, fixture) -> steer(bot, fixture.required("teamId").asText()),
            progress -> System.out.println(progress.path("status").asText()), false);
    }

    private void organize() throws Exception {
        var request = new JsonMapper().createObjectNode();
        request.putObject("access").put("visibility", "private").put("password", password);
        var stages = request.putObject("event").put("title", "Two-team cup").putArray("stages");
        for (var name : List.of("Groups", "Quarter-finals", "Semi-finals", "Final")) stages.addObject().put("name", name);
        var id = api.createTournament(request).required("id").asText();
        System.out.println("Cup " + id);
        // Keep the follower running while the organizer draws a single final.
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var follower = pool.submit(() -> { enter(id, "Home"); return null; });
            try {
                while (api.tournament(id, null).at("/tournament/config/teams").size() < 2) {
                    if (follower.isDone()) { follower.get(); return; }
                    Thread.sleep(500);
                }
                var wave = api.lockRegistration(id).required("activeWave");
                int stage = wave.required("stage").asInt(), index = wave.at("/fixtures/0").asInt();
                api.prepareWave(id, stage, index);
                while (true) {
                    if (follower.isDone()) { follower.get(); return; }
                    var ready = api.tournament(id, null).at("/liveFixtures/0/readyTeams");
                    if (!ready.isInt()) {
                        api.deleteTournament(id);
                        throw new IllegalStateException("The server did not report fixture readiness. Example cup closed.");
                    }
                    if (ready.asInt() == 2) break;
                    Thread.sleep(500);
                }
                api.startWave(id, stage, index);
                follower.get();
            } finally { follower.cancel(true); }
        }
    }

    public static void main(String[] args) throws Exception {
        var demo = new PlayerExample();
        demo.api.login(setting("PTF_EMAIL"), setting("PTF_PASSWORD"));
        switch (args.length == 1 ? args[0] : "") {
            case "host" -> demo.host();
            case "join" -> demo.join(setting("PTF_GAME_ID"), "Away");
            case "organize" -> demo.organize();
            case "enter" -> demo.enter(setting("PTF_GAME_ID"), "Away");
            default -> throw new IllegalArgumentException("Choose host, join, organize or enter");
        }
    }
}
