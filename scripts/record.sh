#!/usr/bin/env bash
# Records one Dawn session to recording.jsonl: dawn-replay record on 127.0.0.1:443, then one game from
# verity-record.json, signed in with the account Verity has (VERITY_MSA_REFRESH_TOKEN in CI).
#
#   VERITY_CLI=/path/to/verity-cli-all.jar scripts/record.sh
#
# The game shows its window, so you can use Dawn while it records; RECORD_DISPLAY=headless hides it (CI).
#
# Build first (mvn package). The recording is raw: it holds the account's session (never its headers or tokens), so it
# stays on this machine until the publishing filter exists.
set -euo pipefail
cd "$(dirname "$0")/.."

verity="${VERITY_CLI:?set VERITY_CLI to the verity-cli jar}"
standalone_url="https://cdn.dawn.gg/files/standalone/libraries/dawn-standalone.jar"

# Dawn's websocket only connects to port 443.
if [ "$(uname -s)" = Linux ] && [ "$(id -u)" != 0 ]; then
  start="$(sysctl -n net.ipv4.ip_unprivileged_port_start)"
  if [ "$start" -gt 443 ]; then
    echo "Port 443 needs: sudo sysctl -w net.ipv4.ip_unprivileged_port_start=443" >&2
    exit 1
  fi
fi

mkdir -p deps
if [ ! -f deps/dawn-standalone.jar ]; then
  curl -fsSL -o deps/dawn-standalone.jar "$standalone_url"
fi

rm -rf replay-ca
java -jar dawn-replay/target/dawn-replay.jar record --out recording.jsonl --ca replay-ca/ca.pem &
recorder=$!
trap 'kill "$recorder" 2>/dev/null || true; wait "$recorder" 2>/dev/null || true' EXIT

# ca.pem appears once the recorder listens.
for _ in $(seq 1 60); do
  [ -f replay-ca/ca.pem ] && break
  kill -0 "$recorder" 2>/dev/null || { echo "dawn-replay exited" >&2; exit 1; }
  sleep 0.5
done
[ -f replay-ca/ca.pem ] || { echo "dawn-replay didn't start" >&2; exit 1; }

ca="$(cd replay-ca && pwd)/ca.pem"
if command -v cygpath >/dev/null; then ca="$(cygpath -m "$ca")"; fi
sed "s|@REPLAY_CA@|$ca|" verity-record.json > record-profile.json
java -jar "$verity" run record-profile.json -r record-report --display "${RECORD_DISPLAY:-window}"
