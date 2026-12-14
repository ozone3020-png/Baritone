#!/usr/bin/env bash
# Score N random seeds for the 26.3 route (no runs): tools/scout.sh 50
# Results: <instance>/minecraft/speedrun-logs/seed-scout-v2.csv and seed-scout-top.md (best 15).
# Waits for any open game to close first; the game quits itself when done. Scouted worlds are deleted.
set -u
N="${1:-30}"
INSTANCE="${INSTANCE:-26.3(1)}"
MC="$HOME/.local/share/PrismLauncher/instances/$INSTANCE/minecraft"
while pgrep -f "instances/$INSTANCE/natives" > /dev/null; do sleep 15; done
printf '{"runs": 0, "scout": %d, "quitWhenDone": true}\n' "$N" > "$MC/speedrun-autotest.json"
setsid prismlauncher --launch "$INSTANCE" > /dev/null 2>&1 < /dev/null &
echo "scouting $N seeds; watch $MC/speedrun-logs/autotest.log"
