#!/usr/bin/env nix-shell
#! nix-shell -i bash
#! nix-shell -p bash cacert nodejs_22 jdk17 vscode
#! nix-shell -I nixpkgs=https://github.com/NixOS/nixpkgs/archive/8c50a710ddca43d7a530fb805ad55bde8d0141c5.tar.gz
#! nix-shell --arg config {allowUnfree=true;}
# Reproducible script (https://nix.dev/tutorials/first-steps/reproducible-scripts.html):
# the nix-shell shebang lines above pin the exact nixpkgs commit and the exact
# package set, so the build tools and the VS Code binary are identical on every
# machine. vscode is unfree, hence the allowUnfree config argument.
#
# No --pure on purpose: the launched VS Code GUI needs DISPLAY/WAYLAND_DISPLAY/
# XAUTHORITY etc. from the caller's environment.
#
# What this script does:
#   1. builds the extension .vsix from the current source tree
#      (npm ci + shadow-cljs release + esbuild bundle + vsce package)
#   2. installs that .vsix into a throwaway extensions dir
#   3. opens VS Code with its own --user-data-dir and --extensions-dir,
#      so ONLY this freshly built extension is loaded -- the system VS Code
#      profile and its (possibly outdated) nix-env-selector are untouched.
#
# Usage:  ./test-isolated-vscode.sh [folder-to-open]
# Env:    VSCODE_BIN  editor binary to launch (default: code from the pinned shell)
#         TEST_DIR    isolation dir (default: ${TMPDIR:-/tmp}/nix-env-selector-vscode-test)

set -euo pipefail

repo_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$repo_dir"

vscode_bin="${VSCODE_BIN:-code}"
work="${TEST_DIR:-${TMPDIR:-/tmp}/nix-env-selector-vscode-test}"

echo '==> Installing build dependencies (npm ci)'
npm ci

echo '==> Compiling extension (shadow-cljs release + esbuild bundle)'
npm run compile

rm -rf "$work"
mkdir -p "$work/extensions" "$work/user-data"
vsix="$work/nix-env-selector-test.vsix"

echo '==> Packaging .vsix'
npx vsce package --out "$vsix"

echo "==> Installing .vsix into isolated extensions dir $work/extensions"
"$vscode_bin" --extensions-dir "$work/extensions" --user-data-dir "$work/user-data" \
  --install-extension "$vsix"

echo '==> Extensions visible in the isolated instance:'
"$vscode_bin" --extensions-dir "$work/extensions" --list-extensions || true

echo '==> Opening isolated VS Code (only this extension loaded)'
exec "$vscode_bin" --extensions-dir "$work/extensions" --user-data-dir "$work/user-data" \
  "${1:-$repo_dir}"
