#!/bin/bash
# Fetches Telegram for iOS at the pinned commit (ios/UPSTREAM) into $1 and applies TransGram's changes.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$1"
URL=$(sed -n 1p "$HERE/UPSTREAM"); REV=$(sed -n 2p "$HERE/UPSTREAM")
mkdir -p "$DEST"; cd "$DEST"
git init -q
git remote add origin "$URL"
git fetch -q --depth 1 origin "$REV"
git checkout -q FETCH_HEAD
git submodule update --init --recursive --depth 1 --jobs 8
if [ -d "$HERE/files" ]; then cp -R "$HERE/files/." .; fi
for p in "$HERE"/patches/*.patch; do
  [ -e "$p" ] || continue
  echo "Applying $(basename "$p")"
  git apply --whitespace=nowarn "$p"
done
