#!/usr/bin/env bash
# Unattended data gathering: runs the speedrun bot in batches through Prism's autotest, forever (or N batches),
# alternating the practice seed and random seeds. Needs no Claude: every run is logged and calibrated in-game.
#
#   tools/grind.sh                 # run until stopped
#   tools/grind.sh 10              # 10 batches
#   touch <instance>/minecraft/speedrun-logs/grind.stop   # stop after the current batch
#
# Start detached:   setsid nohup tools/grind.sh > /dev/null 2>&1 &
set -u

INSTANCE="${INSTANCE:-26.3(1)}"
MC="$HOME/.local/share/PrismLauncher/instances/$INSTANCE/minecraft"
LOGS="$MC/speedrun-logs"
PRACTICE_SEED="${PRACTICE_SEED:-6300718562797182764}"
# USE_SCOUTED=1: practice on the best seed from tools/scout.sh (seed-scout-top.md) instead.
TOP="$HOME/.local/share/PrismLauncher/instances/${INSTANCE:-26.3(1)}/minecraft/speedrun-logs/seed-scout-top.md"
if [ "${USE_SCOUTED:-0}" = 1 ] && [ -f "$TOP" ]; then
	PRACTICE_SEED=$(grep -m1 -E '^\| -?[0-9]+ \|' "$TOP" | cut -d'|' -f2 | tr -d ' ')
fi
RUNS_PER_BATCH="${RUNS_PER_BATCH:-3}"
MAX_RUN_SEC="${MAX_RUN_SEC:-1200}"
KEEP_WORLDS="${KEEP_WORLDS:-6}"
STOP_AFTER="${STOP_AFTER:-}"   # curriculum: end each run once this stage is done (e.g. STONE_TOOLS)
SEEDS_JSON="${SEEDS_JSON:-}"   # optional JSON array of one seed per run, e.g. '["71..","55.."]'
[ -z "$SEEDS_JSON" ] && [ -f "$LOGS/seeds.json" ] && SEEDS_JSON=$(cat "$LOGS/seeds.json")   # override (scouted best seeds), re-read each invocation
BATCHES="${1:-0}"   # 0 = until stopped

mkdir -p "$LOGS"
GLOG="$LOGS/grind.log"
log() { echo "$(date '+%F %T') $*" >> "$GLOG"; }

game_pid() { ps -eo pid=,args= | grep -F "instances/$INSTANCE/natives" | grep -F "java" | awk '{print $1; exit}'; }

prune_worlds() {
	ls -dt "$MC"/saves/sr-autotest-* 2>/dev/null | tail -n +$((KEEP_WORLDS + 1)) | while read -r w; do rm -rf -- "$w"; done
}

# --- Parallel workers (WORKERS env, or number in $LOGS/workers; default 1 = single-instance behaviour) ----------------
workers() { local w="${WORKERS:-}"; [ -z "$w" ] && [ -f "$LOGS/workers" ] && w=$(cat "$LOGS/workers"); echo "${w:-1}"; }
wpid() { ps -eo pid=,args= | grep -F "instances/$1/natives" | grep -F "java" | awk '{print $1; exit}'; }

parallel_batch() { # $1 workers, $2 seed ("" = random)
	local W="$1" seed="$2" i k n base rem names=() inst wmc seeds_i
	for i in $(seq 1 "$W"); do
		inst="26.3-w$i"; wmc="$HOME/.local/share/PrismLauncher/instances/$inst/minecraft"
		[ -d "$wmc" ] || { log "worker $inst missing: run tools/setup-workers.sh $W"; return 1; }
		while [ -n "$(wpid "$inst")" ]; do sleep 30; done
		rm -rf "$wmc/speedrun-logs"; mkdir -p "$wmc/speedrun-logs" "$wmc/config"
		cp -f "$MC/config/baritone-speedrun.json" "$wmc/config/" 2>/dev/null || true
		ls -dt "$wmc"/saves/sr-autotest-* 2>/dev/null | while read -r w; do rm -rf -- "$w"; done
		base=$((RUNS_PER_BATCH / W)); rem=$((RUNS_PER_BATCH % W)); n=$base; [ "$i" -le "$rem" ] && n=$((base + 1))
		[ "$n" -gt 0 ] || continue
		extra=""
		[ -n "$STOP_AFTER" ] && extra="$extra, \"stopAfter\": \"$STOP_AFTER\""
		if [ -n "$SEEDS_JSON" ]; then # worker i takes seeds i-1, i-1+W, ...
			seeds_i=$(python3 -c 'import json,sys; s=json.loads(sys.argv[1]); w=int(sys.argv[2]); i=int(sys.argv[3]); print(json.dumps(s[i-1::w]))' "$SEEDS_JSON" "$W" "$i")
			extra="$extra, \"seeds\": $seeds_i"
		fi
		printf '{"runs": %d, "seed": "%s", "quitWhenDone": true, "maxRunSec": %d%s}\n' "$n" "$seed" "$MAX_RUN_SEC" "$extra" > "$wmc/speedrun-autotest.json"
		(cd /tmp && setsid prismlauncher --dir "$HOME/.local/share/PrismLauncher-w$i" --launch "$inst" > /dev/null 2>&1 < /dev/null &)
		names+=("$inst"); sleep 20   # stagger launches (CPU/disk spike)
	done
	[ "${#names[@]}" -gt 0 ] || return 1
	local started=0 limit waited=0
	for _ in $(seq 1 60); do
		started=0; for inst in "${names[@]}"; do [ -n "$(wpid "$inst")" ] && started=$((started + 1)); done
		[ "$started" -gt 0 ] && break; sleep 5
	done
	[ "$started" -gt 0 ] || { log "batch $batch: game never started, retrying in 2 min"; sleep 120; return 1; }
	limit=$(( ( (RUNS_PER_BATCH + W - 1) / W) * (MAX_RUN_SEC + 120) + 400 ))
	while [ "$waited" -lt "$limit" ]; do
		started=0; for inst in "${names[@]}"; do [ -n "$(wpid "$inst")" ] && started=$((started + 1)); done
		[ "$started" -eq 0 ] && break; sleep 20; waited=$((waited + 20))
	done
	for inst in "${names[@]}"; do
		if [ -n "$(wpid "$inst")" ]; then
			log "batch $batch: $inst over its ${limit}s limit, stopping"; kill -TERM "$(wpid "$inst")"; sleep 30; [ -n "$(wpid "$inst")" ] && kill -KILL "$(wpid "$inst")"
		fi
	done
	merge_workers "${names[@]}"
}

merge_workers() { # copy worker logs into the main speedrun-logs, append runs.csv rows + autotest/calibration logs
	local inst wl f
	for inst in "$@"; do
		wl="$HOME/.local/share/PrismLauncher/instances/$inst/minecraft/speedrun-logs"
		for f in "$wl"/run-*; do [ -e "$f" ] || continue
			if [ -e "$LOGS/$(basename "$f")" ]; then log "name clash $(basename "$f") from $inst, renamed"; mv "$f" "$LOGS/w-${inst#26.3-}-$(basename "$f")"; else mv "$f" "$LOGS/"; fi
		done
		if [ -f "$wl/runs.csv" ]; then
			if [ -f "$LOGS/runs.csv" ] && [ "$(head -1 "$wl/runs.csv")" = "$(head -1 "$LOGS/runs.csv")" ]; then tail -n +2 "$wl/runs.csv" >> "$LOGS/runs.csv"
			elif [ ! -f "$LOGS/runs.csv" ]; then cp "$wl/runs.csv" "$LOGS/runs.csv"
			else log "runs.csv header mismatch from $inst: kept as runs-$inst.csv"; mv "$wl/runs.csv" "$LOGS/runs-$inst.csv"; fi
		fi
		[ -f "$wl/autotest.log" ] && sed "s/^/[$inst] /" "$wl/autotest.log" >> "$LOGS/autotest.log"
		[ -f "$wl/calibration.log" ] && cat "$wl/calibration.log" >> "$LOGS/calibration.log"
		grep -E "ended|finished" "$wl/autotest.log" 2>/dev/null | sed "s/^/    [$inst] /" >> "$GLOG"
	done
}

rm -f "$LOGS/grind.stop"
log "grind start: batches=${BATCHES:-forever} runs/batch=$RUNS_PER_BATCH practice=$PRACTICE_SEED"
batch=0
while :; do
	[ -f "$LOGS/grind.stop" ] && { log "stop file found, exiting"; break; }
	[ "$BATCHES" -gt 0 ] && [ "$batch" -ge "$BATCHES" ] && { log "done $batch batches"; break; }
	batch=$((batch + 1))
	if [ $((batch % 2)) -eq 1 ]; then seed="$PRACTICE_SEED"; kind=practice; else seed=""; kind=random; fi
	W=$(workers)
	if [ "$W" -gt 1 ]; then
		log "batch $batch ($kind seed) starting on $W workers"
		parallel_batch "$W" "$seed" || true
		sleep 10; continue
	fi
	extra=""
	[ -n "$STOP_AFTER" ] && extra="$extra, \"stopAfter\": \"$STOP_AFTER\""
	[ -n "$SEEDS_JSON" ] && extra="$extra, \"seeds\": $SEEDS_JSON"
	printf '{"runs": %d, "seed": "%s", "quitWhenDone": true, "maxRunSec": %d%s}\n' "$RUNS_PER_BATCH" "$seed" "$MAX_RUN_SEC" "$extra" \
		> "$MC/speedrun-autotest.json"
	# Another game already open (you playing, or a stuck one): wait for it rather than fight over the instance.
	while [ -n "$(game_pid)" ]; do sleep 30; done
	log "batch $batch ($kind seed) starting"
	setsid prismlauncher --launch "$INSTANCE" > /dev/null 2>&1 < /dev/null &
	limit=$(( RUNS_PER_BATCH * (MAX_RUN_SEC + 120) + 300 ))
	waited=0
	# Prism can take a while to start the game (especially right after a shutdown): wait for it to appear.
	for _ in $(seq 1 60); do [ -n "$(game_pid)" ] && break; sleep 5; done
	if [ -z "$(game_pid)" ]; then log "batch $batch: game never started, retrying in 2 min"; sleep 120; continue; fi
	while [ -n "$(game_pid)" ] && [ "$waited" -lt "$limit" ]; do sleep 20; waited=$((waited + 20)); done
	if [ -n "$(game_pid)" ]; then
		log "batch $batch over its ${limit}s limit: stopping the game"
		kill -TERM "$(game_pid)"; sleep 30
		[ -n "$(game_pid)" ] && kill -KILL "$(game_pid)"
	fi
	tail -n "$((RUNS_PER_BATCH + 1))" "$LOGS/autotest.log" 2>/dev/null | grep -E "ended|finished" | sed 's/^/    /' >> "$GLOG"
	prune_worlds
	sleep 10
done
rm -f "$MC/speedrun-autotest.json"
log "grind stopped"
