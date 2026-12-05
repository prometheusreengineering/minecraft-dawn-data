#!/usr/bin/env bash
# Starts dawn-replay record on 127.0.0.1:443 in the background and writes record-profile.json, verity-record.json
# with the recorder's CA filled in. scripts/record.sh and the record workflow run it before the game.
#
#   RECORD_EXERCISE=SECONDS  have the recorder change the loadout this long after Dawn has it (for runs nobody uses
#                            the wardrobe in)
#   RECORD_SMOKE_SEC=SECONDS how long the game stays open (verity-record.json's smokeSec otherwise)
#
# The recorder's pid goes to recorder.pid and its log to recorder.log; scripts/stop-recorder.sh stops it. Both stay
# on this machine: the log names the paths Dawn asked for.
set -euo pipefail
cd "$(dirname "$0")/.."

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

args=(record --out recording.jsonl --ca replay-ca/ca.pem)
if [ -n "${RECORD_EXERCISE:-}" ]; then
  args+=(--exercise "$RECORD_EXERCISE")
fi

rm -rf replay-ca
nohup java -jar dawn-replay/target/dawn-replay.jar "${args[@]}" > recorder.log 2>&1 &
echo $! > recorder.pid

# ca.pem appears once the recorder listens.
for _ in $(seq 1 60); do
  [ -f replay-ca/ca.pem ] && break
  kill -0 "$(cat recorder.pid)" 2>/dev/null || { echo "dawn-replay exited; see recorder.log" >&2; exit 1; }
  sleep 0.5
done
[ -f replay-ca/ca.pem ] || { echo "dawn-replay didn't start; see recorder.log" >&2; exit 1; }

ca="$(cd replay-ca && pwd)/ca.pem"
if command -v cygpath >/dev/null; then ca="$(cygpath -m "$ca")"; fi
sed -e "s|@REPLAY_CA@|$ca|" verity-record.json > record-profile.json
if [ -n "${RECORD_SMOKE_SEC:-}" ]; then
  sed -i -E "s/\"smokeSec\": *[0-9]+/\"smokeSec\": $RECORD_SMOKE_SEC/" record-profile.json
fi
echo "dawn-replay is recording (pid $(cat recorder.pid)); the game's profile is record-profile.json"
