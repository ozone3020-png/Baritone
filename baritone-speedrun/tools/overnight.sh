#!/usr/bin/env bash
# Zero-Claude overnight data run: alternates a 16-run C2 batch and an 8-run C3 batch on the 4 frozen seeds with 4 workers,
# appending one summary per batch to <instance>/minecraft/speedrun-logs/overnight.log. Uses no Claude tokens.
#   setsid nohup tools/overnight.sh 8 > /dev/null 2>&1 &     # 8 hours (default)
#   touch <instance>/minecraft/speedrun-logs/overnight.stop   # stop after the current batch
set -u
cd "$(dirname "$0")/.."
HOURS="${1:-8}"
INSTANCE="${INSTANCE:-26.3(1)}"
LOGS="$HOME/.local/share/PrismLauncher/instances/$INSTANCE/minecraft/speedrun-logs"
OLOG="$LOGS/overnight.log"
mkdir -p "$LOGS"; rm -f "$LOGS/overnight.stop"
END=$(( $(date +%s) + HOURS * 3600 ))
SEEDS=$(python3 -c "import json;print(json.dumps((json.load(open('$LOGS/seeds.json'))*4)[:16]))")
n=0
while [ "$(date +%s)" -lt "$END" ] && [ ! -f "$LOGS/overnight.stop" ]; do
	n=$((n + 1))
	if [ $((n % 3)) -eq 0 ]; then stage=PORTAL; runs=8; maxs=600; else stage=SMELT; runs=16; maxs=180; fi
	echo "$(date '+%F %T') batch $n: STOP_AFTER=$stage runs=$runs" >> "$OLOG"
	S=$(python3 -c "import json,sys;print(json.dumps(json.loads('$SEEDS')[:$runs]))")
	STOP_AFTER=$stage RUNS_PER_BATCH=$runs MAX_RUN_SEC=$maxs WORKERS=4 SEEDS_JSON="$S" tools/grind.sh 1 > /dev/null 2>&1
	python3 tools/autotune.py --stage "$([ $stage = PORTAL ] && echo C3 || echo C2)" --status >> "$OLOG" 2>&1
	sleep 20
done
echo "$(date '+%F %T') overnight run finished after $n batches" >> "$OLOG"
