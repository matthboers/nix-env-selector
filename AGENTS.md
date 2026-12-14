# AGENTS.md — working notes: building this extension from a fork in NixOS

Notes from wiring `matthboers/nix-env-selector@feature/extensions` into
`~/Documenten/GitHub/nixos-config` as a replacement for the nixpkgs
marketplace package `vscode-extensions.arrterian.nix-env-selector`.

## Git remotes (nix-env-selector repo)

The local clone has only `origin`, and it points at the personal fork:

```
origin  git@github.com:matthboers/nix-env-selector.git    (fork; upstream is arrterian/...)
```

Push feature work with `git push origin feature/extensions` (there is no
`fork` remote in this clone — `git push fork …` fails).

## How the fork is consumed in nixos-config

- Agent policy: **do not commit in nixos-config**; the only permitted change
  there is updating `rev`+`sha256` in `custompkgs/nix-env-selector/default.nix`
  (leave it uncommitted; the user commits it themselves).
- `nixos-config/custompkgs/nix-env-selector/default.nix` builds the vsix from
  source and wraps it with `vscode-utils.buildVscodeExtension`:
  - `src = fetchFromGitHub { owner = "matthboers"; repo = "nix-env-selector";
    rev = "5dbb7df0f01df930feefceefd904730ea815b346"; sha256 = "sha256-/uJqCBsYuIZ6opkZiQ8oMsFcke0uxxz6CTwCedn3hcc="; }`
    (rev = head of `feature/extensions`; update rev+sha256 on new pushes.
    Compute the sha256 with
    `nix store prefetch-file --json --unpack https://github.com/matthboers/nix-env-selector/archive/<rev>.tar.gz`)
  - To build the exact package the system config uses, evaluate its drvPath:
    `nix eval --json .#nixosConfigurations.nixos-aorus.config.users.users.matth.packages --apply 'map (p: { n = p.name or ""; d = p.drvPath; })'`
    then `nix-store -r <drv>` (plain `nix build <drv>` only prints the drv).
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
  `extension-dirs`, `sync-extensions!` (delegates to private `sync-entries!`
  over a name→path map; multi-arity, 3rd arg `managed-prefix`, default
  `"/nix/store"`), `extensions-dir`, `app-default-dir`, `writable?`,
  `bundle-entries`, `sync-to-target!`, `ensure-writable!`, `shadowed-copies`,
  `version-newer?`, `sync-flake-extensions`.
- `sync-entries!` links each entry into the target dir and only manages
  symlinks whose target starts with `/nix/store`: marketplace-installed real
  dirs are skipped, foreign symlinks kept, `extensions.json` is never written,
  stale nix symlinks are removed. Returns `{:added :updated :removed :skipped}`.
- Scanned-dir resolution (`extensions-dir`): `$NIX_ENV_SELECTOR_EXTENSIONS_DIR`
  override → the extension's own install dir when it contains `extensions.json`
  (covers normal installs, `--extensions-dir` nix-store bundles, remote
  `~/.vscode-server/extensions`; a dev-host repo checkout has no
  `extensions.json` and falls through) → `vscode-remote` scheme dirname →
  app default (`~/.vscode-oss/extensions` for Codium via `vscode.env` appName,
  else `~/.vscode/extensions`).
- Read-only scanned dir (`sync-to-target!`): if the scanned dir is not writable
  (nix-store bundle), the sync links the flake's extensions **plus the bundle's
  own entries** into the app-default user dir and the command offers the
  relaunch command `code --extensions-dir <dir> "<workspace>"` (a trailing
  `--extensions-dir` CLI flag overrides the nixpkgs wrapper's store-bundle
  flag — verified). Summary carries `:scanned`/`:target`; `ext.actions` shows
  the mirrored-relaunch notification (with copy-to-clipboard via
  `vscode.env` clipboard) when they differ, else the usual reload prompt.
- `ensure-writable!` throws `ex-info {:readonly? true}` if even the target is
  unwritable → dedicated `:ext-sync-readonly` notification. `shadowed-copies`
  warns when a real `<id>-<version>` dir with a higher version would shadow a
  linked extension (VS Code keeps the highest version per id).
- Wiring: setting `nixEnvSelector.flakeExtensionsAttr` (default
  `"vscode-extensions"`, empty disables), command `nixEnvSelector.syncExtensions`
  ("Nix-Env: Sync VS Code extensions from flake"), actions-menu item
  `action/sync-extensions`. Sync runs on startup (notify) and after every env
  load (`load-env`, quiet), and via the command (notifies + offers window
  reload when something changed). Reload is required — VS Code has no API to
  activate a newly discovered extension without one. `disable` does NOT
  unlink extensions.
- Tests: `src/test/ext/vscode_ext_test.cljs` (parser, cmd builder, real-fs sync
  scenarios, extensions-dir branches, extensions.json immutability, read-only
  throw, writable?, sync-to-target! writable + read-only-mirror);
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
- Verified: `./hack/test.sh` → 31 tests, 161 assertions, 0 failures;
  `npm run compile` → `dist/index.js` clean.

## Debugging findings: system VS Code install (2026-12-14)

Why flake extensions did not load in adventofcode2026 with the system `code`,
and what the extension now does about it:

- The system `code` is nixpkgs `vscode-with-extensions`; its wrapper execs
  `vscode-1.150.0/bin/code --extensions-dir /nix/store/…-vscode-extensions/share/vscode/extensions "$@"`.
  VS Code scans **only** that dir: wrapped `code --list-extensions` lists just the
  bundle's extensions, while the unwrapped binary lists everything in
  `~/.vscode/extensions` (verified: 6 vs 32 entries). The store bundle is
  root-owned `dr-xr-xr-x` — read-only, so runtime installs there are impossible.
- `VSCODE_EXTENSIONS` env var loses to the CLI `--extensions-dir` (source:
  `extensionsPath` getter checks `args["extensions-dir"]` first). But a
  **trailing `--extensions-dir <dir>` on the CLI wins over the wrapper's flag**
  (verified: `code --list-extensions --extensions-dir ~/.vscode/extensions`
  scans `~/.vscode/extensions`) — that is the relaunch command the extension
  now offers when the scanned dir is read-only.
- VS Code dedupes extensions by id keeping the **highest version**: the
  marketplace real dir `~/.vscode/extensions/haskell.haskell-2.8.3` shadowed the
  nix symlink `haskell.haskell` (2.8.1) — `--list-extensions --show-versions`
  showed 2.8.3 winning. `justusadam.language-haskell` (3.6.0, no competitor) loaded.
  The sync now warns about this (`shadowed-copies`).
- `~/.vscode/extensions/arrterian.nix-env-selector-1.3.2` is a stale
  pre-feature marketplace copy; in a `~/.vscode/extensions`-scanned window it
  can tie/shadow the bundle symlink (same id+version) — delete it there.
- The 20:26Z sync error `flake … does not provide attribute
  'packages.x86_64-linux.vscode-extensions'` was just flake.nix predating the
  `packages.vscode-extensions` attr (added 21:31 local); by 20:31Z the build
  succeeded and symlinks were created in `~/.vscode/extensions` — they were never
  loaded because that dir is not scanned by the wrapped binary.
- Extension log lives at
  `~/.config/Code/logs/<ts>/window1/exthost/output_logging_*/1-Nix Env Selector.log`.

Commits on `feature/extensions`: `2be8fad` (scanned-dir resolution via
`extensions.json` next to the extension path, read-only `:readonly?` error,
shadow warning), `5dbb7df` (mirror into app-default dir + relaunch command).
nixos-config `default.nix` working tree pins `5dbb7df…` (hash-only change, left
uncommitted per user policy); `nix build .#nixosConfigurations.nixos-aorus.pkgs.nix-env-selector`
→ `/nix/store/73qiab3ixjsqi2rs48c66pc5j13ky4q0-vscode-extension-nix-env-selector-1.3.2`.

## Gotchas from this session

- cljs: `(.isSymbolicLink st)` is the method call; `(.-isSymbolicLink st)` is
  property access (always truthy) — this bug was caught by the unit tests.
- In this sandbox `nix` needs `env -u LD_LIBRARY_PATH` (the VS Code install's
  libstdc++ otherwise breaks the nix binary).
- No node/JDK on the base system — always go through `nix-shell default.nix`
  or the hack scripts.
- shadow-cljs release build catches paren errors (e.g. a dropped `}` closing a
  lang map) that quick balance checks miss.
- cljs reader: octal literals are `8r555`, not `0o555`.
- `fs.constants` is referred as `["fs" :refer [… constants]]`; `(.-W_OK constants)`
  works for `accessSync`.
- Tests run as the user: a `chmod 555` dir fails `accessSync W_OK` only when
  not root — fine under `hack/test.sh`, would silently pass as root.
- Docs updated: README ("VS Code extensions from the flake" + Development),
  CHANGELOG ([Unreleased]).
