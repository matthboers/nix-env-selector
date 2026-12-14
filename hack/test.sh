#!/usr/bin/env nix-shell
#! nix-shell -i bash
#! nix-shell -p bash cacert nodejs_22 jdk17
#! nix-shell -I nixpkgs=https://github.com/NixOS/nixpkgs/archive/c555305170f8bdcc9d420912c04cdf3d6d61d08c.tar.gz

# Run the ClojureScript unit tests (shadow-cljs :node-test build).
# Toolchain (node 22 + JDK 17) is pinned via the nix-shell shebang above
# (same nixpkgs rev as ../adventofcode2026/flake.lock).
# Not --pure: npm needs HOME/.npmrc and the user's nix config.
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO"
[ -d node_modules ] || npm ci
npm test
