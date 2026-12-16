package game.programtheflag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Account, host, and entrant operations. Sessions are held in memory. */
public final class PlayerClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final URI origin;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private volatile String cookie = "";
    private java.util.function.LongConsumer capacityRetryListener;

    /**
     * Report when match or Practice creation is waiting for server capacity.
     * @param listener receives the number of seconds until the next attempt
     */
    public void onCapacityRetry(java.util.function.LongConsumer listener) {
        capacityRetryListener = listener;
    }

    /** Create an account client for the hosted game. */
    public PlayerClient() { this("https://programtheflag.dev"); }
    /**
     * Create an account client for the specified game origin.
     * @param server HTTPS game origin, or HTTP on loopback for local development.
     * @throws IllegalArgumentException if the origin is invalid or uses insecure transport outside loopback
     */
    public PlayerClient(String server) {
        var uri = URI.create(server);
        if (uri.getHost() == null || uri.getUserInfo() != null || !("https".equals(uri.getScheme()) ||
                ("http".equals(uri.getScheme()) && java.util.Set.of("localhost","127.0.0.1","[::1]").contains(uri.getHost()))))
            throw new IllegalArgumentException("Use HTTPS or a loopback development server");
        origin = URI.create(uri.getScheme() + "://" + uri.getRawAuthority());
    }
    /** HTTP failure with the response status and machine-readable game error code. */
    public static final class ApiException extends IOException {
        /** HTTP response status. */
        public final int status;
        /** Machine-readable service error code. */
        public final String code;
        ApiException(int status, JsonNode error) {
            super(error.path("message").asText("HTTP " + status));
            this.status = status;
            code = error.path("code").asText("http_error");
        }
    }
    URI uri(String path) {
        var uri = origin.resolve(path);
        if (!origin.getScheme().equals(uri.getScheme()) || !origin.getRawAuthority().equals(uri.getRawAuthority()))
            throw new IllegalArgumentException("Unexpected server origin");
        return uri;
    }
    private String ws(String path) { return uri(path).toString().replaceFirst("^http","ws"); }
    private static String seg(String id) {
        if (id.isEmpty() || id.equals(".") || id.equals("..")) throw new IllegalArgumentException("Invalid identifier");
        return URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+","%20");
    }
    private JsonNode request(String method, String path, Object body, Map<String,String> headers) throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder(uri("/api/v2/" + path)).timeout(Duration.ofSeconds(15))
                .header("Origin", origin.toString());
        if (!cookie.isEmpty()) builder.header("Cookie", cookie);
        headers.forEach(builder::header);
        var publisher = HttpRequest.BodyPublishers.noBody();
        if (body != null) {
            builder.header("Content-Type","application/json");
            publisher = HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
        }
        var request = builder.method(method,publisher).build();
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        var res = http.send(request, HttpResponse.BodyHandlers.ofString());
        while (res.statusCode() / 100 != 2) {
            JsonNode error;
            try { error = JSON.readTree(res.body()); } catch(IOException e) { error = null; }
            long seconds;
            try { seconds = res.headers().firstValueAsLong("Retry-After").orElse(5); }
            catch (NumberFormatException ignored) { seconds = 0; }
            if (method.equals("POST") && (path.equals("matches") || path.equals("practice-arenas"))
                    && res.statusCode() == 503 && error != null && error.path("code").asText().equals("cpu_capacity")
                    && seconds > 0 && seconds <= 30 && System.nanoTime() + Duration.ofSeconds(seconds).toNanos() <= deadline) {
                if (capacityRetryListener != null) capacityRetryListener.accept(seconds);
                Thread.sleep(Duration.ofSeconds(seconds));
                if (System.nanoTime() < deadline) {
                    res = http.send(request, HttpResponse.BodyHandlers.ofString());
                    continue;
                }
            }
            throw new ApiException(res.statusCode(), error == null ? NullNode.instance : error);
        }
        for (var value : res.headers().allValues("Set-Cookie")) {
            var pair = value.split(";",2)[0];
            if (pair.matches("__Host-ptf-session=([0-9a-f]{64})?")) cookie = pair.endsWith("=") ? "" : pair;
        }
        return res.body().isBlank() ? NullNode.instance : JSON.readTree(res.body());
    }
    /**
     * Create a host socket from an owned arena's hostWebsocketPath and the current account session. Connect it before sending host commands.
     * @param arena Arena response from creation or the owner's arena list.
     * @return A disconnected client ready to configure and connect.
     */
    public ProgramTheFlagClient host(JsonNode arena) {
        var headers = cookie.isEmpty() ? Map.of("Origin",origin.toString()) : Map.of("Origin",origin.toString(),"Cookie",cookie);
        return ProgramTheFlagClient.host(ws(arena.required("hostWebsocketPath").asText()), headers);
    }
    /**
     * Create a team socket from a reservation or tournament grant containing controllerWebsocketPath, teamId and credential.
     * @param grant Issued credential object containing the team key.
     * @return A disconnected client ready to configure and connect.
     */
    public ProgramTheFlagClient controller(JsonNode grant) {
        return new ProgramTheFlagClient(ws(grant.required("controllerWebsocketPath").asText()),grant.required("teamId").asText(),grant.required("credential").asText(),"java-controller");
    }
    /**
     * Create a player socket from a new practice arena and its controllerCredential.
     * @param arena Newly created practice response containing controllerCredential.
     * @return A disconnected client ready to configure and connect.
     */
    public ProgramTheFlagClient practiceController(JsonNode arena) {
        return ProgramTheFlagClient.practice(ws(arena.required("controllerWebsocketPath").asText()), arena.required("controllerCredential").asText(), "java-practice");
    }
    /**
     * Resume an owned practice arena with a rotated practice credential.
     * @param arena Arena response from creation or the owner's arena list.
     * @param grant Issued credential object containing the team key.
     * @return A disconnected client ready to configure and connect.
     */
    public ProgramTheFlagClient practiceController(JsonNode arena, JsonNode grant) {
        return ProgramTheFlagClient.practice(ws(arena.required("controllerWebsocketPath").asText()), grant.required("credential").asText(), "java-practice");
    }
    /**
     * List lobbies where this account can reserve a team. Pass the gameId to joinMatch.
     * The server assigns an open team. Use listGames to find existing reservations.
     * @return Match listings with open slots and no reservation for this account.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode joinableMatches() throws IOException, InterruptedException {
        var result = JSON.createArrayNode();
        for (var game : listGames()) {
            var joining = game.path("playerJoining");
            if (game.path("gameType").asText().equals("match") && joining.path("phase").asText().equals("lobby")
                    && !joining.hasNonNull("ownTeam") && !joining.path("openTeams").isEmpty()) result.add(game);
        }
        return result;
    }
    /**
     * Mint a single-use spectator URL for a match you own, reserved, or play in a live fixture. Share the entire URL including its fragment. An unused link expires after five minutes.
     * @param id Match ID (matchId or the listing’s gameId).
     * @return Absolute single-use spectator URI.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public URI watchLink(String id) throws IOException, InterruptedException {
        return uri(request("POST", "matches/" + seg(id) + "/watch-link", null, Map.of()).required("path").asText());
    }
    /**
     * Read account status, including enabled, signedIn and eventOrganizer. Call before prompting for credentials.
     * @return Account object with enabled, signedIn and eventOrganizer.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode account() throws IOException, InterruptedException {
        return request("GET", "account", null, Map.of());
    }
    /**
     * Register with email, password and beta code, and retain the new session in this client. Success has an empty response body.
     * @param email Account email address.
     * @param password Account password.
     * @param code Beta registration key.
     * @return JSON null node on success.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode signup(String email, String password, String code) throws IOException, InterruptedException {
        return request("POST", "account/signup", Map.of("email", email, "password", password, "code", code), Map.of());
    }
    /**
     * Sign in with email and password and retain the session in memory for subsequent account and host requests. Success has an empty response body.
     * @param email Account email address.
     * @param password Account password.
     * @return JSON null node on success.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode login(String email, String password) throws IOException, InterruptedException {
        return request("POST", "account/login", Map.of("email", email, "password", password), Map.of());
    }
    /**
     * End the account session and clear its cookie. Success has an empty response body.
     * @return JSON null node on success.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode logout() throws IOException, InterruptedException {
        return request("POST", "account/logout", null, Map.of());
    }
    /**
     * List visible games with gameId, gameType, visibility, player and spectator counts, and available joining or viewing paths.
     * @return Array of visible game listings.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode listGames() throws IOException, InterruptedException {
        return request("GET", "games", null, Map.of());
    }
    /**
     * List arenas owned by this account with arenaId, kind, socket paths and team credential versions. Use these to resume hosting or reopen a team.
     * @return Array of owned match and practice descriptors.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode ownedArenas() throws IOException, InterruptedException {
        return request("GET", "arenas", null, Map.of());
    }
    /**
     * Fetch the complete default match configuration, including field, teams, roster and rates. Use it as the starting configuration for a new match.
     * @return Complete MatchConfig JSON ready to edit and send.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode matchDefaults() throws IOException, InterruptedException {
        return request("GET", "matches/default-config", null, Map.of());
    }
    /**
     * Host a match. Supply access, optional config from match defaults. Returns matchId, watchPath, hostWebsocketPath, controllerWebsocketPath.
     * @param setup Object with access, optional config or map/settings, and optional claimTeam with an optional name.
     * @return Created match with matchId, socket paths, watchPath and the playerTeam grant when a team was requested.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode createMatch(JsonNode setup) throws IOException, InterruptedException {
        return request("POST", "matches", setup, Map.of());
    }
    /**
     * Close the match identified by matchId and release the owner's hosting slot. Success has an empty response body.
     * @param id Match ID (matchId or the listing’s gameId).
     * @return JSON null node on success.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode endMatch(String id) throws IOException, InterruptedException {
        return request("DELETE", "matches/" + seg(id), null, Map.of());
    }
    /**
     * Reserve the first open external team in a match lobby using an optional display name and the private match password if required. Returns teamId, name, claimId, controllerWebsocketPath and credential.
     * @param id Match ID (matchId or the listing’s gameId).
     * @param name Optional team name, or null for an automatic name.
     * @param password Private match password, or null for a public match.
     * @return Reservation object with claimId, teamId, name, socket path and secret credential.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode joinMatch(String id, String name, String password) throws IOException, InterruptedException {
        return request("POST", "matches/" + seg(id) + "/player-team", JSON.createObjectNode().put("name", name).put("password", password), Map.of());
    }
    /**
     * Get a terminal key for your disconnected team using its current claimId. This replaces any previous terminal key and preserves the original controller key.
     * @param id Match ID (matchId or the listing’s gameId).
     * @param claimId Current reservation claim returned by joining or resuming.
     * @return Reservation with the same claimId and a separate terminal key.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode connectTeam(String id, String claimId) throws IOException, InterruptedException {
        return request("POST", "matches/" + seg(id) + "/player-team/connect", Map.of("claimId", claimId), Map.of());
    }
    /**
     * Recover your reservation using the match ID and current claimId. Save the returned replacement claimId and credential for subsequent calls.
     * @param id Match ID (matchId or the listing’s gameId).
     * @param claimId Current reservation claim returned by joining or resuming.
     * @return Replacement reservation with a new claimId and controller credential.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode resumeTeam(String id, String claimId) throws IOException, InterruptedException {
        return request("PUT", "matches/" + seg(id) + "/player-team", Map.of("claimId", claimId), Map.of());
    }
    /**
     * Release your lobby reservation using the match ID and current claimId. Success has an empty response body.
     * @param id Match ID (matchId or the listing’s gameId).
     * @param claimId Current reservation claim returned by joining or resuming.
     * @return JSON null node on success.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode leaveTeam(String id, String claimId) throws IOException, InterruptedException {
        return request("DELETE", "matches/" + seg(id) + "/player-team", Map.of("claimId", claimId), Map.of());
    }
    /**
     * As owner of a lobby, reopen a team slot using its current
     * {@code credentialVersion}. A stale version fails the precondition. Success has an empty body.
     * @param id Match ID (matchId or the listing’s gameId).
     * @param teamId Team identifier from the match or bracket.
     * @param version Current credential version for a conditional update.
     * @return JSON null node on success.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode reopenTeam(String id, String teamId, String version) throws IOException, InterruptedException {
        return request("DELETE", "matches/" + seg(id) + "/teams/" + seg(teamId) + "/reservation", null, Map.of("If-Match", "\"" + version + "\""));
    }
    /**
     * Discover curated exercises for createPractice.
     * @return Array of exercises with id, name, description, mapId, runners, side, opponent and an optional fixed start position.
     * @throws IOException if the request fails
     * @throws InterruptedException if interrupted
     */
    public JsonNode practicePresets() throws IOException, InterruptedException {
        return request("GET", "practice-arenas/presets", null, Map.of());
    }

    /**
     * Create a practice lobby. Use presetId for an exercise. Use an empty object for the scripted course, mapId for a built-in field, or a released stage preset. The controller must signal readiness to start. Returns arenaId, hostWebsocketPath, controllerWebsocketPath and controllerCredential.
     * For 1v1, a built-in field or a released stage, set {@code opponent} to {@code cpu_advanced} or {@code cpu_xtreme} for a stronger opponent. The default is {@code cpu}.
     * @param setup Empty object for the scripted course, or exactly one of presetId for an exercise, mapId for a built-in field or preset with tournamentId, stage and side.
     * @return Practice descriptor with arenaId, socket paths and controllerCredential.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode createPractice(JsonNode setup) throws IOException, InterruptedException {
        return request("POST", "practice-arenas", setup, Map.of());
    }
    /**
     * Close the practice arena identified by arenaId and release the owner's slot. Success has an empty response body.
     * @param id Owned practice arena ID (arenaId).
     * @return JSON null node on success.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode endPractice(String id) throws IOException, InterruptedException {
        return request("DELETE", "practice-arenas/" + seg(id), null, Map.of());
    }
    /**
     * Replace the owned practice arena's controller key. Pass the returned credential and the owned arena to the practice controller factory.
     * @param id Owned practice arena ID (arenaId).
     * @return New practice credential object.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode rotatePracticeCredential(String id) throws IOException, InterruptedException {
        return request("PUT", "practice-arenas/" + seg(id) + "/controller-credential", null, Map.of());
    }
    /**
     * List tournament summaries (id, title, visibility and registration state). Select the active or archived list and paginate with offset and limit.
     * @param archived True to list archived tournaments, false for active ones.
     * @param offset Number of listings to skip.
     * @param limit Maximum number of listings to request.
     * @return Page of tournament summaries as an array.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode listTournaments(boolean archived, int offset, int limit) throws IOException, InterruptedException {
        return request("GET", "tournaments?archived=" + archived + "&offset=" + offset + "&limit=" + limit, null, Map.of());
    }
    /**
     * Read the active tournament hosted by this account, or JSON null when there is none.
     * @return Active owned tournament or a JSON null node.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode ownedTournament() throws IOException, InterruptedException {
        return request("GET", "tournament", null, Map.of());
    }
    /**
     * As organizer, create an event with event.title, four entries in event.stages, optional event.manualAdvancement, event.format, event.standaloneGrandFinal, event.placementPreset and access settings. Returns the tournament, including id, config and rounds.
     * Stage settings accept only {@code seed}, {@code tickRateHz}, {@code updateRateHz},
     * {@code maxInputRateHz}, {@code jailLockSeconds}, {@code jailbreakCooldownSeconds} and {@code roster}. Use the stage's {@code map} for geometry.
     * @param setup Object with event.title and four entries in event.stages, optional event.manualAdvancement and access.
     * @return Created tournament with id, config and rounds.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode createTournament(JsonNode setup) throws IOException, InterruptedException {
        return request("POST", "tournament", setup, Map.of());
    }
    /**
     * Read bracket detail including tournament, myTeam, standings, activeWave, releasedStages and liveFixtures. Supply an unlock grant when private access requires it.
     * @param id Tournament ID from discovery or creation.
     * @param grant Temporary private tournament unlock grant, or null for ordinary access.
     * @return Current bracket detail object.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode tournament(String id, String grant) throws IOException, InterruptedException {
        return request("GET", "tournaments/" + seg(id), null, grant == null ? Map.of() : Map.of("X-PTF-Tournament-Grant", grant));
    }
    /**
     * As organizer, end and archive the tournament by ID. Success has an empty response body.
     * @param id Tournament ID from discovery or creation.
     * @return JSON null node on success.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode deleteTournament(String id) throws IOException, InterruptedException {
        return request("DELETE", "tournaments/" + seg(id), null, Map.of());
    }
    /**
     * Exchange a private tournament password for a spectator/entry grant and its expiresInSeconds lifetime.
     * @param id Tournament ID from discovery or creation.
     * @param password Private tournament password.
     * @return Object with grant and expiresInSeconds.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode unlockTournament(String id, String password) throws IOException, InterruptedException {
        return request("POST", "tournaments/" + seg(id) + "/unlock", Map.of("password", password), Map.of());
    }
    /**
     * Register the signed-in account's team under the supplied display name while registration is open. Returns updated bracket detail.
     * @param id Tournament ID from discovery or creation.
     * @param name Team display name to register.
     * @return Updated bracket detail for this viewer.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode enterEvent(String id, String name) throws IOException, InterruptedException {
        return enterEvent(id, name, null);
    }
    /**
     * Register a team with an optional private tournament unlock grant. Returns updated bracket detail, including myTeam.
     * @param id Tournament ID from discovery or creation.
     * @param name Team display name to register.
     * @param grant Temporary private tournament unlock grant, or null for ordinary access.
     * @return Updated bracket detail for this viewer.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode enterEvent(String id, String name, String grant) throws IOException, InterruptedException {
        return request("POST", "tournaments/" + seg(id) + "/entry", Map.of("name", name), grant == null ? Map.of() : Map.of("X-PTF-Tournament-Grant",grant));
    }
    /**
     * As organizer, release the pending zero-based stage in a manually advanced event. Returns updated bracket detail.
     * @param id Tournament ID from discovery or creation.
     * @param stage Zero-based stage index.
     * @return Updated bracket detail for this viewer.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode advanceStage(String id, int stage) throws IOException, InterruptedException {
        return request("POST", "tournaments/" + seg(id) + "/stages/" + stage + "/advance", null, Map.of());
    }
    /**
     * Issue a reusable controller grant for your entrant with teamId, credential and controllerWebsocketPath. Request replacement only to revoke a previously issued key.
     * @param id Tournament ID from discovery or creation.
     * @param replace True to revoke the existing key and issue another.
     * @return Reusable team controller grant.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode tournamentCredential(String id, boolean replace) throws IOException, InterruptedException {
        return request("POST", "tournaments/" + seg(id) + "/credential", Map.of("replace", replace), Map.of());
    }
    /**
     * As organizer, close registration and draw the event groups. Returns updated bracket detail.
     * @param id Tournament ID from discovery or creation.
     * @return Updated bracket detail for this viewer.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode lockRegistration(String id) throws IOException, InterruptedException {
        return request("POST", "tournaments/" + seg(id) + "/registration/lock", null, Map.of());
    }
    /**
     * As organizer, provision the next wave's fixture arenas using its zero-based stage and a fixture index from activeWave. Returns updated bracket detail.
     * @param id Tournament ID from discovery or creation.
     * @param stage Zero-based stage index.
     * @param fixture Zero-based fixture index within the stage.
     * @return Updated bracket detail for this viewer.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode prepareWave(String id, int stage, int fixture) throws IOException, InterruptedException {
        return request("POST", "tournaments/" + seg(id) + "/wave/prepare", Map.of("stage", stage, "fixture", fixture), Map.of());
    }
    /**
     * As organizer, start the prepared wave using its zero-based stage and fixture index. Returns updated bracket detail.
     * @param id Tournament ID from discovery or creation.
     * @param stage Zero-based stage index.
     * @param fixture Zero-based fixture index within the stage.
     * @return Updated bracket detail for this viewer.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode startWave(String id, int stage, int fixture) throws IOException, InterruptedException {
        return request("POST", "tournaments/" + seg(id) + "/wave/start", Map.of("stage", stage, "fixture", fixture), Map.of());
    }
    /**
     * As organizer, request a retry for the specified zero-based stage and fixture index. Returns updated bracket detail.
     * @param id Tournament ID from discovery or creation.
     * @param stage Zero-based stage index.
     * @param fixture Zero-based fixture index within the stage.
     * @return Updated bracket detail for this viewer.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode retryEventFixture(String id, int stage, int fixture) throws IOException, InterruptedException {
        return request("POST", "tournaments/" + seg(id) + "/event/" + stage + "/" + fixture + "/retry", null, Map.of());
    }
    /**
     * Read your entrant's teamId, status, current matchId (when assigned), results and champion. Use it to follow the same team across fixtures.
     * @param id Tournament ID from discovery or creation.
     * @return Entrant status, teamId, matchId, results and champion.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode participation(String id) throws IOException, InterruptedException {
        return request("GET", "tournaments/" + seg(id) + "/participation", null, Map.of());
    }

    /**
     * Follow your entrant across fixtures until eliminated or complete. Install handlers on each new controller before connection. Returns the final participation state. Interrupt the calling thread to stop and close the active controller.
     * @param id Tournament ID from discovery or creation.
     * @param setup Callback that installs controller handlers for each newly assigned fixture.
     * @param progress Receives the entrant's participation JSON whenever it changes.
     * @param replace True to revoke the existing key and issue another.
     * @return Final participation object after completion or elimination.
     * @throws ApiException if the service rejects the request
     * @throws IOException if the request or response cannot be read
     * @throws InterruptedException if the calling thread is interrupted
     */
    public JsonNode runTournament(String id, BiConsumer<ProgramTheFlagClient,JsonNode> setup,
                                  Consumer<JsonNode> progress, boolean replace) throws IOException, InterruptedException {
        ProgramTheFlagClient bot = null;
        String current = null;
        JsonNode previous = null, tournamentGrant = null;
        try {
            while (true) {
                JsonNode state;
                try { state = participation(id); }
                catch (ApiException error) {
                    if (error.status != 503) throw error;
                    Thread.sleep(1000);
                    continue;
                }
                if (!state.equals(previous)) { progress.accept(state); previous = state; }
                var status = state.required("status").asText();
                if (status.equals("eliminated") || status.equals("complete")) return state;
                var next = state.path("matchId").textValue();
                if (!Objects.equals(next,current)) {
                    if (bot != null) bot.close();
                    current = next;
                    bot = null;
                }
                if (current != null && bot == null) {
                    try {
                        if (tournamentGrant == null) tournamentGrant = tournamentCredential(id, replace);
                        bot = controller(tournamentGrant);
                        setup.accept(bot,state);
                    } catch (ApiException e) { if (e.status != 404) throw e; }
                }
                if (bot != null && !bot.isConnected()) {
                    try { bot.connect().join(); }
                    catch (java.util.concurrent.CompletionException e) {
                        if (Objects.equals(current, participation(id).path("matchId").textValue())) throw e;
                    }
                }
                Thread.sleep(1000);
            }
        } finally { if (bot != null) bot.close(); }
    }
}
