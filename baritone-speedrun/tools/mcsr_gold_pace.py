#!/usr/bin/env python3
"""Build reference split paces from MCSR Ranked (https://api.mcsrranked.com).

Collects completed ranked matches whose winner is in an Elo band (default Gold: 900-1199), reads the
winner's advancement timeline, and writes median / 25th-percentile split times to a JSON file the mod
bundles (src/main/resources/mcsr_paces.json). Re-run any time to refresh:

    python3 tools/mcsr_gold_pace.py --matches 150
"""
import argparse
import json
import statistics
import time
import urllib.request

API = "https://api.mcsrranked.com"

# MCSR Ranked timeline event -> the mod's split name. MCSR Ranked is 1.16.1 RSG; the events are the
# advancements a runner triggers, so they line up with the same route points the bot passes.
SPLITS = {
    "story.mine_stone": "stone_tools",
    "story.smelt_iron": "iron",
    "story.lava_bucket": "bucket",
    "story.enter_the_nether": "nether_enter",
    "nether.find_bastion": "bastion",
    "nether.find_fortress": "fortress",
    "nether.obtain_blaze_rod": "first_rod",
    "projectelo.timeline.blind_travel": "overworld_return",
    "story.follow_ender_eye": "stronghold",
    "story.enter_the_end": "end_enter",
    "projectelo.timeline.dragon_death": "dragon",
}

RANKS = {"coal": (0, 599), "iron": (600, 899), "gold": (900, 1199), "emerald": (1200, 1499),
         "diamond": (1500, 1999), "netherite": (2000, 9999)}


def get(path):
    req = urllib.request.Request(API + path, headers={"User-Agent": "baritone-speedrun-pace/0.2"})
    for attempt in range(4):
        try:
            with urllib.request.urlopen(req, timeout=20) as r:
                body = json.load(r)
            if body.get("status") == "success":
                return body["data"]
        except Exception as e:  # rate limit / network: back off
            print("  retry", path, e)
        time.sleep(2 + attempt * 3)
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--rank", default="gold", choices=RANKS)
    ap.add_argument("--matches", type=int, default=150, help="completed matches to sample")
    ap.add_argument("--out", default="src/main/resources/mcsr_paces.json")
    a = ap.parse_args()
    lo, hi = RANKS[a.rank]

    samples = {s: [] for s in list(SPLITS.values()) + ["credits"]}
    seen, used, before = 0, 0, None
    while used < a.matches and seen < 6000:
        page = get("/matches?type=2&count=100" + (f"&before={before}" if before else ""))
        if not page:
            break
        for m in page:
            seen += 1
            before = m["id"]
            res = m.get("result") or {}
            win = res.get("uuid")
            if m.get("forfeited") or not win or not res.get("time"):
                continue
            elo = next((p.get("eloRate") for p in m["players"] if p["uuid"] == win), None)
            if elo is None or not lo <= elo <= hi:
                continue
            d = get(f"/matches/{m['id']}")
            if not d:
                continue
            first = {}
            for t in d.get("timelines", []):
                if t["uuid"] == win and t["type"] in SPLITS:
                    name = SPLITS[t["type"]]
                    first[name] = min(first.get(name, 10 ** 9), t["time"])
            for name, ms in first.items():
                samples[name].append(ms / 1000)
            samples["credits"].append(res["time"] / 1000)
            used += 1
            if used % 25 == 0:
                print(f"{used} {a.rank} matches")
            if used >= a.matches:
                break
            time.sleep(0.25)

    def q(v, p):
        v = sorted(v)
        return v[min(len(v) - 1, int(p * (len(v) - 1)))]

    order = ["stone_tools", "iron", "bucket", "nether_enter", "bastion", "fortress", "first_rod",
             "overworld_return", "stronghold", "end_enter", "dragon", "credits"]
    median = {s: round(statistics.median(samples[s])) for s in order if samples[s]}
    fast = {s: round(q(samples[s], 0.25)) for s in order if samples[s]}
    out = {
        "source": "MCSR Ranked API, ranked matches (type 2), winner's timeline",
        "rank": a.rank, "elo": [lo, hi], "matches": used, "scanned": seen,
        "fetched": time.strftime("%Y-%m-%d"),
        "samples": {s: len(samples[s]) for s in order},
        "paces": {f"mcsr_{a.rank}": median, f"mcsr_{a.rank}_fast": fast},
    }
    with open(a.out, "w") as f:
        json.dump(out, f, indent=2)
    print(json.dumps(out, indent=2))


if __name__ == "__main__":
    main()
