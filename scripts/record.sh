#!/usr/bin/env bash
# Records one Dawn session to recording.jsonl: dawn-replay record on 127.0.0.1:443, then one game from
# verity-record.json, signed in with the account Verity has (VERITY_MSA_REFRESH_TOKEN in CI).
#
#   VERITY_CLI=/path/to/verity-cli-all.jar scripts/record.sh
#
# The game shows its window, so you can use Dawn while it records; RECORD_DISPLAY=headless hides it.
# RECORD_EXERCISE and RECORD_SMOKE_SEC are scripts/start-recorder.sh's.
#
# Build first (mvn package). The recording is raw: it holds the account's session (never its headers or tokens), so it
# stays on this machine; dawn-replay sanitize makes the published form.
set -euo pipefail
cd "$(dirname "$0")/.."

verity="${VERITY_CLI:?set VERITY_CLI to the verity-cli jar}"

scripts/start-recorder.sh
trap 'scripts/stop-recorder.sh' EXIT
java -jar "$verity" run record-profile.json -r record-report --display "${RECORD_DISPLAY:-window}"
