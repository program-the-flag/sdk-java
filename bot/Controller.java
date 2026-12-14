// Edit your strategy here. The runner handles readiness, pacing and reconnects.
// From the SDK checkout, run ./gradlew play bot test after edits.
import com.fasterxml.jackson.databind.JsonNode;
import game.programtheflag.BotRunner;
import game.programtheflag.Protocol.*;
import java.util.ArrayList;
import java.util.List;

public final class Controller implements BotRunner.Strategy {
    // The first lobby calls setup directly. Later matches call onReset(MATCH) before setup.
    // A field reset calls onReset(ROUND) without another setup or restarting the clock.
    @Override
    public void onReset(BotRunner.ResetReason reason, BotRunner.Context context) {
        // Clear round memory here. Clear match memory only when reason == BotRunner.ResetReason.MATCH.
    }

    // Use the assigned team ID to find our runners. The setup may also supply a custom team name.
    // The SDK sends this formation in the lobby, then signals ready after acknowledgement.
    @Override
    public ConfigureTeamPayload setup(StateSnapshot state, BotRunner.Context context) {
        var runners = state.units().stream().filter(u -> u.teamId().equals(context.teamId())).toList();
        var flag = state.flags().stream().filter(f -> !f.teamId().equals(context.teamId())).findFirst();
        // Face the opposing flag from the assigned spawn on either side.
        if (runners.size() == 1 && flag.isPresent()) {
            var runner = runners.getFirst();
            var target = flag.get().position();
            float angle = (float) Math.atan2(target.y() - runner.position().y(), target.x() - runner.position().x());
            return new ConfigureTeamPayload(context.teamName(), List.of(new UnitSetup(runner.id(), null, null, angle)));
        }
        if (runners.size() != 2 || flag.isEmpty() || !fitsOpening(context.config())) {
            return new ConfigureTeamPayload(context.teamName(), List.of());
        }

        // Face the flag from opposite ends of midfield, just inside our own half.
        var target = flag.get().position();
        float x = target.x() > 50 ? 48 : 52;
        var units = new ArrayList<UnitSetup>();
        for (int i = 0; i < runners.size(); i++) {
            float y = i == 0 ? 5 : 55;
            float angle = (float) Math.atan2(target.y() - y, target.x() - x);
            units.add(new UnitSetup(runners.get(i).id(), i == 0 ? "North" : "South", new Vec2(x, y), angle));
        }
        return new ConfigureTeamPayload(context.teamName(), units);
    }

    // inputs runs only during play. Pauses freeze the clock and score breaks count.
    // Calls can skip ticks. For a timed opening, check context.elapsedSeconds() < 3 in each call.
    @Override
    public List<UnitInput> inputs(StateSnapshot state, BotRunner.Context context) {
        // Return one command per free unit on every call, even while waiting.
        // Set all three axes to zero for neutral units. An empty list skips the entire send.
        var commands = new ArrayList<UnitInput>();
        var config = context.config();
        if (config == null) return commands;
        for (var team : config.path("teams")) {
            if (!team.path("id").asText().equals(context.teamId())) continue;
            var home = team.path("territory");
            double homeX = home.path("x").asDouble() + home.path("width").asDouble() / 2;
            double homeY = home.path("y").asDouble() + home.path("height").asDouble() / 2;
            for (var unit : state.units()) {
                if (!unit.teamId().equals(context.teamId()) || unit.jailed()) continue;
                if (unit.carryingFlagId() == null) {
                    commands.add(new UnitInput(unit.id(), 1, 0, 0));
                } else {
                    double homeAngle = Math.atan2(homeY - unit.position().y(), homeX - unit.position().x());
                    commands.add(returnWithFlag(unit, homeAngle));
                }
            }
        }
        return commands;
    }

    private static UnitInput returnWithFlag(UnitState unit, double homeAngle) {
        double error = headingError(unit, homeAngle);
        // Brake along the runner's nose, then turn in place.
        if (Math.abs(error) > Math.PI / 2 && Math.hypot(unit.velocity().x(), unit.velocity().y()) > 0.1) {
            double speedAhead = unit.velocity().x() * Math.cos(unit.rotation()) + unit.velocity().y() * Math.sin(unit.rotation());
            return new UnitInput(unit.id(), (float) -Math.clamp(speedAhead, 0, 1), 0, 0);
        }
        boolean facingHome = Math.abs(error) < 0.05 && Math.abs(unit.angularVelocity()) < 0.1;
        return new UnitInput(unit.id(), facingHome ? 1 : 0, 0, steer(unit, error));
    }

    // Take the short turn and damp the remaining spin.
    private static double headingError(UnitState unit, double target) {
        double difference = target - unit.rotation();
        return Math.atan2(Math.sin(difference), Math.cos(difference));
    }

    private static float steer(UnitState unit, double error) {
        return (float) Math.clamp(2 * error - unit.angularVelocity(), -1, 1);
    }

    // Use ordinary starting positions on layouts where these two lanes may be blocked.
    private static boolean fitsOpening(JsonNode config) {
        if (config == null) return false;
        var map = config.path("map");
        var jail = map.path("home").path("jail");
        if (!map.path("symmetryAxis").asText().equals("vertical") || map.path("field").path("width").asDouble() != 100
                || map.path("field").path("height").asDouble() != 60 || !map.path("terrain").isEmpty()
                || jail.path("x").asDouble() + jail.path("width").asDouble() >= 45) return false;
        for (var flag : map.path("home").path("flags")) {
            if (flag.path("position").path("x").asDouble() + map.path("flagZoneRadius").asDouble() >= 45) return false;
        }
        for (var type : config.path("roster")) if (type.path("radius").asDouble() > 2) return false;
        return true;
    }
}
