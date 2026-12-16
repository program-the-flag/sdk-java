package game.programtheflag;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;

/** Protocol-v2 data transfer types. */
public final class Protocol {
    private Protocol() {}

    /**
     * Message wrapper carrying a sequence, tick and type-specific body.
     * @param type Protocol message discriminator selecting the payload shape.
     * @param sequence Sender's per-connection sequence number.
     * @param tick Authoritative simulation tick on server messages or latest observed tick on client commands.
     * @param payload Data specific to the message type.
     */
    public record Envelope(
            String type,
            long sequence,
            long tick,
            JsonNode payload) {}

    /**
     * Two-dimensional world coordinate or vector. The origin is at the top left of the field.
     * @param x Horizontal world coordinate or vector component, increasing to the right.
     * @param y Vertical world coordinate or vector component, increasing downwards.
     */
    public record Vec2(float x, float y) {}

    /**
     * Optional name, starting position and heading overrides for one unit in the actual roster.
     * @param unitId Identifier of the unit in the current roster.
     * @param name Display name shown to players.
     * @param startingPosition Optional world-space spawn center inside the team's territory. Omit to retain the current placement.
     * @param startingRotation Optional spawn heading in radians, clockwise from the positive X axis.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UnitSetup(String unitId, String name, Vec2 startingPosition, Float startingRotation) {
        /** Configure a unit's name or position while preserving its heading.
         * @param unitId roster unit ID
         * @param name optional display name
         * @param startingPosition optional spawn center */
        public UnitSetup(String unitId, String name, Vec2 startingPosition) {
            this(unitId, name, startingPosition, null);
        }
    }

    /**
     * Partial setup for the connected team. Omitted properties keep their current values.
     * @param name Display name shown to players.
     * @param units Optional unit overrides keyed by actual roster unit IDs.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConfigureTeamPayload(String name, List<UnitSetup> units) {}

    /**
     * Movement request for one unit during running play. Zero releases an axis.
     * @param unitId Identifier of the unit in the current roster.
     * @param forward Longitudinal thrust in [-1, 1]. Positive accelerates along the facing direction and negative reverses.
     * @param lateral Sideways thrust in [-1, 1]. Positive accelerates toward the unit's local right.
     * @param turn Turning input in [-1, 1]. Positive rotates clockwise on screen.
     */
    public record UnitInput(String unitId, float forward, float lateral, float turn) {
        /**
         * Validate the unit identifier and all three movement axes.
         * @param unitId Identifier of the unit in the current roster.
         * @param forward Longitudinal thrust in [-1, 1]. Positive accelerates along the facing direction and negative reverses.
         * @param lateral Sideways thrust in [-1, 1]. Positive accelerates toward the unit's local right.
         * @param turn Turning input in [-1, 1]. Positive rotates clockwise on screen.
         * @throws IllegalArgumentException if the ID is blank or an axis is outside the finite range [-1, 1]
         */
        public UnitInput {
            if (unitId == null || unitId.isBlank()) {
                throw new IllegalArgumentException("unitId must not be blank");
            }
            requireControl("forward", forward);
            requireControl("lateral", lateral);
            requireControl("turn", turn);
        }

        private static void requireControl(String name, float value) {
            if (!Float.isFinite(value) || value < -1.0f || value > 1.0f) {
                throw new IllegalArgumentException(name + " must be finite and in [-1, 1]");
            }
        }
    }

    /**
     * Position, movement and game status of a single unit at the snapshot tick.
     * @param id Identifier of this entry, used in references to it.
     * @param teamId Team identifier used in the arena or tournament.
     * @param archetypeId Identifier of the matching entry in the configured roster.
     * @param position World-space center in field units.
     * @param velocity World-space velocity in field units per second.
     * @param rotation Heading in radians. Zero faces right and positive angles turn clockwise on screen.
     * @param angularVelocity Rotation rate in radians per second, positive clockwise on screen.
     * @param jailed Whether the unit is currently imprisoned.
     * @param carryingFlagId Carried flag's ID, or null when the unit carries none.
     * @param jailLocked Whether the jail lock still prevents movement and rescue after a tag or hazard.
     */
    public record UnitState(
            String id,
            String teamId,
            String archetypeId,
            Vec2 position,
            Vec2 velocity,
            float rotation,
            float angularVelocity,
            boolean jailed,
            String carryingFlagId,
            boolean jailLocked) {
        /**
         * Build a unit state with jailLocked set to false.
         * @param id Identifier of this entry, used in references to it.
         * @param teamId Team identifier used in the arena or tournament.
         * @param archetypeId Identifier of the matching entry in the configured roster.
         * @param position World-space center in field units.
         * @param velocity World-space velocity in field units per second.
         * @param rotation Heading in radians. Zero faces right and positive angles turn clockwise on screen.
         * @param angularVelocity Rotation rate in radians per second, positive clockwise on screen.
         * @param jailed Whether the unit is currently imprisoned.
         * @param carryingFlagId Carried flag's ID, or null when the unit carries none.
         */
        public UnitState(String id, String teamId, String archetypeId, Vec2 position, Vec2 velocity,
                         float rotation, float angularVelocity, boolean jailed, String carryingFlagId) {
            this(id, teamId, archetypeId, position, velocity, rotation, angularVelocity, jailed, carryingFlagId, false);
        }
    }

    /**
     * Current location, carrier and scoring state of one team's flag.
     * @param id Identifier of this entry, used in references to it.
     * @param teamId Team identifier used in the arena or tournament.
     * @param position World-space center in field units.
     * @param carrierUnitId ID of the unit holding this flag, or null if it has no carrier.
     * @param atBase Whether the flag is at its configured starting position.
     * @param captured Whether the flag has been scored in the current round.
     */
    public record FlagState(
            String id,
            String teamId,
            Vec2 position,
            String carrierUnitId,
            boolean atBase,
            boolean captured) {}

    /**
     * Points scored by one team.
     * @param teamId Team identifier used in the arena or tournament.
     * @param score Number of points scored by the team.
     * @param flagPickups Successful steals across the entire match.
     */
    public record TeamScore(String teamId, long score, long flagPickups) {}

    /**
     * Authoritative period clock.
     * @param overtime True during sudden death.
     * @param secondsRemaining Whole seconds remaining in this period, rounded up.
     */
    public record MatchClock(boolean overtime, long secondsRemaining) {}

    /**
     * Connection and command progress of one team.
     * @param teamId Team identifier used in the arena or tournament.
     * @param controllerConnected Whether a controller is connected to this team.
     * @param controllerConnectionId Active connection's ID, or null when disconnected.
     * @param lastProcessedSequence Latest processed controller sequence, or null before one is available.
     */
    public record TeamState(
            String teamId,
            boolean controllerConnected,
            String controllerConnectionId,
            Long lastProcessedSequence) {}

    /**
     * Complete decoded game state at one server tick. Use team IDs to select your own units.
     * @param phase Current simulation phase (lobby, running or paused).
     * @param scores Match points by team, including flag captures and points for jailing the entire opposing roster.
     * @param teams Teams participating in this match or fixture.
     * @param units Current state of every unit on the field, including jailed units.
     * @param flags Current flag positions, carriers and capture status.
     * @param clock Period clock or null for untimed play.
     * @param jailbreakCooldownTicks Remaining active ticks per cooling jail, keyed by its owning team ID.
     */
    public record StateSnapshot(
            String phase,
            List<TeamScore> scores,
            List<TeamState> teams,
            List<UnitState> units,
            List<FlagState> flags,
            MatchClock clock,
            Map<String, Integer> jailbreakCooldownTicks) {
        /**
         * Build a snapshot and normalize absent timers from older clients.
         * @param phase Current simulation phase (lobby, running or paused).
         * @param scores Match points by team, including flag captures and points for jailing the entire opposing roster.
         * @param teams Teams participating in this match or fixture.
         * @param units Current state of every unit on the field, including jailed units.
         * @param flags Current flag positions, carriers and capture status.
         * @param clock Period clock or null for untimed play.
         * @param jailbreakCooldownTicks Remaining active ticks per cooling jail, keyed by its owning team ID.
         */
        public StateSnapshot {
            jailbreakCooldownTicks = jailbreakCooldownTicks == null ? Map.of() : Map.copyOf(jailbreakCooldownTicks);
        }
        /**
         * Build a snapshot without active cooldowns.
         * @param phase Current simulation phase (lobby, running or paused).
         * @param scores Match points by team, including flag captures and points for jailing the entire opposing roster.
         * @param teams Teams participating in this match or fixture.
         * @param units Current state of every unit on the field, including jailed units.
         * @param flags Current flag positions, carriers and capture status.
         * @param clock Period clock or null for untimed play.
         */
        public StateSnapshot(String phase, List<TeamScore> scores, List<TeamState> teams,
                             List<UnitState> units, List<FlagState> flags, MatchClock clock) {
            this(phase, scores, teams, units, flags, clock, Map.of());
        }
    }

    /**
     * A discrete occurrence such as a tag, jailbreak or score. Participant fields depend on the event kind.
     * @param eventId Server-assigned identifier for this game event.
     * @param kind Event discriminator, such as tagged, jailbreak or scored.
     * @param teamId Team identifier used in the arena or tournament.
     * @param unitId Identifier of the unit in the current roster.
     * @param otherUnitId Other unit involved in the event, when applicable.
     * @param flagId Flag involved in the event, when applicable.
     * @param message Human-readable description for display or diagnostics.
     * @param position World-space event location when supplied.
     * @param rejailedCount Free units caught at expiry, or null for other events.
     */
    public record GameEvent(
            long eventId,
            String kind,
            String teamId,
            String unitId,
            String otherUnitId,
            String flagId,
            String message,
            Vec2 position,
            Integer rejailedCount) {
        /**
         * Build an event without a cooldown expiry count.
         * @param eventId Server-assigned identifier for this game event.
         * @param kind Event discriminator, such as tagged, jailbreak or scored.
         * @param teamId Team identifier used in the arena or tournament.
         * @param unitId Identifier of the unit in the current roster.
         * @param otherUnitId Other unit involved in the event, when applicable.
         * @param flagId Flag involved in the event, when applicable.
         * @param message Human-readable description for display or diagnostics.
         * @param position World-space event location when supplied.
         */
        public GameEvent(long eventId, String kind, String teamId, String unitId,
                         String otherUnitId, String flagId, String message, Vec2 position) {
            this(eventId, kind, teamId, unitId, otherUnitId, flagId, message, position, null);
        }

        /**
         * Build an event with no world position.
         * @param eventId Server-assigned identifier for this game event.
         * @param kind Event discriminator, such as tagged, jailbreak or scored.
         * @param teamId Team identifier used in the arena or tournament.
         * @param unitId Identifier of the unit in the current roster.
         * @param otherUnitId Other unit involved in the event, when applicable.
         * @param flagId Flag involved in the event, when applicable.
         * @param message Human-readable description for display or diagnostics.
         */
        public GameEvent(long eventId, String kind, String teamId, String unitId,
                         String otherUnitId, String flagId, String message) {
            this(eventId, kind, teamId, unitId, otherUnitId, flagId, message, null);
        }
    }

    /**
     * Server acceptance of a command, correlated with its connection-local sequence.
     * @param acknowledgedSequence Client command sequence accepted by the server.
     * @param appliedTick Earliest simulation tick eligible to use the accepted inputs, or null for other commands.
     *                    A newer batch from the same team can supersede the inputs before that tick.
     */
    public record AckPayload(long acknowledgedSequence, Long appliedTick) {}

    /**
     * Reply to a ping carrying the caller's nonce.
     * @param nonce Correlation value sent by ping and echoed unchanged by pong.
     */
    public record PongPayload(String nonce) {}

    /**
     * Scoring teams, remaining whole seconds and the upcoming field reset.
     * @param teamIds IDs of the teams credited in this score countdown.
     * @param secondsRemaining Whole seconds remaining in the score break.
     * @param resetsField Whether the break ends with units and flags reset for a new round.
     */
    public record ScoreCountdown(List<String> teamIds, int secondsRemaining, boolean resetsField) {}

    /**
     * Start, update or end of a score countdown. Request score breaks at connection time.
     * @param countdown Current score break, or null when play can resume.
     */
    public record ScoreBreakPayload(ScoreCountdown countdown) {}

    /**
     * Structured server rejection, including whether the connection can continue.
     * @param code Machine-readable server error code.
     * @param message Human-readable description for display or diagnostics.
     * @param fieldPath Optional path to the invalid request field.
     * @param relatedSequence Rejected command's sequence when the server can identify it.
     * @param recoverable Whether the connection can continue after this error.
     */
    public record ServerError(
            String code,
            String message,
            String fieldPath,
            Long relatedSequence,
            boolean recoverable) {}
}
