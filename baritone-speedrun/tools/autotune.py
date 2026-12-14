#!/usr/bin/env python3
"""Zero-LLM offline optimizer: hill-climbs safe numeric knobs in config/baritone-speedrun.json for one curriculum stage.

  tools/autotune.py --stage C1 [--trials 10] [--dry-run]
  tools/autotune.py --stage C1 --status     # JSON gate status from the last 6 runs (used by train-stage.sh)

Per trial: back up config -> mutate 1-2 knobs inside SAFE bounds -> tools/grind.sh (one 6-run batch, stopAfter=stage)
-> tools/curriculum.py --json -> keep only if reached >= best and median improves, else restore the backup.
Baseline = the last 6 runs already in the logs. Every trial is appended to speedrun-logs/autotune-results.csv.
Baritone movement settings are hard-coded in Movement.applySettings (not in the config), so only config knobs are tuned;
movement tuning goes through sprintJumpLookahead / sprintJump."""
import argparse, csv, datetime, json, os, random, shutil, statistics, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
INSTANCE = os.environ.get("INSTANCE", "26.3(1)")
MC = os.path.expanduser(f"~/.local/share/PrismLauncher/instances/{INSTANCE}/minecraft")
CFG = os.path.join(MC, "config", "baritone-speedrun.json")
LOGS = os.path.join(MC, "speedrun-logs")
CSV = os.path.join(LOGS, "autotune-results.csv")
SEEDS = ["7162986239621896949", "5502007628406844707"]
N_RUNS = 6
PASS_RUNS = 5  # gate: >= 5 of 6 runs at or under the Gold target

# stage -> (stopAfter, run-log stage key, Gold target seconds (None = MCSR gold split), max run sec)
STAGES = {
    "C1": ("STONE_TOOLS", "STONE_TOOLS", 48, 300),    # MCSR gold stone_tools 0:48
    "C2": ("SMELT", "IRON", 120, 480),                # derived: iron in hand by 2:00
    "C3": ("LAVA", "LAVA", 155, 900),                 # bucket 2:35
    "C4": ("PORTAL", "PORTAL", 173, 1200),            # nether_enter 2:53
    "C5": ("BASTION", "BASTION", 228, 1500),          # bastion 3:48
}
# knob -> (min, max, step, type); cumulative per stage
K = lambda lo, hi, st, t=int: (lo, hi, st, t)
KNOBS = {
    "C1": {"targetLogs": K(4, 10, 1), "cobbleForTools": K(7, 10, 1), "sprintJumpLookahead": K(1, 6, 1),
           "eatBelowHunger": K(10, 18, 1, float)},
    "C2": {"lootBudgetSec": K(30, 240, 15), "lootRadiusChunks": K(4, 12, 1), "lootMaxWaterDepth": K(2, 12, 1),
           "targetIron": K(7, 10, 1)},
    "C3": {"minLavaSources": K(10, 16, 1), "lavaMaxDepth": K(15, 45, 5),
           "lavaSurfaceOnlySec": K(20, 120, 10), "lavaRadius": K(6, 14, 1), "lavaDeepAfterSec": K(60, 180, 15)},
    "C4": {"targetBeds": K(3, 7, 1), "bedBudgetSec": K(20, 90, 10), "targetThrowaway": K(32, 64, 8)},
    "C5": {"bastionBudgetSec": K(120, 300, 20), "bastionSearchSec": K(30, 120, 10), "fleeHealth": K(4, 9, 1, float)},
}


def knobs_for(stage):
    out = {}
    for s in sorted(STAGES):
        out.update(KNOBS.get(s, {}))
        if s == stage:
            break
    return out


def stats(stage, n=N_RUNS):
    """Gate status from the last n run logs (via curriculum.py --json)."""
    stop, key, target, _ = STAGES[stage]
    r = subprocess.run([sys.executable, os.path.join(HERE, "curriculum.py"), str(n), "--json"], capture_output=True, text=True)
    if r.returncode != 0:
        raise SystemExit(f"curriculum.py failed: {r.stderr[-300:]}")
    d = json.loads(r.stdout)
    times = [run["done"][key] for run in d["runs"] if key in run["done"]]
    med = statistics.median(times) if times else None
    return {"stage": stage, "stopAfter": stop, "key": key, "target": target, "runs": d["n"], "reached": len(times),
            "atGold": sum(t <= target for t in times), "median": med,
            "passed": d["n"] >= N_RUNS and sum(t <= target for t in times) >= PASS_RUNS}


def better(new, best):
    if new["reached"] < best["reached"]:
        return False
    if new["median"] is None:
        return False
    return best["median"] is None or new["median"] < best["median"] - 0.05


def mutate(cfg, stage, rng):
    kn = knobs_for(stage)
    picks = rng.sample(sorted(kn), k=min(len(kn), rng.choice([1, 1, 2])))
    changes = {}
    for name in picks:
        lo, hi, step, typ = kn[name]
        cur = cfg.get(name, lo)
        opts = [v for v in (cur - step, cur + step) if lo <= v <= hi]
        if not opts:
            continue
        new = rng.choice(opts)
        changes[name] = (cur, typ(new))
    return changes


def run_batch(stage):
    stop, _, _, maxsec = STAGES[stage]
    env = dict(os.environ, STOP_AFTER=stop, RUNS_PER_BATCH=str(N_RUNS), MAX_RUN_SEC=str(maxsec),
               SEEDS_JSON=json.dumps([SEEDS[i % 2] for i in range(N_RUNS)]))
    subprocess.run(["ollama", "stop", "qwen3.5-9b-64k"], capture_output=True)
    return subprocess.run([os.path.join(HERE, "grind.sh"), "1"], env=env).returncode


def log_csv(row):
    os.makedirs(LOGS, exist_ok=True)
    new = not os.path.exists(CSV)
    with open(CSV, "a", newline="") as f:
        w = csv.writer(f)
        if new:
            w.writerow(["time", "stage", "trial", "changes", "reached", "atGold", "median", "best_median", "kept"])
        w.writerow(row)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--stage", required=True, choices=sorted(STAGES))
    ap.add_argument("--trials", type=int, default=10)
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--status", action="store_true")
    ap.add_argument("--seed", type=int, default=None)
    a = ap.parse_args()
    if a.status:
        print(json.dumps(stats(a.stage)))
        return
    rng = random.Random(a.seed)
    best = stats(a.stage)
    print(f"baseline {a.stage}: reached {best['reached']}/{best['runs']} atGold {best['atGold']} median {best['median']}")
    cfg = json.load(open(CFG))
    for t in range(1, a.trials + 1):
        changes = mutate(cfg, a.stage, rng)
        desc = ";".join(f"{k}:{o}->{n}" for k, (o, n) in changes.items()) or "none"
        if a.dry_run:
            print(f"[dry-run] trial {t}: {desc}  (would back up config, run grind.sh STOP_AFTER={STAGES[a.stage][0]}, "
                  f"keep iff reached>={best['reached']} and median<{best['median']})")
            continue
        if not changes:
            continue
        bak = CFG + ".autotune.bak"
        shutil.copy2(CFG, bak)
        new_cfg = dict(cfg)
        new_cfg.update({k: n for k, (_, n) in changes.items()})
        json.dump(new_cfg, open(CFG, "w"), indent=2)
        print(f"trial {t}/{a.trials}: {desc}")
        run_batch(a.stage)
        res = stats(a.stage)
        keep = better(res, best)
        if keep:
            best, cfg = res, new_cfg
        else:
            shutil.copy2(bak, CFG)
        os.remove(bak)
        log_csv([datetime.datetime.now().isoformat(timespec="seconds"), a.stage, t, desc, res["reached"], res["atGold"],
                 res["median"], best["median"], int(keep)])
        print(f"  reached {res['reached']}/{res['runs']} median {res['median']} -> {'KEPT' if keep else 'restored'}")
        if best["passed"]:
            print("gate passed, stopping"); break


if __name__ == "__main__":
    main()
