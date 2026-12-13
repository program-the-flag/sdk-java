/**
 * Account access and real-time bot control for Program the Flag.
 *
 * <p>Use {@link game.programtheflag.PlayerClient} to sign in, reserve an open team, host a
 * match or enter a tournament. Account operations use camelCase JSON keys. For example, a
 * public match with reservable slots can be created with the following code:
 * <pre>{@code
 * var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
 * var setup = mapper.createObjectNode();
 * setup.putObject("access").put("visibility", "public");
 * var arena = api.createMatch(setup);
 * var host = api.host(arena);
 * }</pre>
 *
 * <p>Register callbacks on {@link game.programtheflag.ProgramTheFlagClient} before opening
 * the socket. A completed connection future means the server accepted the join. On each
 * running {@link game.programtheflag.Protocol.StateSnapshot}, compute a batch of
 * {@link game.programtheflag.Protocol.UnitInput} values for your team's units. Use
 * acknowledgments and server errors to see whether the server accepted the batch.
 */
package game.programtheflag;
