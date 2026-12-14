#!/usr/bin/env bash
# Guide 26.3 §0.6 scenario tests for the phase rules (pure Java; Loom's test runtime needs online-only deps).
set -e
cd "$(dirname "$0")/.."
JAVA_BIN="${JAVA_HOME:-$HOME/.local/share/PrismLauncher/java/java-runtime-epsilon}/bin"
CP="libs-test/junit-4.13.2.jar:libs-test/hamcrest-core-1.3.jar"
OUT=build/rules-test
rm -rf "$OUT" && mkdir -p "$OUT"
"$JAVA_BIN/javac" -d "$OUT" -cp "$CP" src/main/java/baritonespeedrun/Stage.java src/main/java/baritonespeedrun/PhaseRules.java \
	src/test/java/baritonespeedrun/PhaseRulesTest.java
"$JAVA_BIN/java" -cp "$OUT:$CP" org.junit.runner.JUnitCore baritonespeedrun.PhaseRulesTest
