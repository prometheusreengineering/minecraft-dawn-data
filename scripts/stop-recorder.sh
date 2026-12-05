#!/usr/bin/env bash
# Stops the recorder scripts/start-recorder.sh started, and waits until it has closed recording.jsonl.
set -euo pipefail
cd "$(dirname "$0")/.."

[ -f recorder.pid ] || exit 0
pid="$(cat recorder.pid)"
kill "$pid" 2>/dev/null || true
for _ in $(seq 1 40); do
  kill -0 "$pid" 2>/dev/null || break
  sleep 0.25
done
rm -f recorder.pid
