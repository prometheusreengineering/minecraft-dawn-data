# Contributing

Want help contributing? Join the [Discord](https://discord.gg/BFDWmPfmXg)!

This repository records the test account's Dawn session and serves it to the
[Dawn patch](https://github.com/prometheusreengineering/minecraft-dawn)'s CI. Problems with the patch itself go to its
repository.

Please use [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/) in your pull request titles.

## Code Contributions

### Building and testing

`mvn -B package` (Java 25) builds and tests both modules:
- `dawn-replay`: the recorder, the publishing filter and the replay, in one jar.
- `replay-agent`: the Java agent the game runs with. It's Java 8, since Dawn's oldest builds run on it, except
  `ReplayResolverProvider` (Java 18).

The tests never use a real recording: `SanitizerTest` and `ServeServerTest` share a made-up session with everything a
real one can leak. `AgentEndToEndTest` starts a JVM with the packaged agent, and `AgentJvmTest` runs the agent on every
Java home in `REPLAY_JVMS` (a path-separator list; CI gives it a Java 8 and 17), so both need a full `mvn package`.

Every pull request runs `build.yml`: the same build on Linux and Windows, with no secrets and no game. Recording only
ever runs from main (see the README's [token](README.md#the-token) section), so a change to the recorder or the filter
is first recorded with the account after it's merged. Record locally first when you change either.

### Rules

- **A raw recording is never committed or shared.** `.gitignore` has `recording*.jsonl`. Only `dawn-replay sanitize`'s
  output is published, and only to the `snapshot` branch.
- **The publishing filter is an allowlist and stays one.** A new endpoint, field or channel is dropped or blanked until
  it's listed in `Sanitizer`. When Dawn needs one, add it with a case in `SanitizerTest` showing what personal data
  around it is still removed. `Sanitizer.check` is never loosened.
- **The replay answers from what was recorded,** and makes up only what is never recorded (login, the test token) or
  what a session changes (the equipped loadout and its event). When it lacks an answer, record one.
- **Dawn's classes are never targeted.** Dawn Loader downloads a newly obfuscated client at every start, so the redirect
  depends only on the host name and port 443.

### How Dawn is redirected

Dawn's client has two channels to its backend, both on `api.dawn.gg`:
- REST, at `DAWN_API_URL`, which the patch already points at its proxy, whose own upstream is `api.dawn.gg`.
- A websocket, `wss://api.dawn.gg/v2/ws`. Its URL is fixed in a renamed class that changes with every Dawn build, and
  it connects with Netty to port 443.

Neither can be pointed elsewhere from inside Dawn, but both look the host up through the JDK and trust the JDK's default
CAs. So the test game runs with **`replay-agent`**, a Java agent that:
- resolves the hosts in `prometheus.replay.hosts` to `prometheus.replay.address` (127.0.0.1), and every other name as
  usual: through a JDK resolver (`InetAddressResolverProvider`) from Java 18, and before that by putting its own name
  service in front of the JDK's (`NameServices`), so every Java Dawn's targets run on works, 8 included;
- adds the CA in `prometheus.replay.ca` to the JDK's trusted CAs (`javax.net.ssl.trustStore`).

Dawn still checks the certificate against `api.dawn.gg`. **`dawn-replay`** listens on `127.0.0.1:443` with a
certificate for that name, issued by a CA it makes for the run. The CA's key never leaves the process's memory and the
CA expires in two days, so nothing but that one game trusts it.

Dawn's client does no pinning, no signature checks and no MACs. It only reads the `sub` of its access token, without
checking the signature. `DAWN_ACCESS_TOKEN` (a system property or env var) skips the Minecraft-session login, so a
replayed game needs no credentials at all.

### Recording

`dawn-replay record` passes everything through to the real `api.dawn.gg`, through real DNS with real certificate
checks, and writes each call and websocket message to `recording.jsonl` (format: `RecordingWriter`):
- Headers are never recorded: that's where the bearer token goes.
- Login calls (`auth/`, `minecraft/server-id`, `minecraft/has-joined`) keep only their path and status.
- Token-named fields and parameters, and JWT-shaped strings, are redacted everywhere else.

A raw recording still holds the account's session (profile, owned cosmetics, friends), so it is never committed or
published as is: see [Publishing](#publishing).

`scripts/record.sh` downloads Dawn Loader standalone, starts the recorder (`scripts/start-recorder.sh`) and runs
`verity-record.json` (plain Dawn on 1.21.11 with the account Verity has).

With `RECORD_EXERCISE=SECONDS`, the recorder changes the loadout itself (`Exercise`), so a recording nobody uses the
wardrobe in still holds the equip flow:
1. It waits until Dawn has fetched its loadout and subscribed to `cosmetics.loadout`, then that many seconds more.
2. It equips an owned cosmetic, or unequips everything when the account owns nothing else, with the headers Dawn sent.
3. The backend pushes `cosmetics.loadout.changed` and Dawn fetches the loadout again.
4. It puts the loadout back as it was.

`RECORD_SMOKE_SEC` sets how long the game stays open.

### The record workflow

`.github/workflows/record.yml` runs every 6 hours, by hand, and on pushes to main:
- It records one headless session with the test account, with `RECORD_EXERCISE=20`.
- It sanitizes the recording.
- It force-pushes one commit to the `snapshot` branch: `published.jsonl`, `dawn-replay.jar`, `replay-agent.jar` and
  `manifest.json` (when, from which commit and run, the format version, Dawn Loader standalone's SHA-256 and the
  targets).
- It adds the catalog's new and changed entries to `cosmetics.json` (`scripts/catalog.py` takes them out of the published
  recording).
- A second failure in a row opens an issue, and the next success closes it.

Publishing the snapshot, the cosmetics list and the issue are `recording.py`, in
[prometheusreengineering/.github](https://github.com/prometheusreengineering/.github), as in every data repository.

It needs the `verity-account` environment, with deployment branches limited to main and the test account's
`VERITY_MSA_REFRESH_TOKEN` (`verity account ci-token <name>`). The test account must own a Dawn cosmetic, or wear one.
The raw recording and the recorder's log never leave the runner. The Verity report it uploads holds the game's logs, as
essential-data's does.

### Publishing

`dawn-replay sanitize --in recording.jsonl --out published.jsonl` cuts a recording down to an allowlist (`Sanitizer`):
- Only the endpoints a replayed wardrobe needs are kept. The catalog and the loader's manifest are the same for every
  account and are kept as they are.
- Every other body keeps its shape but not its values:
  - The account's id and names become a test user's (`00000000-0000-4000-8000-00000000da00`, `PrometheusTest`).
  - Friends, trades and bans are emptied.
  - Times become one fixed time, and pagination cursors become `page-N`.
  - Any other string is blanked, unless it's an enum constant, a number, a cosmetic id, a loadout slot or a websocket
    channel.
- Of the websocket, the protocol and the wardrobe's own events are kept; pushes on other channels (messages, friends,
  trades) are dropped.
- Login calls are dropped.

It then checks its own output and refuses to write a file that still holds the account's id, a name or a token outside
the public bodies. It also refuses one the replay couldn't use (`Replayable`): one without the profile, the catalog,
the owned and equipped cosmetics, a loadout change with its push, or the websocket's welcome and loadout
subscription.

### Replaying

`dawn-replay serve --recording published.jsonl` is `api.dawn.gg` again, from the recording (`ReplayBackend`):
- **REST:** answered with what was recorded for the same method and path, with its query or else without.
- **Equipped loadout:** kept as state. A `PUT cosmetics/equipped` replaces the slots and bumps the revision, and every
  websocket subscribed to `cosmetics.loadout` gets `cosmetics.loadout.changed`, as from the real backend.
- **Login:** answered with an unsigned test JWT for the recording's user. `--token FILE` writes one for
  `DAWN_ACCESS_TOKEN`.
- **Websocket:** the recorded welcome, the recorded answer to each subscription, and a ping each heartbeat.
- **Manifests:** Dawn Loader asks for its version's manifest before loading Dawn, and the recording has only its own
  version's. `--manifests DIR` answers the others from `DIR/<minecraft>-<loader>/manifest.json`, Dawn's public
  manifests, which the patch's CI downloads for every version it runs.
- **Anything else:** a 404, listed in `--unanswered FILE`.
- **Changes:** every `PUT cosmetics/equipped` is listed in `--changes FILE`. The patch answers those itself, so its CI
  fails when one gets here.

`scripts/replay.sh` runs one game against it as the patch's CI does: an offline account, no real one involved.

### Limits

- **The JDK's name services:** before Java 18 the agent replaces a private field of `InetAddress`. It's checked on 8,
  17 and the build's Java (`AgentJvmTest`); a JDK that lays it out differently fails the agent at start.
- **Port 443:** Dawn's websocket only connects to 443, so the port must be free on 127.0.0.1.

### AI

The use of AI-generated code is allowed so long as
 - It is used alongside human-generated code (fully vibe-coded PRs are not allowed)
 - You are the one creating and discussing the PR. We do not want to talk to your agent.
 - You are able to explain the code your agent has written as if you wrote it.
