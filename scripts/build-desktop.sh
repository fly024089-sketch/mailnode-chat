#!/usr/bin/env bash
# Build the desktop jar (Windows + Linux, same file). Requires JDK 8+ to run,
# JDK 17 recommended to build. Output: dist/mailnode.jar
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$ROOT/dist/mailnode.jar}"
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVAC="$JAVA_HOME/bin/javac"; JAR="$JAVA_HOME/bin/jar"
else
  JAVAC="$(command -v javac)"; JAR="$(command -v jar)"
fi
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/classes" "$(dirname "$OUT")"
find "$ROOT/core" "$ROOT/desktop" -name '*.java' > "$WORK/sources.txt"
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -d "$WORK/classes" @"$WORK/sources.txt" 2>/dev/null \
  || "$JAVAC" -encoding UTF-8 -d "$WORK/classes" @"$WORK/sources.txt"
cat > "$WORK/manifest.mf" <<'MF'
Main-Class: com.hhhj.mailnode.desktop.Main
Implementation-Title: MailNode
Implementation-Version: 1.1
MF
"$JAR" cfm "$OUT" "$WORK/manifest.mf" -C "$WORK/classes" .
ls -lh "$OUT"
echo "JAR_OK $OUT"
