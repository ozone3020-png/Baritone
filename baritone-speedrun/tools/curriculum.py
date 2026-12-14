#!/usr/bin/env python3
"""Curriculum gate report: for runs since a time (or the last N runs), how often each stage was finished and how
long the run took to get there, against the MCSR Gold split. Usage: tools/curriculum.py [N_RUNS] [--build B]"""
import glob, json, os, re, statistics, sys

MC = os.path.expanduser("~/.local/share/PrismLauncher/instances/26.3(1)/minecraft")
LOGS = os.path.join(MC, "speedrun-logs")
paces = json.load(open(os.path.join(os.path.dirname(__file__), "..", "src/main/resources/mcsr_paces.json")))["paces"]
gold = paces["mcsr_gold"]
SPLIT_OF = {"STONE_TOOLS": "stone_tools", "LAVA": "bucket", "PORTAL": "nether_enter", "BASTION": "bastion",
            "FORTRESS": "fortress", "BLAZE_RODS": "rods", "PEARLS": "pearls", "STRONGHOLD": "stronghold",
            "FILL_PORTAL": "end_enter", "DRAGON": "dragon", "CREDITS": "credits"}
ORDER = ["WOOD", "WOOD_TOOLS", "STONE", "STONE_TOOLS", "IRON", "SMELT", "BUCKETS", "FLINT", "COBBLE", "WATER", "LAVA",
         "PORTAL", "NETHER_SCOUT", "BASTION", "PEARLS", "FORTRESS", "BLAZE_RODS"]

n = int(sys.argv[1]) if len(sys.argv) > 1 and sys.argv[1].isdigit() else 6
build = sys.argv[sys.argv.index("--build") + 1] if "--build" in sys.argv else None
files = sorted(glob.glob(os.path.join(LOGS, "run-*.log")))
runs = []
for f in reversed(files):
    text = open(f, errors="replace").read()
    if build and build not in text:  # build is in runs.csv; logs carry it only via the jar name if at all
        pass
    done = {}
    for m in re.finditer(r"^(\d+):(\d+):(\d+\.\d)\s+done\s+(\w+) in", text, re.M):
        t = int(m.group(1)) * 3600 + int(m.group(2)) * 60 + float(m.group(3))
        done.setdefault(m.group(4), t)  # first completion
    end = re.search(r"end\s+(\w+) at (\w+) after [\d:.]+: (.*?) \|", text)
    runs.append((os.path.basename(f), done, end.groups() if end else ("?", "?", "")))
    if len(runs) >= n:
        break
runs.reverse()
if "--json" in sys.argv:  # machine-readable for autotune.py / train-stage.sh
    print(json.dumps({"n": len(runs), "gold": gold, "runs": [{"name": nm, "done": d, "end": list(e[:2])} for nm, d, e in runs]}))
    sys.exit(0)
print(f"{len(runs)} runs")
for name, done, end in runs:
    print(f"  {name}: {end[0]} at {end[1]} ({end[2][:60]})")
print(f"{'stage':14} {'reached':>8} {'median':>8} {'best':>7} {'gold':>6}")
for st in ORDER:
    ts = [d[st] for _, d, _ in runs if st in d]
    if not ts and st not in [e[1] for _, _, e in runs]:
        continue
    split = SPLIT_OF.get(st)
    g = gold.get(split) if split else None
    med = statistics.median(ts) if ts else None
    fmt = lambda s: "-" if s is None else f"{int(s // 60)}:{s % 60:04.1f}"
    flag = "" if g is None or med is None else ("  GOLD" if med <= g else f"  +{med - g:.0f}s")
    print(f"{st:14} {len(ts)}/{len(runs):<6} {fmt(med):>8} {fmt(min(ts) if ts else None):>7} {fmt(g):>6}{flag}")
