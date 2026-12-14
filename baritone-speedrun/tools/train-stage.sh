#!/usr/bin/env bash
# Fresh-context outer trainer: Minecraft batches + gate checks run with ZERO tokens; Claude (fresh `claude -p` each
# iteration, only the compact table) is invoked only to make one focused fix after a failed gate.
#
#   tools/train-stage.sh [C1..C5] [--dry-run]     # starts at the given stage (default C1), advances on pass
#
# Fallback chain on Claude usage limits: git checkpoint -> local Ollama (2 attempts) -> tools/autotune.py until quota resets.
set -u
cd "$(dirname "$0")/.."
ROOT="$PWD"
INSTANCE="${INSTANCE:-26.3(1)}"
MC="$HOME/.local/share/PrismLauncher/instances/$INSTANCE/minecraft"
LOGS="$MC/speedrun-logs"
STATE="$LOGS/trainer"
TLOG="$LOGS/train-stage.log"
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/share/PrismLauncher/java/java-runtime-epsilon}"
STAGES=(C1 C2 C3 C4 C5)
SEEDS='["8675650915133958035", "7464614912642985289", "8503531425315490187", "-6415092187108449221", "8675650915133958035", "7464614912642985289"]'
LIMIT_RE='hit your|usage_limit_reached|usage limit|rate_limit_error|limit reached|5-hour|weekly limit'
MAX_CLAUDE_FIXES=${MAX_CLAUDE_FIXES:-2}   # Claude fixes per stage before stopping for a human
GOLD_FACTOR=${GOLD_FACTOR:-1.5}   # a run is cut off at target x this (1.5 -> 180s for C2)
LIMIT_COOLDOWN=1800   # seconds before trying Claude again after a limit

START="C1"; DRY=0
for a in "$@"; do case "$a" in --dry-run) DRY=1 ;; C[1-5]) START="$a" ;; esac; done
mkdir -p "$STATE" "$LOGS"
log() { echo "$(date '+%F %T') $*" | tee -a "$TLOG"; }
notify() { command -v notify-send >/dev/null && notify-send "Baritone Trainer" "$1"; log "NOTIFY: $1"; }
status() { python3 tools/autotune.py --stage "$1" --status; }
jget() { python3 -c 'import json,sys; d=json.loads(sys.argv[1]); v=d.get(sys.argv[2]); print("" if v is None else v)' "$1" "$2"; }
sget() { [ -f "$STATE/$1.$2" ] && cat "$STATE/$1.$2" || echo "${3:-0}"; }   # per-stage state
sset() { echo "$3" > "$STATE/$1.$2"; }
runs_count() { ls "$LOGS"/run-*.log 2>/dev/null | wc -l; }

stage_maxsec() { case "$1" in C1) echo 300;; C2) echo 480;; C3) echo 900;; C4) echo 1200;; *) echo 1500;; esac; }

run_batch() { # $1 stage, $2 stopAfter
	ollama stop qwen3.5-9b-64k 2>/dev/null || true
	# A run that is still going past the stage's Gold target (+grace) is already failing the gate: end it, don't wait.
	local tgt; tgt=$(jget "$(status "$1")" target)
	local cap; cap=$(python3 -c "print(int(float('${tgt:-0}') * $GOLD_FACTOR) if '${tgt:-0}' not in ('','0') else $(stage_maxsec "$1"))")
	STOP_AFTER="$2" RUNS_PER_BATCH=6 MAX_RUN_SEC="$cap" SEEDS_JSON="$SEEDS" tools/grind.sh 1 >/dev/null 2>&1
}

mark_passed() { # $1 stage, $2 status json, $3 next stage or ""
	python3 - "$1" "$(jget "$2" reached)" "$(jget "$2" atGold)" "$(jget "$2" median)" "$3" <<'EOF'
import re, sys, datetime
st, reached, gold, med, nxt = sys.argv[1:6]
today = datetime.date.today().isoformat()
p = "docs/CURRICULUM.md"
t = open(p).read()
t = re.sub(rf"^(\| {st} \|.*\| )(running|locked)( \|)$", rf"\g<1>PASSED {today} ({gold}/6 at Gold, median {float(med):.1f}s)\3", t, flags=re.M)
if nxt:
    t = re.sub(rf"^(\| {nxt} \|.*\| )locked( \|)$", r"\g<1>running\2", t, flags=re.M)
open(p, "w").write(t)
open("docs/DECISIONS.md", "a").write(f"- Milestone ({today}): {st} passed Gold gate: {gold}/6 runs at or under target, median {float(med):.1f}s (train-stage.sh).\n")
EOF
}

tech_block() { # progressive NETHERITE_TECH.md injection
	if [ -f "$STATE/emerald_done" ]; then echo "Read docs/NETHERITE_TECH.md Tier 1, 2 and 3 (Zero-Cycle & micro compression) and apply as relevant."
	elif [ -f "$STATE/gold_done" ]; then echo "C1-C5 passed Gold: read docs/NETHERITE_TECH.md Tier 1 and Tier 2 (Stronghold/End, Emerald/Diamond optimisation) and apply as relevant."
	else echo "Gold phase: if you edit Movement.java, bastion routing or pathing settings, apply ONLY Tier 1 of docs/NETHERITE_TECH.md (continuous movement, no path cancels/idle ticks). Ignore Tiers 2-3."; fi
}

build_prompt() { # $1 stage, $2 status json, $3 diagnose(0/1)
	local diag=""
	[ "$3" = 1 ] && diag="This stage has failed 2 fix iterations in a row without improving: FIRST invoke the diagnosing-bugs skill and find the root cause from the logs before editing any Java."
	cat <<EOF
Baritone 26.3 speedrun trainer, stage $1 (stopAfter $(jget "$2" stopAfter), Gold target $(jget "$2" target)s, gate: >=5/6 runs at or under target). Gate FAILED.
Make ONE focused fix for the dominant failure below, then build and install, then exit. Do not launch Minecraft or run batches.
Read docs/MC26_3_API_CHEATSHEET.md before editing Java (do not javap jars) and follow docs/STRATEGIES.md (canonical strategy). Keep movement continuous (no needless path cancels / idle ticks).
$(tech_block)
$diag
Build: JAVA_HOME=$JAVA_HOME ./gradlew assemble --offline && tools/install.sh
Status: $2
Table (tools/curriculum.py 6):
$(python3 tools/curriculum.py 6 2>&1 | head -40)
Recent run endings:
$(grep -E "ended" "$LOGS/autotest.log" 2>/dev/null | tail -6 | cut -c1-240)
EOF
}

is_limit() { # $1 = claude json output file
	python3 - "$1" "$LIMIT_RE" <<'EOF'
import json, re, sys
raw = open(sys.argv[1], errors="replace").read()
try:
    d = json.loads(raw)
    if isinstance(d, list): d = d[-1] if d else {}
except Exception:
    d = {}
text = (str(d.get("result", "")) + " " + str(d.get("subtype", "")) + " " + raw[-2000:]).lower()
hit = re.search(sys.argv[2], text, re.I)
err = bool(d.get("is_error")) and d.get("subtype") not in ("error_max_turns", "error_during_execution")
sys.exit(0 if (hit or err) else 1)
EOF
}

claude_fix() { # $1 prompt -> 0 ok, 2 limit, 1 other failure
	local out="$STATE/claude-out.json"
	claude -p "$1" --model sonnet --permission-mode auto --max-turns 14 --output-format json > "$out" 2>"$STATE/claude-err.txt"
	local rc=$?
	if is_limit "$out" || grep -qiE "$LIMIT_RE" "$STATE/claude-err.txt"; then return 2; fi
	[ $rc -eq 0 ] && return 0 || return 1
}

ollama_fix() { # $1 prompt
	(
		export ANTHROPIC_BASE_URL=http://localhost:11434 ANTHROPIC_AUTH_TOKEN=ollama ANTHROPIC_API_KEY=""
		export ANTHROPIC_DEFAULT_HAIKU_MODEL=qwen3.5-9b-64k ANTHROPIC_DEFAULT_SONNET_MODEL=qwen3.5-9b-64k ANTHROPIC_DEFAULT_OPUS_MODEL=qwen3.5-9b-64k
		export CLAUDE_CODE_MAX_CONTEXT_TOKENS=65536 CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS=1 DISABLE_TELEMETRY=1
		claude -p "$1" --model qwen3.5-9b-64k --permission-mode acceptEdits \
			--allowedTools "Bash(./gradlew *),Bash(python3 *),Bash(git *)" --max-turns 12 > "$STATE/ollama-out.json" 2>&1
	)
}

checkpoint() { git add -A && git commit -qm "trainer checkpoint: $1

Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>" || true; }
rebuild() { ./gradlew assemble --offline -q >"$STATE/build.log" 2>&1 && tools/install.sh >/dev/null; }

revert_to_autotune() { # $1 stage
	log "reverting working tree (git checkout -- .) and rebuilding"
	git checkout -- . ; rebuild || log "WARNING: rebuild after revert failed, see $STATE/build.log"
	sset "$1" mode autotune
}

# ---------------------------------------------------------------------------------------------------------------
started=0
for i in "${!STAGES[@]}"; do
	S="${STAGES[$i]}"; NEXT="${STAGES[$((i + 1))]:-}"
	[ "$S" = "$START" ] && started=1
	[ "$started" = 1 ] || continue
	log "=== stage $S ==="
	sset "$S" tune_rounds 0; sset "$S" claude_fixes 0; sset "$S" claude_pending 0; sset "$S" best_reached 0; sset "$S" best_median 999999; sset "$S" no_improve 0; sset "$S" crashes 0; sset "$S" attempted 0
	STOP=$(jget "$(status "$S")" stopAfter)
	while :; do
		if [ "$DRY" = 1 ]; then
			ST=$(status "$S"); log "[dry-run] $S status: $ST"
			log "[dry-run] would: ollama stop; STOP_AFTER=$STOP grind.sh 1 (6 runs); gate>=5/6; else claude -p --model sonnet --permission-mode auto --max-turns 14 --output-format json"
			log "[dry-run] prompt preview:"; build_prompt "$S" "$ST" 0 | head -12 | sed 's/^/    /'
			log "[dry-run] ollama fallback: qwen3.5-9b-64k x2 -> gradlew build -> revert + autotune.py --stage $S --trials 6"
			python3 tools/autotune.py --stage "$S" --trials 2 --dry-run | sed 's/^/    /'
			break
		fi
		before=$(runs_count)
		run_batch "$S" "$STOP"
		if [ "$(runs_count)" -le "$before" ] || tail -3 "$LOGS/grind.log" | grep -q "never started"; then
			c=$(( $(sget "$S" crashes) + 1 )); sset "$S" crashes "$c"; log "launch crash/no runs ($c/2)"
			if [ "$c" -ge 2 ]; then notify "Stalled on $S — manual check needed"; exit 2; fi
			continue
		fi
		sset "$S" crashes 0
		ST=$(status "$S"); log "$S: $ST"
		if [ "$(jget "$ST" passed)" = True ]; then
			mark_passed "$S" "$ST" "$NEXT"; log "$S PASSED -> logged in docs/CURRICULUM.md + DECISIONS.md"
			checkpoint "$S passed"
			break
		fi
		# improvement vs best so far (only meaningful after a fix attempt)
		R=$(jget "$ST" reached); M=$(jget "$ST" median); M=${M:-999999}
		BR=$(sget "$S" best_reached); BM=$(sget "$S" best_median 999999)
		improved=$(python3 -c "print(int($R>$BR or ($R>=$BR and $M<$BM-0.5)))")
		if [ "$improved" = 1 ]; then sset "$S" best_reached "$R"; sset "$S" best_median "$M"; sset "$S" no_improve 0
		elif [ "$(sget "$S" attempted)" = 1 ]; then sset "$S" no_improve $(( $(sget "$S" no_improve) + 1 )); fi
		# Ollama patch regressed the batch -> revert, autotune until Claude is back
		if [ "$(sget "$S" ollama_pending)" = 1 ]; then
			sset "$S" ollama_pending 0
			if [ "$(python3 -c "print(int($R<$(sget "$S" pre_reached) or ($R==$(sget "$S" pre_reached) and $M>$(sget "$S" pre_median)+0.5)))")" = 1 ]; then
				log "Ollama patch regressed"; revert_to_autotune "$S"
			fi
		fi
		# A Claude fix is kept only if the batch after it is no worse; otherwise revert just that fix (tree was committed before it).
		if [ "$(sget "$S" claude_pending)" = 1 ]; then
			sset "$S" claude_pending 0
			if [ "$(python3 -c "print(int($R<=$(sget "$S" pre_reached)-2 or ($R>=$(sget "$S" pre_reached)-1 and $R<=$(sget "$S" pre_reached) and $M>$(sget "$S" pre_median)+15)))")" = 1 ]; then
				log "Claude fix regressed ($R reached, median $M vs $(sget "$S" pre_reached)/$(sget "$S" pre_median)): reverting it"
				git checkout -- . ; rebuild || log "WARNING: rebuild after revert failed, see $STATE/build.log"
			else checkpoint "accepted fix $S"; fi
		fi
		NI=$(sget "$S" no_improve)
		if [ "$NI" -ge 4 ]; then notify "Stalled on $S — manual check needed"; exit 2; fi
		DIAG=0; [ "$NI" -ge 2 ] && DIAG=1
		sset "$S" attempted 1
		sset "$S" pre_reached "$R"; sset "$S" pre_median "$M"

		now=$(date +%s); until_ts=$(sget "$S" limit_until 0)
		if [ "$now" -lt "$until_ts" ]; then
			log "Claude limited until $(date -d @"$until_ts" +%T): autotune"
			python3 tools/autotune.py --stage "$S" --trials 6; continue
		fi
		# Zero-token first: if every run reached the stage target is just speed -> config tuning (autotune), up to 2 rounds.
		if [ "$R" -ge $(( $(jget "$ST" runs) - 2 )) ] && [ "$(sget "$S" tune_rounds)" -lt 2 ]; then
			sset "$S" tune_rounds $(( $(sget "$S" tune_rounds) + 1 )); log "all runs reached: autotune round $(sget "$S" tune_rounds)/2 before Claude"
			python3 tools/autotune.py --stage "$S" --trials 3; continue
		fi
		if [ "$(sget "$S" claude_fixes)" -ge "$MAX_CLAUDE_FIXES" ]; then notify "$S: $MAX_CLAUDE_FIXES Claude fixes used on $S, manual check needed"; exit 2; fi
		sset "$S" claude_fixes $(( $(sget "$S" claude_fixes) + 1 ))
		checkpoint "pre-fix $S"
		sset "$S" claude_pending 1
		sset "$S" mode claude
		PROMPT=$(build_prompt "$S" "$ST" "$DIAG")
		claude_fix "$PROMPT"; rc=$?
		if [ $rc -eq 2 ]; then
			log "Claude usage limit hit"; checkpoint "pre-ollama $S"; sset "$S" limit_until $(( $(date +%s) + LIMIT_COOLDOWN ))
			ok=0
			for try in 1 2; do
				log "Ollama attempt $try"; ollama_fix "$PROMPT"; ollama stop qwen3.5-9b-64k 2>/dev/null || true
				if rebuild; then ok=1; break; else log "Ollama build failed"; git checkout -- .; fi
			done
			if [ $ok = 1 ]; then sset "$S" ollama_pending 1; log "Ollama patch built+installed; next batch will validate"
			else revert_to_autotune "$S"; python3 tools/autotune.py --stage "$S" --trials 6; fi
		elif [ $rc -ne 0 ]; then log "claude failed (rc=$rc): discarding its partial edits"; git checkout -- . ; sset "$S" claude_pending 0
		fi
	done
	[ "$DRY" = 1 ] && continue
done
if [ "$DRY" != 1 ]; then touch "$STATE/gold_done"; notify "C1-C5 all passed Gold — Tier 1+2 NETHERITE_TECH.md now injected"; fi
