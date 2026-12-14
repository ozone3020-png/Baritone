#!/usr/bin/env bash
# Delete old bot test worlds (sr-autotest-*), keeping the newest N (default 6, like grind.sh). Never touches other saves.
KEEP="${1:-6}"
MC="$HOME/.local/share/PrismLauncher/instances/${INSTANCE:-26.3(1)}/minecraft"
ls -dt "$MC"/saves/sr-autotest-* 2>/dev/null | tail -n +$((KEEP + 1)) | while read -r w; do rm -rf -- "$w"; done
du -sh "$MC/saves" | cut -f1
