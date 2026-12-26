# minecraft-dawn-data

Test data for [Prometheus' Dawn patch](https://github.com/prometheusreengineering/minecraft-dawn), kept up to date by a
job that runs several times a day.

[![Record](https://img.shields.io/github/actions/workflow/status/prometheusreengineering/minecraft-dawn-data/record.yml?branch=main&style=for-the-badge&label=Record)](https://github.com/prometheusreengineering/minecraft-dawn-data/actions/workflows/record.yml)
[![Build](https://img.shields.io/github/actions/workflow/status/prometheusreengineering/minecraft-dawn-data/build.yml?branch=main&style=for-the-badge&label=Build)](https://github.com/prometheusreengineering/minecraft-dawn-data/actions/workflows/build.yml)
[![Discord](https://img.shields.io/discord/1197794960985043034?style=for-the-badge&label=Discord&color=rgb(88%2C%20101%2C%20242)%20)](https://discord.gg/BFDWmPfmXg)

- **[`cosmetics.json`](cosmetics.json)**: every cosmetic Dawn's catalog has ever listed, by id, as Dawn describes it.
  Each recording adds the new ones; one Dawn stops listing stays, so the patch can still offer it.
- **The `snapshot` branch**: a test fixture for the patch's CI. It holds:
  - `published.jsonl`: one recorded Dawn session with the test account, cut down to the wardrobe and stripped of the
    account's data;
  - `dawn-replay.jar`, which serves the recording as `api.dawn.gg` on loopback;
  - `replay-agent.jar`, a Java agent that sends the game's `api.dawn.gg` there and trusts the replay's certificate;
  - `manifest.json`: when it was recorded, the Dawn Loader build, the run.

  The patch's CI replays it to every Minecraft version and loader Dawn ships, on Linux and Windows, so its games run
  signed in to Dawn without an account or a secret. It is not a service for players.

## How it works

`record.yml` runs every 6 hours, on main only (GitHub runs it less often):

1. Build `dawn-replay` and `replay-agent`, and run their unit tests.
2. Start the recorder (`dawn-replay record`) on `127.0.0.1:443`. It passes everything through to the real `api.dawn.gg`
   and records it, without headers, login calls or tokens.
3. Start one game with [Verity](https://github.com/prometheusreengineering/verity): Fabric 1.21.11, plain Dawn (Dawn
   Loader standalone, no Prometheus patch) and `replay-agent`, signed in with the test account.
4. Once Dawn has its loadout, the recorder equips a cosmetic and puts the loadout back, since nobody uses the wardrobe
   in CI.
5. `dawn-replay sanitize` cuts the recording down to what can be published, and refuses one that still holds the
   account's data or that the replay couldn't use.
6. The recording, `dawn-replay.jar`, `replay-agent.jar` and `manifest.json` replace the single commit on `snapshot`.
7. New and changed catalog entries go into `cosmetics.json` on main.

If two runs in a row fail, the Alert job opens a "Recording is failing" issue (one at a time; a single failure is
usually a blip, like Maven Central rate-limiting the runner); the next successful run closes it. The issue lists the
usual causes.

**What the recording keeps:** what a replayed wardrobe needs: the profile, the catalog and Dawn Loader's manifest (the
same for every account), the owned and equipped cosmetics, the loadout change, and the websocket's welcome and wardrobe
events.

**What it drops or replaces:**
- Headers, login calls and tokens are never recorded.
- The account's id and names become a test user's (`PrometheusTest`).
- Friends, trades, bans and the websocket's other channels are emptied or dropped.
- Every other value is blanked, unless it's a number, an enum constant, a cosmetic id, a loadout slot or a channel.

[CONTRIBUTING.md](CONTRIBUTING.md) explains how Dawn is redirected and what each part does.

## The token

`VERITY_MSA_REFRESH_TOKEN` (from `verity account ci-token <name>`) lives only in the `verity-account` environment,
which is limited to deployment branch `main`, so the only code that runs next to the token is code merged to main:
- `build.yml` runs a pull request's code, with no secrets and no game.
- `record.yml` has no `pull_request` trigger, and the token reaches only its Verity step.

Verity never passes the refresh token itself to the game. The raw recording and the recorder's log never leave the
runner.

## Locally

```bash
mvn -B package
java -jar verity-cli.jar account login                   # once, with the account to record with
VERITY_CLI=/path/to/verity-cli.jar scripts/record.sh     # records recording.jsonl
java -jar dawn-replay/target/dawn-replay.jar sanitize --in recording.jsonl --out published.jsonl
VERITY_CLI=/path/to/verity-cli.jar scripts/replay.sh published.jsonl   # one game against it, no account
```

On Linux, port 443 needs `sudo sysctl -w net.ipv4.ip_unprivileged_port_start=443`. A raw `recording.jsonl` holds the
account's session: never commit or share it.

## Disclaimer

This project is intended for educational purposes only. We are not responsible for any damage caused by this project.

Prometheus is not affiliated with or endorsed by Dawn, Feather or their developers. Dawn and its cosmetics belong to
their owners. Using Prometheus may go against Dawn's terms of service: you use it at your own risk, including to your
Dawn account.

## License

AGPL-3.0-or-later © Prometheus Reengineering
