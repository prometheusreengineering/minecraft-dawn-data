# minecraft-dawn-data

Test data for [Prometheus' Dawn patch](https://github.com/prometheusreengineering/minecraft-dawn). The patch's CI checks
the signed-in wardrobe (owned, equipped, pinned cosmetics) by replaying a session that was recorded here with the test
account, so its pull requests need no account or secret. It is not a service for players.

**Status:** recording, the publishing filter and replay work locally and in tests. A real game has been recorded; one
hasn't yet been run against the replay. The scheduled record job, the snapshot branch and the Dawn patch's replay job
come next.

## How Dawn is redirected

Dawn's client has two channels to its backend, both on `api.dawn.gg`:
- REST, at `DAWN_API_URL`, which the patch already points at its proxy, whose own upstream is `api.dawn.gg`.
- A websocket, `wss://api.dawn.gg/v2/ws`. Its URL is fixed in a renamed class that changes with every Dawn build, and
  it connects with Netty to port 443.

Neither can be pointed elsewhere from inside Dawn, but both look the host up through the JDK and trust the JDK's default
CAs. So the test game runs with **`replay-agent`**, a Java agent that:
- resolves the hosts in `prometheus.replay.hosts` to `prometheus.replay.address` (127.0.0.1) through a JDK resolver
  (`InetAddressResolverProvider`, Java 18+), and every other name as usual;
- adds the CA in `prometheus.replay.ca` to the JDK's trusted CAs (`javax.net.ssl.trustStore`).

Dawn still checks the certificate against `api.dawn.gg`. **`dawn-replay`** listens on `127.0.0.1:443` with a
certificate for that name, issued by a CA it makes for the run. The CA's key never leaves the process's memory and the
CA expires in two days, so nothing but that one game trusts it.

Dawn's client does no pinning, no signature checks and no MACs. It only reads the `sub` of its access token, without
checking the signature. `DAWN_ACCESS_TOKEN` (a system property or env var) skips the Minecraft-session login, so a
replayed game needs no credentials at all.

## Recording

`dawn-replay record` passes everything through to the real `api.dawn.gg`, through real DNS with real certificate
checks, and writes each call and websocket message to `recording.jsonl` (format: `RecordingWriter`):
- Headers are never recorded: that's where the bearer token goes.
- Login calls (`auth/`, `minecraft/server-id`, `minecraft/has-joined`) keep only their path and status.
- Token-named fields and parameters, and JWT-shaped strings, are redacted everywhere else.

A raw recording still holds the account's session (profile, owned cosmetics, friends), so it is never committed or
published as is: see [Publishing](#publishing).

To record locally, build with `mvn package`, then run:
```
VERITY_CLI=/path/to/verity-cli-all.jar scripts/record.sh
```
It downloads Dawn Loader standalone, starts the recorder and runs `verity-record.json` (plain Dawn on 1.21.11 with the
account Verity has). On Linux, port 443 needs `sudo sysctl -w net.ipv4.ip_unprivileged_port_start=443`.

## Publishing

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
the public bodies.

## Replaying

`dawn-replay serve --recording published.jsonl` is `api.dawn.gg` again, from the recording (`ReplayBackend`):
- **REST:** answered with what was recorded for the same method and path, with its query or else without.
- **Equipped loadout:** kept as state. A `PUT cosmetics/equipped` replaces the slots and bumps the revision, and every
  websocket subscribed to `cosmetics.loadout` gets `cosmetics.loadout.changed`, as from the real backend.
- **Login:** answered with an unsigned test JWT for the recording's user. `--token FILE` writes one for
  `DAWN_ACCESS_TOKEN`.
- **Websocket:** the recorded welcome, the recorded answer to each subscription, and a ping each heartbeat.
- **Anything else:** a 404, listed in `--unanswered FILE`.

To run a game against it as the patch's CI will (an offline account, no real one involved):
```
VERITY_CLI=/path/to/verity-cli-all.jar scripts/replay.sh published.jsonl
```

## Limits

- **Java 21 targets only:** the resolver needs Java 18+, so 1.20.1 (Java 17) can't be replayed unless Verity runs it on
  a newer Java.
- **Port 443:** Dawn's websocket only connects to 443, so the port must be free on 127.0.0.1.
