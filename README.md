# mise-backend-winpkg

A declarative [Mise](https://mise.jdx.dev/) vfox backend plugin for installing Windows diagnostic, debugging, and native build toolchains **hermetically** — without `winget.exe`, the Microsoft Store client, `Add-AppxPackage`, PowerShell, or administrator privileges.

Everything unpacks into Mise's versioned install directory. Switching versions is instant, multiple versions coexist cleanly, and `mise uninstall` is a plain directory removal with no registry or system-wide side effects.

## Why

Mise's built-in `github:`, `http:`, and `conda:` backends already handle portable Windows tools well (e.g. `zig`, `dotnet`, `gsudo`, `PerfView`, `llvm-tools`). The pain points on Windows are Microsoft-distributed packages:

- **Microsoft Store apps** (e.g. Windows Performance Analyzer / `wpaexporter.exe`) require the Store client or `winget` and register AppX packages into `WindowsApps`.
- **Winget manifests** (e.g. modern WinDbg / `cdb.exe`) point to direct CDN URLs with SHA-256 hashes, yet standard `winget` installs globally, lacks clean version pinning, and duplicates entries.
- **Windows SDK / WPT tools** (`xperf.exe`, `umdh.exe`, `gflags.exe`, `dbh.exe`, `symchk.exe`) and **MSVC Build Tools** (`cl.exe`, `link.exe`, `rc.exe`, headers/libs) normally require multi-gigabyte GUI installers and UAC elevation.

`mise-backend-winpkg` solves all four through one unified backend (`winpkg:<provider>/<id>`):

| Provider | Source | Extraction | Typical tools |
|---|---|---|---|
| `store/<ProductId>` | MS Store Edge + FE3 SOAP API | HTTP Range ZIP64 partial download → `ZipFile` | `wpa.exe`, `wpaexporter.exe` (`9N0W1B2BXGNZ`) |
| `winget/<PackageId>` | `microsoft/winget-pkgs` YAML manifests | HTTP Range (bundles) or full download + SHA-256 → `ZipFile` / portable | `DbgX.Shell.exe`, `cdb.exe`, `kd.exe` (`Microsoft.WinDbg`) |
| `sdk/<component>` | VS Channel Manifest (`vsman`) / `winsdksetup /layout` | `msiexec /a` (administrative extract, no UAC) | `sdk/debuggers` (`umdh`, `gflags`, `dbh`, `symchk`), `sdk/wpt` (`xperf`, `wpr`) |
| `msvc/buildtools` | VS Channel Manifest (`vsman`) | `.vsix` + minimal Windows SDK `.msi` (`msiexec /a`) | `cl.exe`, `link.exe`, `rc.exe`, `mt.exe`, UCRT/WinSDK headers & libs, DIA SDK |

## Architecture

The plugin splits **cold path** and **hot path** across two runtimes:

1. **Cold path (`BackendListVersions`, `BackendInstall`) — Thin Lua shim → Babashka (`bb.exe`)**
   - `lib/bb_shim.lua` locates `bb.exe`, passes the Mise hook context as JSON via `WINPKG_CTX_JSON`, and parses the final JSON line from stdout (all progress/diagnostic logs go to stderr).
   - Babashka provides XML (`clojure.data.xml`), YAML (`clj-yaml.core`), JSON (`cheshire.core`), HTTP/2 (`babashka.http-client`), `ZipFile`/`ByteBuffer`, and `MessageDigest` in a single standalone binary — zero `node_modules`, zero Python venvs, zero PowerShell.
2. **Hot path (`BackendExecEnv`) — 100% pure Lua (zero subprocesses)**
   - At install time, Babashka writes `<install_path>/mise-env.json` containing `path_dirs` and arbitrary `env_vars` (including semicolon-joined `relative_paths` for `INCLUDE`/`LIB` and trailing-backslash dirs for `VCToolsInstallDir`/`WindowsSdkDir`).
   - `hooks/backend_exec_env.lua` reads `mise-env.json` directly in sub-millisecond time without spawning `bb.exe`.
3. **Key engineering details**
   - **HTTP Range ZIP64 extraction (`zip_range.clj`)**: Parses remote EOCD/ZIP64 Central Directory via `Range` requests and downloads only the matching `x64`/`arm64` `.msix`/`.appx` inside multi-arch bundles (e.g. ~103 MB instead of ~301 MB for WPA, ~395 MB instead of ~1.15 GB for WinDbg). Falls back transparently to full download if the CDN rejects `Range`.
   - **`ZipFile` over `ZipInputStream`**: Microsoft MSIX packages use ZIP64 local headers with data descriptors that trigger a JDK `ZipInputStream` bug; all MSIX/APPX/VSIX extractions use `java.util.zip.ZipFile` with Zip Slip validation (including after URL-decoding in VSIX).
   - **Composite TLS trust (`tls.clj`)**: `fe3.delivery.mp.microsoft.com` serves an incomplete certificate chain. `winpkg.tls` chains (1) JVM defaults, (2) Windows `Windows-ROOT` (`SunMSCAPI`), and (3) bundled public Microsoft CA PEMs as a last-resort fallback.
   - **Conflict-free `msiexec /a` (`msi.clj`, `vs_manifest.clj`)**: Scans `.msi` binaries for referenced 32-hex `.cab` files, downloads only needed CABs with SHA-256 verification, extracts each MSI into an isolated temp directory (avoiding Windows Installer `1603` overwrite collisions), and merges into `payload/` via atomic `fs/move`.

## Requirements

- **Windows** (`x64` or `arm64`)
- **Mise** with vfox backend plugin support
- **Babashka (`bb.exe`)** installed before installing `winpkg:` tools:
  ```sh
  mise use -g babashka@latest
  ```
  `bb_shim.lua` searches `WINPKG_BB` (env override) → `PATH` → Mise's `installs/{github-babashka-babashka,babashka}/` directories (`latest` or highest numeric version).

## Quick Start

Add the plugin (pinned to a 40-character commit SHA) and tools to `mise.toml` or `~/.config/mise/config.toml` (see [`examples/mise.toml`](examples/mise.toml)):

```toml
[plugins]
"vfox-backend:winpkg" = "https://github.com/snakejke/mise-backend-winpkg#<40-char-commit-sha>"

[tools]
# Bootstrap runtime + standard Mise backends
babashka = "latest"
zig = "0.17.1"
dotnet = "latest"
gsudo = "2.6.1"
"http:perfview" = { version = "4.0.2", url = "https://github.com/microsoft/perfview/releases/download/v4.0.2/PerfView.exe", format = "raw", bin = "PerfView.exe", checksum = "sha256:b89cdc4e2f23db0d893824b4a75e095e5fa623b9a8bdd56d15380fdfa0d7709c" }

# MS Store (FE3 + HTTP Range)
"winpkg:store/9N0W1B2BXGNZ" = { version = "latest", check_exe = "wpaexporter.exe" }

# Winget manifest without winget (pinned version + HTTP Range)
"winpkg:winget/Microsoft.WinDbg" = { version = "1.2612.1001.0", bin_dirs = ".,amd64", check_exe = "amd64/cdb.exe" }

# Windows SDK Debuggers (umdh, gflags, dbh, symchk) & WPT (xperf)
"winpkg:sdk/debuggers" = { version = "latest", check_exe = "Windows Kits/10/Debuggers/x64/umdh.exe" }
"winpkg:sdk/wpt" = { version = "latest", check_exe = "Windows Kits/10/Windows Performance Toolkit/xperf.exe" }

# Portable MSVC + minimal Windows SDK (PATH, INCLUDE, LIB, VCToolsInstallDir, WindowsSdkDir)
"winpkg:msvc/buildtools" = { version = "latest", check_exe = "VC/Tools/MSVC/*/bin/Hostx64/x64/cl.exe" }
```

Then install and verify:

```sh
mise install
mise exec -- where.exe wpaexporter cdb umdh xperf cl
```

## Provider Options Reference

### Common options (all providers)

| Option | Default | Description |
|---|---|---|
| `bin_dirs` | Provider-specific | Comma-separated subdirectories relative to `payload/` added to `PATH` (e.g. `".,amd64"`). Evaluated dynamically in `BackendExecEnv`, so edits in `mise.toml` apply without reinstalling. |
| `check_exe` | *(none)* | Relative path inside `payload/` verified after install. Supports `*` globs (e.g. `"VC/Tools/MSVC/*/bin/Hostx64/x64/cl.exe"`). |

### Provider-specific options

- **`store/<ProductId>`**
  - `range`: `"true"` (default) / `"false"` — toggle HTTP Range extraction for `.appxbundle`/`.msixbundle`.
  - Version pinning is strict: if a concrete version (`!= "latest"`) is requested and Store currently serves a different build, installation fails rather than silently mislabeling the version.
- **`winget/<PackageId>`**
  - `range`: `"true"` (default) / `"false"` — toggle HTTP Range extraction for bundles.
  - `verify_full_sha256`: `"false"` (default) / `"true"` — download the full bundle and verify its manifest `InstallerSha256` (disables Range optimization).
  - Supports `GITHUB_TOKEN` / `GH_TOKEN` to avoid GitHub API rate limits on `microsoft/winget-pkgs`.
  - Supports `.msixbundle`, `.appxbundle`, `.msix`, `.appx`, `.zip`, and `portable` installers. Intentionally rejects opaque GUI/system installer types (`exe`, `inno`, `nullsoft`, `burn`).
- **`sdk/debuggers` & `sdk/wpt`**
  - `channel`: `"2022"` (default), `"2026"`, `"latest"`, or a custom `https://...` VS channel URL.
  - `sdk/debuggers` runs `winsdksetup.exe /layout` for `OptionId.WindowsDesktopDebuggers` (download-only, no UAC) and extracts the arch MSI with `msiexec /a`.
  - `sdk/wpt` extracts both `DesktopEditions` and `OnecoreUAP` WPT MSIs directly from `vsman` (required so both `wpaexporter.exe` and `xperf.exe` are present).
- **`msvc/buildtools`**
  - `channel`: `"2022"` (default), `"2026"`, `"latest"`, or custom channel URL.
  - `sdk_version`: Windows SDK build number (e.g. `"26100"`); defaults to the latest SDK in the channel.
  - `target`: target architecture (`"x64"` or `"arm64"`); defaults to host architecture.
  - Removes `vctip.exe` after extraction so background telemetry processes cannot lock `payload/` during uninstall/reinstall.

## Repository Layout

```text
.
├── metadata.lua                     # vfox plugin metadata
├── bb.edn                           # Babashka paths & tasks (lint, fmt, fmt-fix, test, check)
├── examples/
│   └── mise.toml                    # Complete declarative toolchain example
├── hooks/
│   ├── backend_list_versions.lua    # Cold path -> bb_shim
│   ├── backend_install.lua          # Cold path -> bb_shim
│   └── backend_exec_env.lua         # Hot path -> pure Lua reader for mise-env.json
├── lib/
│   └── bb_shim.lua                  # bb.exe discovery, env-JSON transport, progress logging
├── resources/
│   ├── sync_updates_ids.xml         # Cached UpdateIDs block for FE3 SyncUpdates SOAP calls
│   ├── ms-root-2011.pem             # Fallback public MS Root CA 2011 certificate
│   └── ms-update-secure-ca21.pem    # Fallback public MS Update Secure Server CA 2.1 (exp. 2027-06-21)
├── src/winpkg/
│   ├── core.clj                     # CLI dispatcher, mise-env.json writer, check_exe verification
│   ├── tls.clj                      # Composite X509ExtendedTrustManager (JVM + Windows-ROOT + PEM)
│   ├── zip_range.clj                # HTTP Range ZIP/ZIP64 reader, ZipFile unpacker, SHA-256 downloader
│   ├── msi.clj                      # CAB ref scanner, msiexec /a wrapper, VSIX unpacker
│   ├── vs_manifest.clj              # VS channel/vsman fetcher, SDK/MSVC indexers, temp-merge pipeline
│   └── providers/
│       ├── store.clj                # Microsoft Store Edge + FE3 SOAP provider
│       ├── winget.clj               # microsoft/winget-pkgs manifest provider
│       ├── sdk.clj                  # Windows SDK Debuggers & WPT provider
│       └── msvc.clj                 # Portable MSVC + minimal Windows SDK provider
└── test/winpkg/
    ├── core_test.clj
    ├── msi_test.clj
    ├── store_test.clj
    ├── tls_test.clj
    ├── vs_manifest_test.clj
    ├── winget_test.clj
    └── zip_range_test.clj
```

## Development & Testing

Run the full quality gate (`clj-kondo` lint + `cljfmt` check + unit tests):

```sh
bb check
```

Individual tasks:

```sh
bb test       # Run all unit tests (no network required)
bb lint       # clj-kondo with fail-level warning
bb fmt        # Check formatting
bb fmt-fix    # Auto-format src/ and test/
```

For isolated live testing without touching your global Mise config or installs:

```sh
mise plugins link vfox-backend:winpkg .
MISE_GLOBAL_CONFIG_FILE=NUL MISE_DATA_DIR="C:/temp/winpkg-probe/.mise-data" mise ls-remote winpkg:winget/Microsoft.WinDbg
MISE_GLOBAL_CONFIG_FILE=NUL MISE_DATA_DIR="C:/temp/winpkg-probe/.mise-data" mise install winpkg:winget/Microsoft.WinDbg@1.2612.1001.0
```

## Known Limits & Maintenance Notes

- **Microsoft Store FE3 API (`store/`):** Uses an undocumented SOAP endpoint (`fe3.delivery.mp.microsoft.com`) and only works for free, unencrypted packages (`.appxbundle`/`.msixbundle`, not `.emsixbundle`). Microsoft Store does not archive previous versions; use `winget/` when strict historical version pinning is required.
- **Bundled fallback CA expiry (`tls.clj`):** While `Windows-ROOT` handles trust natively on Windows, the fallback intermediate certificate `resources/ms-update-secure-ca21.pem` expires on **2027-06-21**. `test/winpkg/tls_test.clj` checks certificate validity on every `bb check` run so expiry is caught immediately.
- **Tools requiring elevation at runtime:** All packages install without UAC, but individual tools with `requireAdministrator` embedded in their own manifest (such as `gflags.exe`) still require an elevated shell or `gsudo` when executed.

## License

MIT — see [LICENSE](LICENSE).