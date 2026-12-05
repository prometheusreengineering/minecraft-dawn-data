# minecraft-dawn-data

Test data for [Prometheus' Dawn patch](https://github.com/prometheusreengineering/minecraft-dawn). The patch's CI checks
the signed-in wardrobe (owned, equipped, pinned cosmetics) by replaying a session that was recorded here with the test
account, so its pull requests need no account or secret. It is not a service for players.

**Status:** recording works. Serving a recording (replay mode), the publishing filter and the scheduled record job come
next, after a first recording shows what Dawn's websocket says.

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
published as is. The publishing filter will keep only an allowlist and replace the account's own data, as
minecraft-essential-data does.

To record locally, build with `mvn package`, then run:
```
VERITY_CLI=/path/to/verity-cli-all.jar scripts/record.sh
```
It downloads Dawn Loader standalone, starts the recorder and runs `verity-record.json` (plain Dawn on 1.21.11 with the
account Verity has). On Linux, port 443 needs `sudo sysctl -w net.ipv4.ip_unprivileged_port_start=443`.

## Limits

- **Java 21 targets only:** the resolver needs Java 18+, so 1.20.1 (Java 17) can't be replayed unless Verity runs it on
  a newer Java.
- **Port 443:** Dawn's websocket only connects to 443, so the port must be free on 127.0.0.1.
