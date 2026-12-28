#!/usr/bin/env bash
# Run once after cloning: fetches the submodules and applies our changes to them.
set -euo pipefail
cd "$(dirname "$0")/.."
git submodule update --init
if ! git -C parser apply --reverse --check ../patches/parser.patch 2>/dev/null; then
  git -C parser apply ../patches/parser.patch
fi
