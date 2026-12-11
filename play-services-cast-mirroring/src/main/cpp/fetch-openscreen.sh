#!/bin/bash
# SPDX-FileCopyrightText: 2026 microG Project Team
# SPDX-License-Identifier: Apache-2.0
#
# Checks out the pinned Open Screen and BoringSSL sources (openscreen.pin) in a directory. Does nothing if they are there.
set -euo pipefail
[ $# = 1 ] || { echo "usage: $0 <directory>" >&2; exit 2; }
. "$(dirname "$0")/openscreen.pin"

checkout() {
  local url=$1 commit=$2 dir=$3
  [ "$(git -C "$dir" rev-parse --verify -q HEAD 2>/dev/null)" = "$commit" ] && [ -e "$dir/.git" ] && return
  mkdir -p "$dir"
  [ -e "$dir/.git" ] || git -C "$dir" init -q
  git -C "$dir" fetch -q --depth 1 "$url" "$commit"
  git -C "$dir" checkout -q --detach "$commit"
}

checkout "$OPENSCREEN_URL" "$OPENSCREEN_COMMIT" "$1"
checkout "$BORINGSSL_URL" "$BORINGSSL_COMMIT" "$1/third_party/boringssl/src"
