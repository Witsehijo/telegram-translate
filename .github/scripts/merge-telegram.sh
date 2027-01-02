#!/usr/bin/env bash
# Brings the newest Telegram for Android source (DrKLO/Telegram, master) into the current branch.
# .github/telegram-upstream holds the Telegram commit this branch is based on. Telegram's history isn't in this repo,
# so the merge gets that commit as its base by hand.
#   exit 0: nothing new ("up to date"), or merged into the working tree and staged, without a commit
#   exit 2: merged, but the files listed have conflict markers to solve
# After that: compile and run the "Stress test TransGram" workflow before building a release.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
FILE=.github/telegram-upstream
URL=https://github.com/DrKLO/Telegram
BASE=$(cut -d' ' -f1 $FILE)
NEW=$(git ls-remote $URL refs/heads/master | cut -f1)
[ -n "$NEW" ] || { echo "can't read $URL" >&2; exit 1; }
[ "$BASE" != "$NEW" ] || { echo "up to date: $(cat $FILE)"; exit 0; }
[ "${1:-}" != --check ] || { echo "new Telegram source: $NEW"; exit 0; }
[ -z "$(git status --porcelain --untracked-files=no)" ] || { echo "commit your changes first" >&2; exit 1; }
git fetch -q --depth=1 $URL "$BASE"
git fetch -q --depth=1 $URL "$NEW"
VERSION=$(git show "$NEW:gradle.properties" | sed -n 's/^APP_VERSION_NAME=//p')
RC=0
OUT=$(git merge-tree --write-tree --name-only --no-messages --merge-base="$BASE" HEAD "$NEW") || RC=$?
[ $RC -le 1 ] || { echo "$OUT" >&2; exit 1; }
git read-tree -m -u HEAD "$(head -1 <<<"$OUT")"
echo "$NEW $VERSION" > $FILE
git add $FILE
echo "merged Telegram $VERSION ($NEW)"
if [ $RC = 1 ]; then echo "conflicts in:"; tail -n +2 <<<"$OUT"; exit 2; fi
