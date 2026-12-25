#!/usr/bin/env bash
# Copies the COMMITTED tree of this repo (git archive HEAD) into the public repo and commits there.
# Never pushes: the owner pushes. Usage: bash scripts/publish-public.sh [--dry-run]
set -euo pipefail

SRC="$(cd "$(dirname "$0")/.." && pwd)"
DST="${PUBLIC_DIR:-$(dirname "$SRC")/training-public}"
DRY_RUN=0
[ "${1:-}" = "--dry-run" ] && DRY_RUN=1

# 0. Only the master branch is published.
if [ "$(git -C "$SRC" rev-parse --abbrev-ref HEAD)" != "master" ]; then
  echo "publish-public: only the master branch can be published" >&2
  exit 1
fi

# 1. Refuse to publish while tracked files have uncommitted changes.
if [ -n "$(git -C "$SRC" status --porcelain --untracked-files=no)" ]; then
  echo "publish-public: tracked files have uncommitted changes; commit or stash first" >&2
  exit 1
fi

# 2. The destination must be a git repo with its own history.
if [ ! -d "$DST/.git" ]; then
  echo "publish-public: $DST is not a git repository" >&2
  exit 1
fi

# 2b. The public repo must have no uncommitted, untracked or ignored files.
if [ -n "$(git -C "$DST" status --porcelain --ignored)" ]; then
  echo "publish-public: the public repo has uncommitted, untracked or ignored files" >&2
  exit 1
fi

SHA="$(git -C "$SRC" rev-parse --short HEAD)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# 3. Export only what is committed (private paths never reach this point).
git -C "$SRC" archive HEAD | tar -x -C "$TMP"

# 4. Mirror into the destination, keeping its .git and deleting what was removed. -c compares contents: by size and date,
# a change that keeps the size (a version number) could be skipped.
if [ "$DRY_RUN" = 1 ]; then
  rsync -anic --delete --exclude .git "$TMP/" "$DST/"
  echo "publish-public: dry run, nothing copied or committed"
  exit 0
fi
rsync -ac --delete --exclude .git "$TMP/" "$DST/"

# 5. Commit in the public repo only if something changed. Signed off (-s): the DCO check rejects unsigned commits.
git -C "$DST" add -A -f
if git -C "$DST" diff --cached --quiet; then
  echo "publish-public: no changes since the last publication"
  exit 0
fi
git -C "$DST" diff --cached --stat
git -C "$DST" commit -q -s -m "sync from private commit $SHA"
echo "publish-public: committed in $DST on branch $(git -C "$DST" rev-parse --abbrev-ref HEAD). main only accepts pull requests: push a branch and open one."
