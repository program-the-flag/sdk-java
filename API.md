# Java SDK API reference

From the standalone checkout, run `gradle javadoc` and open `build/docs/javadoc/index.html`. Search by method, class or record. The same Javadoc is packaged with the Maven publication, including record components, parameters, return values and exceptions.

`PlayerClient` holds one account session in memory and makes blocking HTTP calls. Its network methods throw `PlayerClient.ApiException` for a rejected request (inspect `status`, `code` and the message), `IOException` for I/O failures, and `InterruptedException` when interrupted. Empty HTTP responses become Jackson null nodes. Use the no-argument constructor for the hosted game or supply a server via `new PlayerClient(server)`.

## Controller callbacks

Pass a `BotRunner.Strategy` to `BotRunner.run`. Only `inputs` is required. Existing lambdas still work.

| Callback | When it runs |
| --- | --- |
| `setup(state, context)` | In the lobby to choose a formation and team name. The runner handles readiness. |
| `inputs(state, context)` | On running snapshots subject to the input rate limit. Pausing stops these calls. |
| `onReset(BotRunner.ResetReason.MATCH, context)` | Before setup when play returns to the lobby, including a new tournament fixture. The initial lobby and lobby refreshes skip this callback. A reconnect that missed the lobby can also report a new match if the server tick went backwards. |
| `onReset(BotRunner.ResetReason.ROUND, context)` | On a `round_reset` event during a match. A score without a field reset leaves the strategy alone. |

`context.tick()` gives the snapshot or event tick. `context.elapsedSeconds()` divides it by the configured tick rate. Both start at zero each match, freeze during pauses and advance through score breaks. A round reset keeps the match clock. Calls can skip ticks.

For a three-second opening, insert this inside the starter’s `inputs` loop after the team and jail checks, before testing `unit.carryingFlagId()`. Once the wait ends, the starter continues to sprint or steer home. Only a new match repeats the wait.

```java
if (context.elapsedSeconds() < 3) {
    commands.add(new UnitInput(unit.id(), 0, 0, 0));
    continue;
}
```

## Host a match from JSON

With a signed-in account client named `api`, the following creates a match with reservable slots and prepares its host socket. The server accepts either a full `config` or overrides through `map` and `settings`. Combining those forms fails validation.

```java
var json = new ObjectMapper();
var setup = json.createObjectNode();
setup.putObject("access").put("visibility", "public");
setup.set("config", api.matchDefaults());
JsonNode arena = api.createMatch(setup);
String matchId = arena.required("matchId").asText();
var host = api.host(arena);
```

The response includes `matchId`, `hostWebsocketPath`, `controllerWebsocketPath` and `watchPath`. Connect the host socket before sending commands. A player claims a team to receive its controller grant. End the match by ID when play finishes.

### JSON shapes used by the account client

Keys are case-sensitive. Keep identifiers and credentials as strings. The following fields are the ones a client needs to move from one operation to the next.

| Object | Fields used by a player |
| --- | --- |
| Match setup | Required `access` is `{"visibility":"public"}` or `{"visibility":"private","password":"private-game-password"}`. For overrides, use `settings` for top-level match settings and `map` for a map definition. |
| Match configuration | Includes `field: {width, height}`, simulation and broadcast rates (`tickRateHz`, `updateRateHz`), `maxInputRateHz`, `teams`, `roster`, `terrain`, `flagsPerTeam`, `jailLockSeconds`, `jailbreakCooldownSeconds` and `seed`. Each team has an `id`, `territory`, `jail` and flag bases. Read the current defaults before changing any values. |
| Field and terrain | Authored maps allow up to 9,000 units on each axis. The server generates terrain effects from the map's surface kinds. A manually configured field allows up to 10,000 units on each axis. Supply an `effect` for every non-wall terrain patch in a full configuration and omit it for walls. The SDK requests authored layouts on hosted connections. Use `terrain` for resolved patches even if `map` is absent. |
| Match listing | Pass the `gameId` to `joinMatch`. The server assigns an available team and returns its `teamId`. For an existing reservation, read `playerJoining.ownTeam.claimId` from `listGames`. |
| Reservation | `{teamId, name, color, claimId, controllerWebsocketPath, credential}`. Give the whole object to the controller factory. Keep the replacement identifiers returned when resuming. |
| Owned arena | `arenaId`, `kind`, `hostWebsocketPath`, `controllerWebsocketPath` and `teams[]`. Team entries expose `teamId`, `hasCredential` and, when applicable, `credentialVersion`. |
| Practice | Choose one setup. Use `{}` for the scripted course, `{"presetId":"obstacle-course"}` for an exercise, `{"mapId":"grass_field"}` for a built-in field, or `{"preset":{"tournamentId":"…","stage":0,"side":0}}` for a released stage. The response includes `arenaId`, both socket paths and `controllerCredential`. An ordinary reset takes `radius`, `topSpeed`, `forwardAcceleration`, `rearwardAcceleration`, `lateralAcceleration`, `angularAcceleration` and `flagSpeedMultiplier`. |
| Tournament setup | `event` has a `title`, four `stages` and optional `manualAdvancement`. Each stage includes a `name`. Its `settings` accepts only `seed`, `tickRateHz`, `updateRateHz`, `maxInputRateHz`, `jailLockSeconds`, `jailbreakCooldownSeconds` and `roster`. Use the stage's `map` to change the field or terrain. The top-level `access` controls visibility. |
| Full placement | Set `event.format` to `fullPlacement` to rank everyone. Omit it for single elimination. `standaloneGrandFinal` defaults to true in full placement and is enforced at 50 teams. `placementPreset` takes a stage name, map options and only `settings.roster`. It defaults to 125 × 76 with ten units per team. |
| Placement progression | A fixture’s `positions` array gives the bracket range. The lower bound exceeds one for placement matches. `tournament.event.positions` maps each team ID to its current range. Keep following after losses until participation is complete. Equal bounds in participation’s `positions` give the final rank. Use `placement: true` in a practice preset for a released placement stage. |
| Bracket detail | `tournament.rounds[stage][fixture]` holds teams, scores and the winner. `activeWave` is null or `{stage, fixtures}`. `liveFixtures[]` gives each arena's stage, index, watch path and phase. `myTeam` is null until registration. In group standings, `points` awards 3 for a win, 1 for a draw and 0 for a loss. The `captures` field sums all match points, including points for jailing the opposing roster. |
| Entrant progress | `{teamId, status, matchId, results, champion}`. Request a controller grant separately with `tournamentCredential`. Status is `waiting`, `playable`, `eliminated` or `complete`. A non-null `matchId` identifies the current fixture. |

## Account client

All method names below belong to `PlayerClient`. JSON keys use camelCase in both requests and responses.

### Account and discovery

| Method | When to use it |
| --- | --- |
| `account` | Read account status, including enabled, signedIn and eventOrganizer. Call before prompting for credentials. |
| `signup` | Register with email, password and beta code, and retain the new session in this client. Success has an empty response body. |
| `login` | Sign in with email and password and retain the session in memory for subsequent account and host requests. Success has an empty response body. |
| `logout` | End the account session and clear its cookie. Success has an empty response body. |
| `listGames` | List visible games with gameId, gameType, visibility, player and spectator counts, and available joining or viewing paths. |
| `joinableMatches` | List lobbies where this account can reserve a team. Use `listGames` to find matches you already joined. |
| `ownedArenas` | List arenas owned by this account with arenaId, kind, socket paths and team credential versions. Use these to resume hosting or reopen a team. |
| `watchLink` | Mint a single-use spectator URL for a match you own, reserved, or play in a live fixture. Share the entire URL including its fragment. An unused link expires after five minutes. |

### Reserve or host a match

| Method | When to use it |
| --- | --- |
| `joinMatch` | Reserve the first open external team in a match lobby using an optional display name and the private match password if required. Returns teamId, name, claimId, controllerWebsocketPath and credential. |
| `connectTeam` | Get a terminal key for your disconnected team using its current claimId. This replaces any previous terminal key and preserves the original controller key. |
| `resumeTeam` | Recover your reservation using the match ID and current claimId. Save the returned replacement claimId and credential for subsequent calls. |
| `leaveTeam` | Release your lobby reservation using the match ID and current claimId. Success has an empty response body. |
| `matchDefaults` | Fetch the complete default match configuration, including field, teams, roster and rates. Use it as the starting configuration for a new match. |
| `createMatch` | Host a match. Supply access, optional config from match defaults, and optional `claimTeam: { name? }` to reserve an external team for this account before listing. Returns matchId, watchPath, hostWebsocketPath, controllerWebsocketPath, and the playerTeam grant when requested. |
| `endMatch` | Close the match identified by matchId and release the owner's hosting slot. Success has an empty response body. |
| `reopenTeam` | As owner of a lobby, reopen a team slot using its current `credentialVersion`. A stale version fails the precondition. Success has an empty response body. |

### Practice

| Method | When to use it |
| --- | --- |
| `practicePresets` | Discover curated exercises and pass the selected id as `presetId` to `createPractice`. |
| `createPractice` | Create a practice lobby with `{}` or exactly one of `presetId`, `mapId` or `preset`. Add `"opponent":"cpu_advanced"` or `"opponent":"cpu_xtreme"` for a harder 1v1, built-in field or released stage. The controller must signal readiness to start. Returns arenaId, hostWebsocketPath, controllerWebsocketPath and controllerCredential. |
| `rotatePracticeCredential` | Replace the owned practice arena's controller key. Pass the returned credential and the owned arena to the practice controller factory. |
| `endPractice` | Close the practice arena identified by arenaId and release the owner's slot. Success has an empty response body. |

### Socket factories

| Method | When to use it |
| --- | --- |
| `controller` | Create a team socket from a reservation or tournament grant containing controllerWebsocketPath, teamId and credential. |
| `practiceController` | Create the player socket from a new practice arena's controllerWebsocketPath and controllerCredential, or supply a rotated grant with credential when resuming. |
| `host` | Create a host socket from an owned arena's hostWebsocketPath and the current account session. Connect it before sending host commands. |

### Enter or follow a tournament

| Method | When to use it |
| --- | --- |
| `listTournaments` | List tournament summaries (id, title, visibility and registration state). Select the active or archived list and paginate with offset and limit. |
| `tournament` | Read bracket detail including tournament, myTeam, standings, activeWave, releasedStages and liveFixtures. Supply an unlock grant when private access requires it. |
| `unlockTournament` | Exchange a private tournament password for a spectator/entry grant and its expiresInSeconds lifetime. |
| `enterEvent` | Register the signed-in account's team under the supplied display name while registration is open. Returns updated bracket detail. For private entry use the overload taking an unlock grant. |
| `tournamentCredential` | Issue a reusable controller grant for your entrant with teamId, credential and controllerWebsocketPath. Request replacement only to revoke a previously issued key. Save the key when issued. |
| `participation` | Read your entrant's teamId, status, current matchId (when assigned), results and champion. Use it to follow the same team across fixtures. |
| `runTournament` | Install setup and progress callbacks. Interrupt the calling thread to cancel. Returns the final participation state on elimination or completion. |

### Organize a tournament

| Method | When to use it |
| --- | --- |
| `ownedTournament` | Read the active tournament hosted by this account, or JSON null when there is none. |
| `createTournament` | As organizer, create an event with event.title, four entries in event.stages, optional event.manualAdvancement, event.format, event.standaloneGrandFinal, event.placementPreset and access settings. Returns the tournament, including id, config and rounds. |
| `lockRegistration` | As organizer, close registration and draw the event groups. Returns updated bracket detail. |
| `prepareWave` | As organizer, provision the next wave's fixture arenas using its zero-based stage and a fixture index from activeWave. Returns updated bracket detail. |
| `startWave` | As organizer, start the prepared wave using its zero-based stage and fixture index. Returns updated bracket detail. |
| `retryEventFixture` | As organizer, request a retry for the specified zero-based stage and fixture index. Returns updated bracket detail. |
| `advanceStage` | As organizer, release the pending zero-based stage in a manually advanced event. Returns updated bracket detail. |
| `deleteTournament` | As organizer, end and archive the tournament by ID. Success has an empty response body. |

## Real-time controller

Construct `ProgramTheFlagClient(url, teamId, credential, clientName)` for a hosted team, or use the account factories above. `practice(url, credential, clientName)` constructs a practice player directly. Register callbacks before `connect()`. The future completes on the server welcome. Connection overloads accept handshake headers and optional score breaks. `isConnected()` reports whether the join succeeded and the socket remains open.

| Callback | Payload |
| --- | --- |
| `lobbySetup` | Build a `Protocol.ConfigureTeamPayload` from the first lobby snapshot. The SDK sends readiness after the matching setup acknowledgment. |
| `onConfig` | Full match configuration as Jackson JSON. |
| `onMatchResult` | Final result as Jackson JSON and the server tick. The controller receives the winner, decision and each team's score and pickups. |
| `onSnapshot`, `onEvent` | Decoded `Protocol.StateSnapshot` or `Protocol.GameEvent` and server tick. |
| `onAck`, `onPong`, `onScoreBreak` | Typed acknowledgment, ping reply or optional score countdown and server tick. |
| `onError` | `Protocol.ServerError` with the rejected sequence, field path and recovery flag when available. |
| `onClientError`, `onClose` | Local `ClientException` with `kind()` (`TRANSPORT`, `PROTOCOL` or `CALLBACK`), or notification that the attempt ended. |

Command methods queue a send on the connected socket. Use `onAck` for accepted game commands, `onPong` for successful pings and `onError` for server rejections.

| Command | Role and behavior |
| --- | --- |
| `configureTeam` | Set your team's lobby display name and unit names, starting positions and headings. Omitted fields keep their current values. During a round-ending countdown only formation changes are allowed. |
| `setTeamReady` | Set or clear your team's lobby readiness. In practice, setting true starts play, including after a reset. |
| `sendInputs` | Send one replacement batch during running play with distinct unit IDs and finite axes within [-1, 1]. In hosted matches and tournaments, the SDK automatically omits commands with three zero axes when every ID belongs to your current roster. An all-neutral batch still sends `inputs: []`. Refresh active controls within 250 ms of simulation time and respect maxInputRateHz. |
| `configureMatch` | As host, apply a complete match configuration in the lobby. Fetch the defaults before editing field, teams, roster or timing. |
| `startMatch` | As host, start the simulation from the lobby. Inspect teamSetup first if you want to wait for players. |
| `pauseMatch` | As host, pause a running standard match and retain the current field state. |
| `resumeMatch` | As host, continue a paused standard match. |
| `resetMatch` | As host, reset a standard match to its lobby, clearing scores and team readiness. |
| `resetPractice` | As practice host, reset the arena with the supplied radius, movement stats and flagSpeedMultiplier. Released-stage presets have fixed stats. |
| `ping` | Send a nonce to be echoed in a pong. Use the matching nonce to measure round-trip time. |
| `close` | Close this connection and release its transport. A subsequent connection starts a new command sequence. |

Every accepted batch replaces all previous controls. Omitted units become neutral. The SDK learns ownership from a full snapshot or keyframe and clears it on a configuration change, missing baseline or reconnect. It keeps every row in Practice, while ownership is unknown, and when a batch is too large or contains an unknown or opposing unit. This preserves server validation. Duplicate IDs still fail locally before filtering. The SDK keeps nonzero commands even for jailed units.

### Browser Local Practice

Use the configured team command from Local Practice with the standard strategy runner. The browser supplies the loopback invitation, trusted origin and team ID through the launch environment. The capture tutorial opens the demo in your browser and pairs automatically with its single-player listener. The printed code is a fallback for manual pairing.

## Protocol types and units

Open `game.programtheflag.Protocol` in Javadoc for the complete record and component index.

- **Steering.** `UnitInput` identifies one roster unit. All three axes are finite values from −1 to 1. Positive forward accelerates along its facing, positive lateral accelerates toward its local right, and positive turn rotates clockwise. Batch distinct owned units in a single command.
- **State.** `StateSnapshot` contains the phase, scores, team connections, units and flags at the event tick. `state.clock()` is nullable. When present it provides `overtime()` and `secondsRemaining()`. Each `TeamScore.flagPickups()` includes all successful steals. Untimed games have no clock. `UnitState` positions use field units, velocities use field units per second, and heading uses radians. World X increases right and Y down. A heading of zero faces right. Use the optional carrying flag ID on a unit or the optional carrier ID on a flag to track possession.
- **Jailbreak cooldown.** `state.jailbreakCooldownTicks()` maps the owning team ID of each unavailable jail to its remaining active ticks. The cooldown lasts 15 seconds by default (minimum 1). Every free unit still inside when it ends goes to jail. The Match Feed reports the start and expiry. See [Tagging and jail](GAME.md#tagging-and-jail).
- **Hazards.** A unit that enters hazardous terrain returns any carried flag to base and goes to an opposing jail. With three or more teams each opposing jail is equally likely. The `terrain_hazard` event marks the impact point. The usual jail lock and rescue rules apply. If all units are jailed in solo practice or a match with three or more teams, expect a `round_reset` after one second without a score.
- **Setup.** `UnitSetup` uses actual snapshot unit IDs. A starting position is a world-space center inside team territory. An optional starting rotation sets the heading in radians, clockwise from positive X. `ConfigureTeamPayload` can update the team name or selected units. Changing setup clears lobby readiness.
- **Replies.** `AckPayload` identifies the accepted sequence. For inputs it also gives the earliest eligible simulation tick. A newer batch from the same team can supersede the inputs before that tick. `PongPayload` echoes the ping nonce. An absent countdown in `ScoreBreakPayload` clears the score-break display.
