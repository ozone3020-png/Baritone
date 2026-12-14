#!/usr/bin/env bash
# Create N parallel worker Prism instances (26.3-w1..wN) cloned from $INSTANCE, each with its own Prism data dir
# (a second `prismlauncher` otherwise forwards the launch to the already-running one).
#   tools/setup-workers.sh 3        # then: echo 3 > <main>/minecraft/speedrun-logs/workers   (or WORKERS=3 env)
set -eu
N="${1:-3}"
INSTANCE="${INSTANCE:-26.3(1)}"
P="$HOME/.local/share/PrismLauncher"
SRC="$P/instances/$INSTANCE"
for i in $(seq 1 "$N"); do
	W="26.3-w$i"; D="$P/instances/$W"; DD="$HOME/.local/share/PrismLauncher-w$i"
	if [ ! -d "$D" ]; then
		mkdir -p "$D/minecraft"
		cp "$SRC/instance.cfg" "$SRC/mmc-pack.json" "$D/"
		sed -i "s/^name=.*/name=$W/; s/^uuid=.*/uuid=$(printf '%032x' $((0x5c0a7000 + i)))/" "$D/instance.cfg"
		for x in mods config baritone coremods options.txt; do [ -e "$SRC/minecraft/$x" ] && cp -r "$SRC/minecraft/$x" "$D/minecraft/"; done
	fi
	sed -i 's/^maxFps:.*/maxFps:30/; s/^pauseOnLostFocus:.*/pauseOnLostFocus:false/' "$D/minecraft/options.txt"
	mkdir -p "$DD/instances"
	for x in accounts.json assets java libraries meta prismlauncher.cfg; do ln -sfn "$P/$x" "$DD/$x"; done
	ln -sfn "$D" "$DD/instances/$W"
	echo "worker $W ready"
done
