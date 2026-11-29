#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_DIR="$ROOT/out"
LIB_JAR="$ROOT/lib/circus-arena.jar"

mkdir -p "$OUT_DIR"

SRC_FILES=()
while IFS= read -r -d '' f; do
  SRC_FILES+=("$f")
done < <(find "$ROOT" -maxdepth 1 -name "*.java" -print0)

if [ -d "$ROOT/src" ]; then
  while IFS= read -r -d '' f; do
    SRC_FILES+=("$f")
  done < <(find "$ROOT/src" -name "*.java" -print0)
fi

echo "Compiling ${#SRC_FILES[@]} Java file(s) against lib/circus-arena.jar..."
javac --release 26 -encoding UTF-8 -cp "$LIB_JAR" -d "$OUT_DIR" "${SRC_FILES[@]}"
echo "Build succeeded -> $OUT_DIR"
