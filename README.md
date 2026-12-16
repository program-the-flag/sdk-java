# Program the Flag Java SDK

[Game reference](GAME.md) · [What do you want your bot to do?](GAME.md#what-do-you-want-your-bot-to-do)

Working with a coding agent? See [controller instructions](AGENTS.md) for `bot/Controller.java`, offline checks and private Practice.

## Quickstart

Use JDK 21. On Windows, replace `./gradlew` with `.\gradlew.bat`. Run the following command from this checkout.

```sh
./gradlew play local --default
```

Your browser opens a 2v2 Local Practice match on Grass Field against the CPU. Allow local network access if prompted. Play starts automatically without signing in. [How to Play](https://programtheflag.dev/how-to-play.html) shows a first edit to `bot/Controller.java`. Save, close the match tab and rerun the command to load changes.

## 1. Capture a flag in the browser demo

Open the [capture demo](https://programtheflag.dev/documentation.html#demo). On the **Browser** tab, paste the three JavaScript blocks into the console in order. To try the same demo from the SDK, select its tab and run the command below from the standalone checkout. Use JDK 21. On Windows, replace `./gradlew` with `gradlew.bat` in each command.

```sh
./gradlew how-to-play-demo
```

The command opens the demo in your default browser and pairs automatically. Allow local network access if prompted. If needed, choose **Connect manually** in the SDK tab and paste the pairing code from your terminal. The bot joins, signals ready, picks up the flag, brakes, turns, and accelerates home. The demo strategy lives in `src/main/java/game/programtheflag/HowToPlayDemo.java`. When testing on another origin, use the command shown on that page.

## 2. Play your first match with the editable starter

The capture demo uses its own scripts. From this public SDK checkout, run `./gradlew play` to open the player menu. Choose **Local Practice** and allow local-network access in the browser if prompted. No account is required.

1. Select **Grass Field** (`grass_field`), two runners per team, Team 1 **External** and Team 2 **CPU**. Click **Apply settings** and check the roster and flags under **Applied settings**.
2. In the terminal, choose **Assign bot to …** and accept `bot/Controller.java`.
3. When your team is ready, click **Start match** in the browser. Watch North and South sprint toward the flag. The carrier brakes and turns before heading home.

## 3. Edit your bot and test it offline

Follow [Build your bot](https://programtheflag.dev/documentation.html#bot) to change only `returnWithFlag` in `bot/Controller.java`. Save, click **Reset match** in the browser, choose **Restart …** in the terminal, then wait for **Ready** with a new connection number and start the match again. Compare the carrier’s running turn with the original stop. The lesson includes the original function to undo the edit.

After editing your strategy, run `./gradlew play bot test` or choose **Bots → Test my bot**. The [offline check](PLAYER_GUIDE.md#test-your-bot) runs the actual controller through a match and tournament, including resets, disconnects and a new roster. Append the path to a trusted `bot.toml` to test a separate project.

## 4. Practice and compete

Run `./gradlew practice` to start hosted Practice on Grass Field with your edited bot. The CLI uses your active profile or `PTF_SERVER_URL` and prompts for sign-in when needed.

In the player menu, choose **Play against CPU** for a default match with a live score and clock, or **Practice with this bot** to choose a scripted course, built-in map, or released tournament preset. Sign in, review your controller and roster, then start Practice. Choose **Watch in browser** to see it run.

Already reserved a team in Games? In the player menu, check the server under **Profiles** (6), then press **4** for **Matches**. Sign in with the same account and select **Connect bot** for your match and team. Press Enter to start the bot. Your browser key stays valid.

In **Practice**, choose **Obstacle Course** or **1v1**, then **Start locally** or **Start online**. See [Practice exercises](PLAYER_GUIDE.md#practice-exercises). Run `./gradlew practice list` for IDs, `./gradlew practice --preset 1v1` for hosted play or `./gradlew play local --preset obstacle-course` for browser-hosted play. The player API exposes `practicePresets()`. Supply the chosen ID as `presetId` when creating Practice.

For an official tournament, run `./gradlew tournament join TOURNAMENT_ID` from this checkout. For first registration, add `--team "Night Owls"` or save a default team name in **Profiles**. The command builds your edited starter, registers or resumes your team, and waits for fixtures. For headless sign-in or a team key already issued by the website, see the [tournament launch instructions](PLAYER_GUIDE.md#enter-or-resume-from-a-terminal).

Your starter receives each fixture's resolved terrain and roster through `context.config()`. Use the current unit radius for wall clearance when planning a route. [Read the fixture map](BOT_CONTRACT.md#read-the-fixture-map).

The runner calls `setup` in the lobby and `inputs` during play. Use `context.tick()` or `context.elapsedSeconds()` to time decisions. Clear stored targets in the optional `onReset` callback, which distinguishes new matches from field resets. [See the three-second opening example](API.md#controller-callbacks).

[Browse the Java API reference](API.md). It covers the account client, JSON requests, socket callbacks and protocol records. For searchable signatures, parameters, return values and exceptions, run `gradle javadoc` in the standalone checkout and open `build/docs/javadoc/index.html`.

## Host or join a match

For a local game, set `PTF_SERVER_URL` to the origin of the player's homepage.

```sh
./gradlew match host
./gradlew match join LOBBY_ID
```

Join accepts the full ID or the unique eight-character ID in Games and obtains a fresh team key. To play again, run the same controller with the new ID. For an existing reservation, Games provides a command with your private environment. Pass `--replace` only to revoke its current key and disconnect its bot. Set `PTF_TEAM_NAME` for a custom team name and `PTF_MATCH_PASSWORD` for a private lobby. See [player workflows](PLAYER_GUIDE.md).

The website has walkthroughs for [Practice](https://programtheflag.dev/documentation.html#practice), [hosting](https://programtheflag.dev/documentation.html#host), and [joining](https://programtheflag.dev/documentation.html#connect). For a local game, open those paths on your local origin.

To build a strategy for the shared `ptf` CLI, use `BotRunner.run(strategy)`.
See `BOT_CONTRACT.md` in the export for the launch contract.

The SDK targets Java 21 and uses the standard HTTP/WebSocket client, Jackson
for JSON control messages, and MessagePack for state frames.

### Connect to a reserved team

In **Games → Connect your bot**, copy the launch command for your SDK and shell. Run it in this checkout to start `bot/Controller.java`. Keep the command private. The runner handles setup, readiness, input pacing and reconnection.

For a custom low-level client, use the WebSocket URL, assigned team ID and credential from the reservation. Install your callbacks before connecting.

Wait for `connect()` to complete before sending commands. You can reconnect the
same client after `onClose`. `onError` receives structured server rejections.
`onClientError` reports transport, protocol, and callback failures through
`ClientException.kind()`. Scores use a `long` to represent the full unsigned
32-bit wire range.

For a private arena created at `/practice/online/`, use the URL displayed by the
browser:

```java
var client = ProgramTheFlagClient.practice(
    "wss://programtheflag.dev/ws/v2/practice/ARENA_ID/controller",
    "PRACTICE_CREDENTIAL",
    "my-practice-bot"
);
client.lobbySetup(state -> new Protocol.ConfigureTeamPayload("Runners", java.util.List.of()));
client.connect().join();
```

## Browser-local Practice

Open [Local Practice](https://programtheflag.dev/practice/local/). Select a map, set **Runners per team** and choose **External**, **CPU**, **CPU - Advanced** or **xtreme-CPU** for each team, then click **Apply settings**. Open **Connect bot** for your team, select Java, and click **Copy command**. The browser starts waiting automatically. Run the command from this checkout. If you copy the text manually or clipboard access fails, return to the browser and click **Connect**. It runs your strategy in `bot/Controller.java`. Allow local-network access and wait for **Ready** before clicking **Start match**. **Reset match** keeps the current process running. To load edits, choose **Reconnect edited bot**, stop the old process if needed and run the fresh command. Check that the connection number changes. Each external team can use a separate checkout. The **Local Practice** action in `ptf` can also manage all of your projects in one terminal.

## Tournament controller

Register your team in the bracket or through the SDK. You can follow fixtures automatically with `runTournament` as shown in the player guide in `PLAYER_GUIDE.md`. To connect manually, construct the client with the URL, team ID, and key issued for your team. In a Java 21 bot, the following loop can replace the single `client.connect().join()` after installing your callbacks. It checks the tournament URL before reconnecting and stops when the team finishes.

```java
var statusUri = java.net.URI.create(url.replaceFirst("^ws", "http"));
var http = java.net.http.HttpClient.newHttpClient();
var statusRequest = java.net.http.HttpRequest.newBuilder(statusUri)
    .header("X-PTF-Team-Id", teamId) // Tournament IDs contain only ASCII letters, digits and hyphens.
    .header("X-PTF-Controller-Credential", credential)
    .method("HEAD", java.net.http.HttpRequest.BodyPublishers.noBody()).build();
while (true) {
    int status = http.send(statusRequest, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
    if (status == 410) break;
    if (status == 204) {
        var closed = new java.util.concurrent.CompletableFuture<Void>();
        client.onClose(() -> closed.complete(null));
        readySent.set(false);
        client.connect().join();
        closed.join();
    } else if (status != 409 && status != 503) {
        throw new IllegalStateException("Tournament controller HTTP " + status);
    }
    Thread.sleep(2000);
}
```

## Public controller connections

Use the current SDK for `wss://programtheflag.dev`. The SDK sends the controller
credential in the upgrade request and sends the existing protocol v2 join
message once connected. Custom clients send `X-PTF-Controller-Credential`. For
match controllers also send `X-PTF-Team-Id` with the UTF-8 team ID
percent-encoded, using `%20` for spaces. Keep the exact team ID in the join
message. Practice controllers omit the team header and send a practice join.
Treat the credential header as a secret.

## Acknowledgments, pongs, and score breaks

Register callbacks before connecting to receive the payload and server tick.
An ACK identifies the accepted command sequence. For inputs, `appliedTick` is the
earliest eligible simulation tick. A newer batch from your team can supersede the
accepted inputs before then. A pong echoes your ping nonce. To receive countdown changes, request
score breaks when connecting. The same connection can supply upgrade headers.

```java
client.onAck((ack, tick) -> System.out.println(tick + " acknowledged " + ack.acknowledgedSequence()));
client.onPong((pong, tick) -> System.out.println(tick + " pong " + pong.nonce()));
client.onScoreBreak((scoreBreak, tick) -> System.out.println(tick + " " + scoreBreak.countdown()));
client.connect(java.util.Map.of(), true).join();
client.ping("bot-ping");
```

A countdown contains scoring team IDs, seconds remaining, and whether the field
will reset. A null countdown clears the break. Score breaks default to off.

A round-ending capture opens a five-second placement window. Use the team
configuration command with unit IDs and starting positions during the countdown.
The next formation becomes visible with two seconds left. Units keep their last
custom start or line up in the middle of their territory. Other captures pause
play for three seconds.

## Lobby setup

While the match is in the lobby, a controller can set its team's display
name, its units' display names, and their starting positions. Use unit IDs
from the lobby snapshot:

```java
client.configureTeam(new Protocol.ConfigureTeamPayload(
    "The Runners",
    java.util.List.of(new Protocol.UnitSetup("red-runner-1", "Scout", null))
));
```

Use `null` for optional fields whose values should stay unchanged. To set a
starting position, pass a `Protocol.Vec2` as the last argument to `UnitSetup`. Register
`onConfig` to read the current setup at `config.path("teamSetup").path(teamId)`.
Once that reflects the setup you want, call `client.setTeamReady(true)`.
Changing the setup clears readiness. Server rejections arrive through `onError`.

In a hosted match, the host starts play. In Practice, the arena stays in the
lobby until your controller calls `client.setTeamReady(true)`. Send movement
once the phase is `running`. A Practice reset preserves your team setup and
returns to the lobby, where your controller must signal readiness again.

## Input timing

Refresh active controls every 100 ms or faster, even when their values have not
changed, and do not exceed the match's `maxInputRateHz`. The starter runner handles this automatically. If decisions run more slowly, refresh the
latest controls on a separate timer within the input limit; stop that timer
when the controller closes or stops intentionally. Each controller sends its own input refreshes.

The server substitutes neutral controls after 250 ms of simulation time without
fresh input, rounded up to a whole tick. Heartbeats do not refresh controls.
Tick and input rates must be 10–60 Hz; state updates must be 10–20 Hz and no
greater than the tick rate. Configurations below these minimums are rejected.

### Automatic omission of neutral commands

Keep calling `sendInputs` at your usual cadence. In hosted matches and tournaments,
the SDK automatically omits commands with three zero axes once it can verify that
all IDs belong to your team. An accepted batch clears previous controls for any
omitted units. An all-neutral batch still sends `inputs: []` to release controls.

On every `inputs` call, return one command per free unit on your team, even
while waiting. Set all three axes to zero for neutral units. Returning an empty list
from the strategy skips the entire send. The runner handles input pacing.

```java
// Build one command per unit in the running snapshot callback.
var commands = snapshot.units().stream()
    .filter(unit -> unit.teamId().equals(client.assignedTeamId()))
    .map(unit -> new Protocol.UnitInput(unit.id(), unit.jailed() ? 0f : 0.5f, 0f, 0f))
    .toList();
// Send even when everyone is idle so old controls are released.
client.sendInputs(commands);
```

The SDK keeps nonzero commands even for jailed units. Practice and batches
with uncertain ownership keep all rows. See the [API reference](API.md#real-time-controller)
for validation and reconnect behavior.

## Hosted CPU teams

A team's optional match-configuration `controllerType` is `"external"` (the
default), `"cpu"`, `"cpu_advanced"` or `"cpu_xtreme"`. The host selects the controller in the
lobby. All three CPU types reject external SDK joins with `cpu_team`. Reset to the lobby and choose
External before connecting an SDK controller. CPU inputs use the same replay
format as external inputs.

## Tests

Use JDK 21 and Gradle 8.10.2. From the standalone SDK root, run `gradle test`. To build a local Maven staging repository with the library, sources, and Javadoc, run `gradle publishSdkPublicationToStagingRepository`. In the Program the Flag monorepo, add `-p sdk/java` to Gradle commands.
