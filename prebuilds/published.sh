#!/usr/bin/env bash
# SPDX-License-Identifier: EUPL-1.2
#
# The index already published, into published/index.json, for prebuilds.yml's `build` (versions
# built before are not built again) and `index` (they stay listed) jobs. Each reads it itself: a
# copy handed on by `build`, which runs the packages' own build code, would be only as good as
# that code. Needs GH_TOKEN (read-only) and REPO.
#
# Only a Release that is not there (404, the first run) leaves no index. Any other failure stops
# the run, or `publish` would replace the index with this run's builds alone.
set -euo pipefail

mkdir -p published
if ! response=$(gh api --include "repos/$REPO/releases/tags/prebuilds" 2>&1); then
  if printf '%s\n' "$response" | grep -qE '^HTTP/[0-9.]+ 404 '; then
    echo "no prebuilds Release yet: starting an empty index"
    exit 0
  fi
  printf '%s\n' "$response" >&2
  echo "::error::the prebuilds Release could not be read"
  exit 1
fi

gh release download prebuilds -R "$REPO" -p index.json -D published
# An entry whose asset is no longer in the Release (deleted by hand) is dropped, so its version is
# built again rather than kept in an index that names a missing file. Anything else is passed on
# as it is, for the scripts to refuse a malformed index.
gh release view prebuilds -R "$REPO" --json assets --jq '[.assets[].name]' > published/assets.json
gone='def gone: type == "object" and (.file | type) == "string" and (.file as $f | any($names[0][]; . == $f) | not);'
jq -r --slurpfile names published/assets.json \
  "$gone"' if (.entries | type) == "array" then .entries[] | select(gone) | "::warning::\(.file) is in the index but not in the Release: building it again" else empty end' \
  published/index.json
jq --slurpfile names published/assets.json \
  "$gone"' if (.entries | type) == "array" then .entries |= map(select(gone | not)) else . end' \
  published/index.json > published/checked.json
mv published/checked.json published/index.json
