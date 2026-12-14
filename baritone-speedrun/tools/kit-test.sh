#!/usr/bin/env bash
# Isolated kit test: run one autotest spec (JSON with startStage/commands/stopAfter) on N workers and print the key log lines.
# Old speedrun-logs are moved aside (never deleted).
# usage: tools/kit-test.sh spec.json [workers=1] [grep-pattern]
SPEC="$1"; N="${2:-1}"; PAT="${3:-obsidian|portal lit|transition|end |stuck|regress|failed|opening|loot|skip|pillar}"
P=$HOME/.local/share/PrismLauncher/instances
for i in $(seq 1 "$N"); do
  M=$P/26.3-w$i/minecraft
  [ -d "$M/speedrun-logs" ] && mv "$M/speedrun-logs" "$M/speedrun-logs.$(date +%s)"
  mkdir -p "$M/speedrun-logs"
  if [ -n "$SEEDS" ]; then # optional per-worker seeds: SEEDS="42 7 123 999"
    set -- $SEEDS; jq --arg s "${!i:-$1}" '.seed=$s' "$SPEC" > "$M/speedrun-autotest.json"
  else cp "$SPEC" "$M/speedrun-autotest.json"; fi
  (cd /tmp && setsid prismlauncher --dir "$HOME/.local/share/PrismLauncher-w$i" --launch "26.3-w$i" >/dev/null 2>&1 </dev/null &)
  sleep 15
done
for _ in $(seq 1 200); do
  sleep 3; fin=0
  for i in $(seq 1 "$N"); do grep -q "all [0-9]* run" "$P/26.3-w$i/minecraft/speedrun-logs/autotest.log" 2>/dev/null && fin=$((fin+1)); done
  [ "$fin" -ge "$N" ] && break
done
sleep 3
for i in $(seq 1 "$N"); do
  L=$P/26.3-w$i/minecraft/speedrun-logs
  # Result lines always live in autotest.log; per-run run-*.log files exist only for some runs (e.g. failures).
  echo "== w$i results (autotest.log)"; grep -E "ended:|all [0-9]+ run" "$L/autotest.log" 2>/dev/null | cut -c1-200
  for f in "$L"/run-*.log; do
    [ -e "$f" ] || { echo "== w$i (no run-*.log; run ended without one)"; continue; }
    echo "== w$i $(basename "$f")"; grep -E "$PAT" "$f" | cut -c1-200 | tail -60
  done
done
