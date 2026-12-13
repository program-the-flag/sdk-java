package game.programtheflag;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

final class ProtocolContractTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void decodesCanonicalJoinFixture() throws Exception {
        Protocol.Envelope envelope;
        try (var fixture = getClass().getResourceAsStream("/v2/join-spectator.json")) {
            envelope = mapper.readValue(java.util.Objects.requireNonNull(fixture), Protocol.Envelope.class);
        }
        assertEquals(1, envelope.sequence());
        assertEquals("join", envelope.type());
        assertEquals("spectator", envelope.payload().get("role").asText());
    }

    @Test
    void validatesNormalizedControls() {
        var input = new Protocol.UnitInput("red-runner-1", 1.0f, 0.0f, -0.5f);
        assertEquals("red-runner-1", input.unitId());
    }
}
