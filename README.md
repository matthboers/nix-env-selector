# 🇺🇦 Support Ukraine 🇺🇦
Hi folks,
My name is Roman Valihura. I'm the author of this extension. I'm Ukrainian.
I was born in Ukraine. I'm living here at the moment.

As you all know Russia invaded my country.
Russia has already killed thousands of civilians and continues the war and terror in Ukraine.

If you have a wish and ability to support Ukraine, please consider donating to the **Come Back Alive** foundation — one of the largest and most transparent Ukrainian charitable funds supporting the Armed Forces of Ukraine.

[Donate to Come Back Alive](https://savelife.in.ua/en/donate-en/#donate-army-card-once)

Thank you for your support!


# Nix Environment Selector

<p align="center">
  <img
    width="200"
    height="200"
    src="https://raw.githubusercontent.com/arrterian/nix-env-selector/master/resources/icon.png"
    alt="nix-env-selector-logo"/>
</p>

<p align="center">
  Extension that lets you use environments declared in <kbd>.nix</kbd> files in Visual Studio Code.
</p>

## Motivation

Nix package manager provides a way of creating isolated
environments with a specific configuration of packages.
These environments are usually activated in the terminal
and are not convenient to use within an IDE.

One option is to run `nix-shell` on the command line and then
launch `code` within the activated shell.
However, this process can quickly become tedious.
`Nix Environment Selector` provides an alternative: can automatically apply the environment.

## Getting started

-   Install [Nix package manager](https://nixos.org/nix/).
-   Restart VS Code (to make sure that `nix-shell` is in the PATH)
-   [Install the extension](https://marketplace.visualstudio.com/items?itemName=arrterian.nix-env-selector).
-   Create the Nix environment config (like `default.nix` or `shell.nix` or `flake.nix`) in
    the root of your project's workspace.
-   Open Command Palette (<kbd>Ctrl</kbd> + <kbd>Shift</kbd> + <kbd>P</kbd>)
    and run `Nix-Env: Select Environment` command.
-   Choose the Nix environment you'd like to apply.
-   Wait for the environment to build.
-   Restart VS Code to apply the built environment.

## Example

### Haskell project

To run a Haskell application you need to have **GHC** (Haskell compiler) installed.
With Nix package manager we can create an isolated environment containing only
the GHC version and the dependencies that the project needs without
polluting the user's environment.

Environment configuration in `shell.nix`:

```nix
{ pkgs ? import <nixpkgs> { } }:
with pkgs;

let
  haskellDeps = ps: with ps; [
    base
    lens
    mtl
    random
  ];
  haskellEnv = haskell.packages.ghc865.ghcWithPackages haskellDeps;
in mkShell {
  buildInputs = [
    haskellEnv
    haskellPackages.cabal-install
    gdb
  ];
}
```

Now let's try to open our project in Visual Studio Code.

![Without Env Demo](resources/without-env-demo.gif)

As you can see VS Code can't find the GHC compiler. Let's apply
the environment declared in `shell.nix`.

![With Env Demo](resources/with-env-demo.gif)

Bingo 🎉🎉🎉. Everything is working now 😈

## Configuration

You can configure the extension in `.vscode/settings.json`
file (located in the root of the workspace). Here are the configuration settings:

| Setting                        | Default | Description                                                                  |
| ------------------------------ | ------- | ---------------------------------------------------------------------------- |
| `nixEnvSelector.nixFile`       | null    | Path to the Nix config file                                                  |
| `nixEnvSelector.packages`      | []      | List of packages passed as `-p` args to nix-shell                           |
| `nixEnvSelector.args`          | null    | Additional args for nix-shell. EX: `-A <something> --pure`                  |
| `nixEnvSelector.nixShellPath`  | null    | Custom path to the nix-shell executable                                      |
| `nixEnvSelector.useFlakes`     | false   | Enable support for `flake.nix`                                               |
| `nixEnvSelector.suggestion`    | true    | Show a proposal to select an environment when a `.nix` file is detected      |
| `nixEnvSelector.flakeExtensionsAttr` | `vscode-extensions` | Flake output with VS Code extensions to install (see below). Empty string disables |
| `nixEnvSelector.logLevel`      | `info`  | Output channel verbosity: `debug` \| `info` \| `warn` \| `error`            |

### VS Code extensions from the flake

In flake mode the extension can also install VS Code extensions declared in
your flake, so a non-FHS VS Code picks them up on window reload. Point
`nixEnvSelector.flakeExtensionsAttr` (default `vscode-extensions`) at a flake
output that is a package containing `share/vscode/extensions/*` — typically a
`symlinkJoin` of `pkgs.vscode-extensions` entries:

```nix
{
  outputs = { self, nixpkgs, flake-utils }:
    flake-utils.lib.eachDefaultSystem (system:
      let pkgs = nixpkgs.legacyPackages.${system};
      in {
        packages.vscode-extensions = pkgs.symlinkJoin {
          name = "my-vscode-extensions";
          paths = with pkgs.vscode-extensions; [
            haskell.haskell
            justusadam.language-haskell
          ];
        };
        devShells.default = pkgs.mkShell { };
      });
}
```

On startup and after every environment sync the extension runs
`nix build --json --no-link <flake>#vscode-extensions` and links each built
`share/vscode/extensions/<id>` into the VS Code user extensions directory.
Only nix-store symlinks are managed; extensions you installed from the
marketplace (real directories) and VS Code's own `extensions.json` are never
touched, and stale nix symlinks from older flake revisions are removed. You can
also trigger it manually with the `Nix-Env: Sync VS Code extensions from flake`
command. A window reload is required for VS Code to activate the new extensions.

The scanned directory is resolved as follows: `$NIX_ENV_SELECTOR_EXTENSIONS_DIR`
if set, else the directory the extension itself is installed in when that
directory contains an `extensions.json` manifest — this covers normal installs
(`~/.vscode/extensions`), remote sessions (`~/.vscode-server/extensions`), and
nix-store extension bundles passed via `--extensions-dir` (e.g. nixpkgs
`vscode-with-extensions`), else the app default (`~/.vscode-oss/extensions`
for VSCodium, `~/.vscode/extensions` otherwise).

If the scanned directory is writable, extensions are linked straight into it.
If it is read-only (for example a `--extensions-dir` pointing into the nix
store, which VS Code scans but nothing can write to), the sync instead links
the flake's extensions — plus the bundle's own extensions — into the app-default
user dir (`~/.vscode/extensions`), and shows the relaunch command
`code --extensions-dir ~/.vscode/extensions "$WORKSPACE"` (a trailing
`--extensions-dir` overrides the wrapper's store-bundle flag). Extensions then
activate on that relaunch. Note that VS Code keeps only the highest version
per extension id: if a marketplace copy `<id>-<version>` newer than the
flake's copy is installed, the sync logs a warning, because that copy will
win.


## Development

The two helper scripts are reproducible nix-shell shebang scripts
(`#!/usr/bin/env nix-shell` with a pinned nixpkgs, same rev as
`../adventofcode2026/flake.lock`), so they bring their own node 22 + JDK 17
toolchain:

```bash
./hack/test.sh        # npm ci (if needed) + cljs unit tests (shadow-cljs :node-test)
./hack/dev-vscode.sh  # compile the extension and open a VS Code Extension
                      # Development Host with the plugin loaded and a test
                      # workspace (default: ../adventofcode2026) open
```

`./hack/dev-vscode.sh [WORKSPACE]` launches with
`--extensionDevelopmentPath=<repo> --disable-extensions <WORKSPACE>`. Set
`CODE_BIN=/path/to/code` to use a specific VS Code binary (default: `codium`/`code`
on PATH, else `vscodium` from nixpkgs). With `WATCH=1` it keeps `npm run watch`
running in the background — after each change, run `Developer: Reload Window` in
the dev host to load the rebuilt `dist/index.js`. The test workspace needs
`nixEnvSelector.nixFile` + `nixEnvSelector.useFlakes` in its `.vscode/settings.json`
for the plugin to apply the flake.

## Supported Platforms

-   MacOS
-   Linux
-   Windows (with `Remote - WSL` extension)

## Support

If you like the extension and want to support author, click the button bellow.

<a
  href="https://secure.wayforpay.com/payment/selector"
  alt="donate">
  <img
      width="170"
      height="35"
      src="https://raw.githubusercontent.com/arrterian/nix-env-selector/master/resources/donate-wfp.png"
      alt="donate"/>
</a>

## License

[MIT](LICENSE)
