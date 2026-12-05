#!/usr/bin/env bash
# Plays a sanitized recording back to one game from verity-replay.json: dawn-replay serve on 127.0.0.1:443, an offline
# account and the replay's test token, as the Dawn patch's CI does. No account or token of anyone's is involved.
#
#   VERITY_CLI=/path/to/verity-cli-all.jar scripts/replay.sh [published.jsonl]
#
# Build first (mvn package). Make published.jsonl from a recording with
#   java -jar dawn-replay/target/dawn-replay.jar sanitize --in recording.jsonl --out published.jsonl
# The game shows its window; RECORD_DISPLAY=headless hides it. Requests the recording couldn't answer are listed in
# unanswered.txt.
set -euo pipefail
cd "$(dirname "$0")/.."

verity="${VERITY_CLI:?set VERITY_CLI to the verity-cli jar}"
recording="${1:-published.jsonl}"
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

rm -rf replay-ca replay-token.txt
java -jar dawn-replay/target/dawn-replay.jar serve --recording "$recording" --ca replay-ca/ca.pem \
  --token replay-token.txt --unanswered unanswered.txt &
replay=$!
trap 'kill "$replay" 2>/dev/null || true; wait "$replay" 2>/dev/null || true' EXIT

# ca.pem appears once the replay listens.
for _ in $(seq 1 60); do
  [ -f replay-ca/ca.pem ] && break
  kill -0 "$replay" 2>/dev/null || { echo "dawn-replay exited" >&2; exit 1; }
  sleep 0.5
done
[ -f replay-ca/ca.pem ] || { echo "dawn-replay didn't start" >&2; exit 1; }

ca="$(cd replay-ca && pwd)/ca.pem"
if command -v cygpath >/dev/null; then ca="$(cygpath -m "$ca")"; fi
token="$(cat replay-token.txt)"
sed -e "s|@REPLAY_CA@|$ca|" -e "s|@DAWN_ACCESS_TOKEN@|$token|" verity-replay.json > replay-profile.json
java -jar "$verity" run replay-profile.json -r replay-report --display "${RECORD_DISPLAY:-window}"
