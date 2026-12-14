#!/usr/bin/env bash
# Install the newest build into the Prism test instance (+ any parallel workers), removing older speedrun jars (two copies = crash).
set -eu
INSTANCE="${INSTANCE:-26.3(1)}"
P="$HOME/.local/share/PrismLauncher/instances"
cd "$(dirname "$0")/.."
JAR=$(ls -t build/libs/baritone-speedrun-*.jar | grep -v -- '-sources' | head -1)
for d in "$P/$INSTANCE" "$P"/26.3-w*; do
	[ -d "$d/minecraft/mods" ] || continue
	rm -f "$d"/minecraft/mods/baritone-speedrun-*.jar
	cp "$JAR" "$d/minecraft/mods/"
done
echo "installed $(basename "$JAR")"
