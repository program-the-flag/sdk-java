package game.programtheflag;

import com.fasterxml.jackson.databind.JsonNode;
import org.msgpack.core.MessagePack;
import org.msgpack.core.MessageUnpacker;
import org.msgpack.value.ValueType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;

final class StateFrameDecoder {
    static final int MAX_BYTES = 512 * 1024;
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final int KEYFRAME = 1;
    private static final int DYNAMIC = 2;
    private static final int MAX_TEAMS = 8;
    private final int maxUnits;

    StateFrameDecoder() { this(false); }

    StateFrameDecoder(boolean localPractice) {
        maxUnits = localPractice ? 400 : 200;
    }
    private static final int MAX_FLAGS = 32;

    private record UnitId(String id, String team, String archetype) {}
    private record FlagId(String id, String team) {}
    private record Index(long version, List<String> teams, List<UnitId> units, List<FlagId> flags) {}
    private record UnitRow(Protocol.Vec2 position, Protocol.Vec2 velocity,
                           float rotation, float angularVelocity, boolean jailed, Integer flag, boolean jailLocked) {}
    record Decoded(Protocol.StateSnapshot snapshot, long tick, boolean fresh, boolean keyframe) {}

    private Index baseline;
    private long latestVersion;

    Decoded decode(byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) throw invalid("frame size");
        try (var input = MessagePack.newDefaultUnpacker(bytes)) {
            int size = array(input, 13);
            long wire = integer(input);
            if (!(wire == 2 && size == 11 || wire == 3 && size == 12 || wire == 4 && size == 13)) {
                throw invalid("frame version");
            }
            var kind = integer(input);
            var version = integer(input, 1, MAX_SAFE_INTEGER);
            var base = integer(input);
            var tick = integer(input);
            var phase = phase(identifier(input));
            Index index;
            if (kind == KEYFRAME) {
                if (base != 0) throw invalid("keyframe reference");
                index = parseIndex(version, input);
            } else if (kind == DYNAMIC) {
                if (base == 0 || base >= version || !input.tryUnpackNil()) throw invalid("keyframe reference");
                index = baseline != null && baseline.version() == base
                        ? baseline : null;
            } else {
                throw invalid("frame kind");
            }

            var scores = new ArrayList<Protocol.TeamScore>();
            var teams = new ArrayList<Protocol.TeamState>();
            var units = new ArrayList<Protocol.UnitState>();
            var flags = new ArrayList<Protocol.FlagState>();
            int scoreCount = array(input, MAX_TEAMS);
            if (index != null && scoreCount != index.teams().size()) throw invalid("score count differs from keyframe");
            for (var i = 0; i < scoreCount; i++) {
                var score = integer(input, 0, 0xffff_ffffL);
                if (index != null) scores.add(new Protocol.TeamScore(index.teams().get(i), score, 0));
            }
            tuple(input, scoreCount);
            for (var i = 0; i < scoreCount; i++) {
                tuple(input, 3);
                var connected = input.unpackBoolean();
                var connectionId = input.tryUnpackNil() ? null : identifier(input);
                Long sequence = input.tryUnpackNil() ? null : integer(input);
                if (index != null) {
                    teams.add(new Protocol.TeamState(index.teams().get(i), connected, connectionId, sequence));
                }
            }

            int unitCount = array(input, maxUnits);
            if (index != null && unitCount != index.units().size()) throw invalid("unit count differs from keyframe");
            var unitRows = new ArrayList<UnitRow>(unitCount);
            for (var i = 0; i < unitCount; i++) {
                tuple(input, 9);
                var position = vector(input);
                var velocity = vector(input);
                var rotation = finite(input);
                var angularVelocity = finite(input);
                var jailed = input.unpackBoolean();
                var flag = optionalIndex(input, MAX_FLAGS);
                var jailLocked = input.unpackBoolean();
                if (jailLocked && !jailed) throw invalid("jail lock on a free unit");
                unitRows.add(new UnitRow(position, velocity, rotation, angularVelocity, jailed, flag, jailLocked));
            }
            int flagCount = array(input, MAX_FLAGS);
            if (index != null && flagCount != index.flags().size()) throw invalid("flag count differs from keyframe");
            for (var i = 0; i < flagCount; i++) {
                tuple(input, 5);
                var position = vector(input);
                var carrier = optionalIndex(input, unitCount);
                var atBase = input.unpackBoolean();
                var captured = input.unpackBoolean();
                if (index != null) {
                    var identity = index.flags().get(i);
                    flags.add(new Protocol.FlagState(identity.id(), identity.team(), position,
                            carrier == null ? null : index.units().get(carrier).id(), atBase, captured));
                }
            }
            for (var i = 0; i < unitCount; i++) {
                var unit = unitRows.get(i);
                if (unit.flag() != null && unit.flag() >= flagCount) throw invalid("flag index");
                if (index != null) {
                    var identity = index.units().get(i);
                    units.add(new Protocol.UnitState(identity.id(), identity.team(), identity.archetype(),
                            unit.position(), unit.velocity(), unit.rotation(), unit.angularVelocity(), unit.jailed(),
                            unit.flag() == null ? null : index.flags().get(unit.flag()).id(), unit.jailLocked()));
                }
            }
            Protocol.MatchClock clock = null;
            if (wire >= 3) {
                tuple(input, 2);
                if (!input.tryUnpackNil()) {
                    tuple(input, 2);
                    clock = new Protocol.MatchClock(input.unpackBoolean(), integer(input, 0, 0xffff_ffffL));
                }
                tuple(input, scoreCount);
                for (int i = 0; i < scoreCount; i++) {
                    long pickups = integer(input, 0, 0xffff_ffffL);
                    if (index != null) {
                        var old = scores.get(i);
                        scores.set(i, new Protocol.TeamScore(old.teamId(), old.score(), pickups));
                    }
                }
            }
            var cooldowns = new HashMap<String, Integer>();
            if (wire == 4) {
                tuple(input, scoreCount);
                for (int i = 0; i < scoreCount; i++) {
                    int ticks = (int) integer(input, 0, 65535 * 60);
                    if (index != null && ticks > 0) cooldowns.put(index.teams().get(i), ticks);
                }
            }
            if (input.hasNext()) throw invalid("trailing data");
            if (index == null) return null;
            if (kind == KEYFRAME && (baseline == null || version >= baseline.version())) baseline = index;
            var fresh = version > latestVersion;
            if (fresh) latestVersion = version;
            return new Decoded(new Protocol.StateSnapshot(phase, scores, teams, units, flags, clock, cooldowns), tick, fresh, kind == KEYFRAME);
        }
    }

    private Index parseIndex(long version, MessageUnpacker input) throws IOException {
        tuple(input, 3);
        var teams = new ArrayList<String>();
        var units = new ArrayList<UnitId>();
        var flags = new ArrayList<FlagId>();
        var knownTeams = new HashSet<String>();
        var knownUnits = new HashSet<String>();
        var knownFlags = new HashSet<String>();
        for (var count = array(input, MAX_TEAMS); count > 0; count--) {
            var id = identifier(input);
            if (!knownTeams.add(id)) throw invalid("duplicate team identity");
            teams.add(id);
        }
        for (var count = array(input, maxUnits); count > 0; count--) {
            tuple(input, 3);
            var id = identifier(input);
            var team = identifier(input);
            if (!knownUnits.add(id) || !knownTeams.contains(team)) throw invalid("unit identity");
            units.add(new UnitId(id, team, identifier(input)));
        }
        for (var count = array(input, MAX_FLAGS); count > 0; count--) {
            tuple(input, 2);
            var id = identifier(input);
            var team = identifier(input);
            if (!knownFlags.add(id) || !knownTeams.contains(team)) throw invalid("flag identity");
            flags.add(new FlagId(id, team));
        }
        return new Index(version, teams, units, flags);
    }

    private static int array(MessageUnpacker input, int max) throws IOException {
        int size = input.unpackArrayHeader();
        if (size > max) throw invalid("array size");
        return size;
    }

    private static void tuple(MessageUnpacker input, int size) throws IOException {
        if (array(input, size) != size) throw invalid("tuple length");
    }

    private static long integer(MessageUnpacker input) throws IOException {
        return integer(input, 0, MAX_SAFE_INTEGER);
    }

    private static long integer(MessageUnpacker input, long min, long max) throws IOException {
        if (input.getNextFormat().getValueType() == ValueType.FLOAT) {
            double value = input.unpackDouble();
            if (value != Math.rint(value) || value < min || value > max) throw invalid("integer field");
            return (long) value;
        }
        long value = input.unpackLong();
        if (value < min || value > max) throw invalid("integer field");
        return value;
    }

    static long jsonInteger(JsonNode value) {
        if (value == null || !value.isNumber() || !value.canConvertToExactIntegral() ||
                !value.canConvertToLong() || value.asLong() < 0 || value.asLong() > MAX_SAFE_INTEGER) {
            throw new IllegalArgumentException("invalid server integer");
        }
        return value.asLong();
    }

    private static Protocol.Vec2 vector(MessageUnpacker input) throws IOException {
        return new Protocol.Vec2(finite(input), finite(input));
    }

    private static float finite(MessageUnpacker input) throws IOException {
        float value = input.getNextFormat().getValueType() == ValueType.INTEGER
                ? input.unpackBigInteger().floatValue() : (float) input.unpackDouble();
        if (!Float.isFinite(value)) throw invalid("numeric field");
        return value;
    }

    private static String identifier(MessageUnpacker input) throws IOException {
        if (input.getNextFormat().getValueType() != ValueType.STRING) throw invalid("identifier type");
        int size = input.unpackRawStringHeader();
        if (size > 256) throw invalid("identifier length");
        var value = new String(input.readPayload(size), StandardCharsets.UTF_8);
        if (value.isEmpty()) throw invalid("identifier");
        return value;
    }

    static String phase(String value) {
        if (!"lobby".equals(value) && !"running".equals(value) && !"paused".equals(value)) {
            throw invalid("phase");
        }
        return value;
    }

    private static Integer optionalIndex(MessageUnpacker input, int length) throws IOException {
        return input.tryUnpackNil() ? null : (int) integer(input, 0, length - 1L);
    }

    private static IllegalArgumentException invalid(String field) {
        return new IllegalArgumentException("invalid binary state frame: " + field);
    }
}
