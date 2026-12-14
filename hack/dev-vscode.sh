#!/usr/bin/env nix-shell
#! nix-shell -i bash
#! nix-shell -p bash cacert nodejs_22 jdk17 nix
#! nix-shell -I nixpkgs=https://github.com/NixOS/nixpkgs/archive/c555305170f8bdcc9d420912c04cdf3d6d61d08c.tar.gz

# Build nix-env-selector and open it in a VS Code Extension Development Host
# window with a test workspace loaded, for fast iteration on the plugin.
#
# Usage:
#   ./hack/dev-vscode.sh [WORKSPACE]
#
#   WORKSPACE   folder to open in the dev host
#               (default: $TEST_WORKSPACE or ../adventofcode2026 relative to the repo)
#
# Env:
#   CODE_BIN    VS Code binary to launch (default: `codium` or `code` on PATH,
#               else `vscodium` from the pinned nixpkgs above)
#   WATCH=1     keep `npm run watch` running in the background (first build is
#               awaited); after each edit, run "Developer: Reload Window" in the
#               dev host to pick up the rebuilt dist/index.js
#
# The workspace needs nixEnvSelector.nixFile + nixEnvSelector.useFlakes in its
# .vscode/settings.json for the plugin to apply the flake (the default
# adventofcode2026 workspace already has them).
#
# Toolchain (node 22 + JDK 17 + nix) is pinned via the nix-shell shebang above
# (same nixpkgs rev as ../adventofcode2026/flake.lock).
# Not --pure: npm needs HOME/.npmrc and the user's nix config.
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORKSPACE="${1:-${TEST_WORKSPACE:-$REPO/../adventofcode2026}}"
NIXPKGS_REF="github:NixOS/nixpkgs/c555305170f8bdcc9d420912c04cdf3d6d61d08c"

if [ "${WATCH:-0}" = "1" ]; then
  LOG="$(mktemp /tmp/nix-env-selector-watch.XXXXXX.log)"
  ( cd "$REPO"
    [ -d node_modules ] || npm ci
    npm run watch ) >"$LOG" 2>&1 &
  echo "watch mode: compiler log at $LOG"
  for _ in $(seq 1 90); do
    [ -f "$REPO/dist/index.js" ] && break
    sleep 2
  done
else
  cd "$REPO"
  [ -d node_modules ] || npm ci
  npm run compile
fi

if [ -n "${CODE_BIN:-}" ]; then
  set -- $CODE_BIN
elif command -v codium >/dev/null 2>&1; then
  set -- codium
elif command -v code >/dev/null 2>&1; then
  set -- code
else
  set -- nix shell "$NIXPKGS_REF#vscodium" --command vscodium
fi

echo "Launching: $* --extensionDevelopmentPath=$REPO --disable-extensions $WORKSPACE"
exec "$@" --extensionDevelopmentPath="$REPO" --disable-extensions "$WORKSPACE"
