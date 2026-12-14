# AGENTS.md — working notes: building this extension from a fork in NixOS

Notes from wiring `matthboers/nix-env-selector@feature/extensions` into
`~/Documenten/GitHub/nixos-config` as a replacement for the nixpkgs
marketplace package `vscode-extensions.arrterian.nix-env-selector`.

## Git remotes (nix-env-selector repo)

```
origin  git@github.com:arrterian/nix-env-selector.git    (upstream)
fork    git@github.com:matthboers/nix-env-selector.git    (personal fork)
```

Push feature work with `git push fork feature/extensions`.

## How the fork is consumed in nixos-config

- `nixos-config/custompkgs/nix-env-selector/default.nix` builds the vsix from
  source and wraps it with `vscode-utils.buildVscodeExtension`:
  - `src = fetchFromGitHub { owner = "matthboers"; repo = "nix-env-selector";
    rev = "39665be3cb28bf4d939d6941f2d21d63dfab3663"; sha256 = "sha256-aXOFmy9sPquWqL6V55w0NWckJ9OCJ2/JtZIEqwNzyp4="; }`
    (rev = head of `feature/extensions`; update rev+sha256 on new pushes)
  - npm deps: `buildNpmPackage` with `npmDepsHash = "sha256-9tzAEILJ2CN76PuVLlke/BIb/ITghfbbRezCBt/odhI="`
    (compute with `nix run github:NixOS/nixpkgs/<rev>#prefetch-npm-deps -- package-lock.json`)
  - Maven/Clojure deps for shadow-cljs: fixed-output derivation
    (`outputHash = "sha256-eXeWwOwj114vojR3/aK5ELndlRoIjran+WPL5oNWW+0="`), copied into
    `$HOME/.m2` in `preBuild`
  - build: `npm run compile` (shadow-cljs release + esbuild bundle) then
    `npx vsce package --allow-star-activation --out nix-env-selector.vsix`
  - `vscodeExtUniqueId = "arrterian.nix-env-selector"` so VS Code treats it as
    the same extension as the marketplace one
- `nixos-config/custompkgs/default.nix` registers it as `pkgs.nix-env-selector`
- `nixos-config/modules/common/vscode.nix` uses `pkgs.nix-env-selector` in the
  `vscode-with-extensions` list

## Build / verify

```
cd ~/Documenten/GitHub/nixos-config
nix build .#nixosConfigurations.nixos-aorus.pkgs.nix-env-selector
```

This succeeds and produces `vscode-extension-nix-env-selector-1.3.2`
(contains compiled `dist/`).

## Gotchas learned

- nixpkgs' `arrterian.nix-env-selector` is just a prebuilt marketplace vsix
  (`buildVscodeMarketplaceExtension`, v1.3.1) — not built from source.
- The repo's own `default.nix` at `92d4fd4` ("nix-build vsix") has a working
  recipe for the vsix build (maven FOD + buildNpmPackage); it was reverted
  from master because it broke the dev-shell workflow.
- Daemon runs `sandbox = true`: `__noChroot` is rejected, so network access at
  build time is only possible inside fixed-output derivations. The maven FOD
  looks stalled for minutes (slow repo1.maven.org/clojars downloads) but does
  complete — don't kill it prematurely.
- shadow-cljs resolves the local Maven repo from the Java `user.home`
  (`/home/matth/.m2`), not `$HOME`.
- Extension build needs `nodejs_22` + `jdk17`; `@vscode/vsce`'s transitive
  `keytar` dep needs `libsecret`, `pkg-config`, `python3` at npm install time.

---

# Feature work: flake-driven VS Code extensions

Branch context: `feature/extensions`. Goal: let the extension install VS Code
extensions declared in the workspace flake into a non-FHS VS Code, so they are
available after a window reload alongside already-installed (marketplace)
extensions.

## Why the old approach didn't work

The extension only ever ran `nix develop <flake>#<devShell> --command env` and
copied the resulting env vars into the running extension host
(`src/main/ext/nix_env.cljs`). It never evaluated `packages.*` outputs, and
mutating `process.env` of a running VS Code cannot add extensions anyway — VS Code
scans its extensions dir only at startup.

## Flake contract (consumer side)

- The flake must expose a **package** (not a bare list, not a top-level
  `vscode.extensions` attr): `packages.vscode-extensions = pkgs.symlinkJoin {
  name = "…"; paths = with pkgs.vscode-extensions; [ … ]; };`.
  - Gotcha: `flake-utils.lib.eachDefaultSystem` nests **every** output key under
    the system (`vscode.x86_64-linux.extensions`), so a top-level
    `vscode.extensions` is not addressable as `.#vscode.extensions`. A
    `packages` entry resolves via the short installable `.#vscode-extensions`
    → `packages.<system>.vscode-extensions`.
- Layout inside the built output: `share/vscode/extensions/<publisher>.<name>/`
  (each contains `package.json`) — same layout nixpkgs' `vscode-with-extensions`
  passes via `--extensions-dir`.
- Example consumer: `~/Documenten/GitHub/adventofcode2026/flake.nix`
  (`packages.vscode-extensions` with `haskell.haskell` +
  `justusadam.language-haskell`; its `.vscode/settings.json` already sets
  `nixEnvSelector.nixFile` + `useFlakes: true`).
- Verified with real nix:
  `nix build --json --no-write-lock-file --no-link .#vscode-extensions`
  returns `[{"outputs":{"out":"/nix/store/…"}}]`.

## Plugin implementation

- New ns `src/main/ext/vscode_ext.cljs`:
  `build-extensions-cmd` / `parse-build-json` / `build-flake-extensions`
  (runs `nix build --json --no-write-lock-file --no-link <dir>#<attr>`),
  `extension-dirs`, `sync-extensions!` (multi-arity; 3rd arg `managed-prefix`,
  default `"/nix/store"`), `extensions-dir`, `sync-flake-extensions`.
- `sync-extensions!` links each `share/vscode/extensions/*` into the extensions
  dir and only manages symlinks whose target starts with `/nix/store`:
  marketplace-installed real dirs are skipped, foreign symlinks kept,
  `extensions.json` is never written, stale nix symlinks are removed. Returns
  `{:added :updated :removed :skipped}`.
- Extensions-dir resolution (`extensions-dir`): `$NIX_ENV_SELECTOR_EXTENSIONS_DIR`
  override → remote session (`vscode-remote` scheme) uses `dirname(ctx.extensionPath)`
  (covers `~/.vscode-server/extensions`) → app default `~/.vscode-oss/extensions`
  for Codium (via `vscode.env` `appName`, new `src/main/vscode/env.cljs`), else
  `~/.vscode/extensions`. The extension's own path is NOT used locally (dev host
  loads it from `--extensionDevelopmentPath`, which is not the scanned dir).
- Wiring: setting `nixEnvSelector.flakeExtensionsAttr` (default
  `"vscode-extensions"`, empty disables), command `nixEnvSelector.syncExtensions`
  ("Nix-Env: Sync VS Code extensions from flake"), actions-menu item
  `action/sync-extensions`. Sync runs on startup and after every env load
  (`load-env`, quiet), and via the command (notifies + offers window reload when
  something changed). Reload is required — VS Code has no API to activate a newly
  discovered extension without one. `disable` does NOT unlink extensions.
- Tests: `src/test/ext/vscode_ext_test.cljs` (parser, cmd builder, real-fs sync
  scenarios, extensions-dir branches, extensions.json immutability);
  `src/test/mocks/vscode.js` gained `export const env = makeProxy()`.

## Dev harness (fast iteration)

- `hack/test.sh` — cljs unit tests. `hack/dev-vscode.sh [WORKSPACE]` — compile +
  launch VS Code with `--extensionDevelopmentPath=<repo> --disable-extensions
  <WORKSPACE>` (default workspace `../adventofcode2026`). Env: `WATCH=1` keeps
  `npm run watch` running (then "Developer: Reload Window" after edits),
  `CODE_BIN=…` picks the editor binary (default `codium`/`code` on PATH, else
  `vscodium` from pinned nixpkgs).
- Both are reproducible nix-shell shebang scripts (per
  https://nix.dev/tutorials/first-steps/reproducible-scripts.html):
  `#!/usr/bin/env nix-shell` + `#! nix-shell -p bash cacert nodejs_22 jdk17 [nix]`
  + `#! nix-shell -I nixpkgs=https://github.com/NixOS/nixpkgs/archive/c555305170f8bdcc9d420912c04cdf3d6d61d08c.tar.gz`
  (same rev as `../adventofcode2026/flake.lock`). Deliberately NOT `--pure`
  (npm needs HOME/.npmrc; dev script shells out to `nix`).
- Verified: `./hack/test.sh` → 25 tests, 135 assertions, 0 failures;
  `npm run compile` → `dist/index.js` clean.

## Gotchas from this session

- cljs: `(.isSymbolicLink st)` is the method call; `(.-isSymbolicLink st)` is
  property access (always truthy) — this bug was caught by the unit tests.
- In this sandbox `nix` needs `env -u LD_LIBRARY_PATH` (the VS Code install's
  libstdc++ otherwise breaks the nix binary).
- No node/JDK on the base system — always go through `nix-shell default.nix`
  or the hack scripts.
- shadow-cljs release build catches paren errors that quick balance checks miss.
- Docs updated: README ("VS Code extensions from the flake" + Development),
  CHANGELOG ([Unreleased]).
