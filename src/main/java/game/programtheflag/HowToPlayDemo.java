package game.programtheflag;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** A single runner collects a flag, brakes, turns and carries it home. */
public final class HowToPlayDemo {
    private boolean ready;
    private long nextInput;

    private static Protocol.UnitInput controls(Protocol.UnitState unit) {
        // The flag is straight ahead of the east-facing runner.
        if (unit.carryingFlagId() == null) return new Protocol.UnitInput(unit.id(), 1, 0, 0);
        // Apply reverse thrust until nearly stationary.
        if (unit.velocity().x() > 0.1f) {
            return new Protocol.UnitInput(unit.id(), -Math.min(1f, unit.velocity().x() / 3f), 0, 0);
        }
        // Face left, slowing the turn as the heading approaches π radians.
        double difference = Math.PI - unit.rotation();
        double angle = Math.atan2(Math.sin(difference), Math.cos(difference));
        float turn = (float) Math.clamp(2 * angle - unit.angularVelocity(), -1, 1);
        boolean facingHome = Math.abs(angle) < 0.05 && Math.abs(unit.angularVelocity()) < 0.1;
        return new Protocol.UnitInput(unit.id(), facingHome ? 1 : 0, 0, turn);
    }

    // Use the URL fragment to keep the one-use code out of HTTP requests.
    private static void openDemo(String origin, String code) {
        String page = origin + "/documentation.html#demo";
        String url = page + "?java=" + code;
        String browser = System.getenv("PTF_DEMO_BROWSER");
        String os = System.getProperty("os.name");
        try {
            if (browser != null && !browser.isEmpty()) {
                new ProcessBuilder(browser, url).inheritIO().start();
            } else if (os.startsWith("Windows")) {
                new ProcessBuilder("rundll32.exe", "url.dll,FileProtocolHandler", url).start();
            } else {
                new ProcessBuilder(os.startsWith("Mac") ? "open" : "xdg-open", url).inheritIO().start();
            }
        } catch (IOException e) {
            System.out.println("Open " + page + " and choose Connect manually.");
        }
    }

    private void run() throws Exception {
        var done = new CompletableFuture<Void>();
        try (var bot = ProgramTheFlagClient.localPractice("how-to-play-demo")) {
            bot.onSnapshot((state, tick) -> {
                if (state.phase().equals("lobby") && !ready) {
                    ready = true;
                    bot.setTeamReady(true);
                }
                // Refresh the runner's command up to ten times per second.
                long now = System.nanoTime();
                if (!state.phase().equals("running") || now < nextInput) return;
                state.units().stream().filter(unit -> unit.teamId().equals(bot.assignedTeamId())).findFirst()
                    .ifPresent(unit -> bot.sendInputs(List.of(controls(unit))));
                nextInput = now + 100_000_000L;
            }).onEvent((event, tick) -> {
                System.out.println(event.message());
                if (event.kind().equals("scored") && event.flagId() != null) done.complete(null);
            }).onClose(() -> done.complete(null)).onClientError(done::completeExceptionally);
            // Open the demo once the listener is ready. Only that origin may connect.
            var origin = System.getenv().getOrDefault("PTF_LOCAL_ORIGIN", "https://programtheflag.dev");
            try (var listener = bot.listenLocalPractice(origin)) {
                String code = listener.code().get();
                System.out.println("Pairing code: " + code);
                openDemo(origin, code);
                done.get();
            }
        }
    }

    /** Run the Local Practice capture lesson.
     * @param args unused
     * @throws Exception if the listener or controller fails
     */
    public static void main(String[] args) throws Exception {
        new HowToPlayDemo().run();
    }

    private HowToPlayDemo() {}
}
