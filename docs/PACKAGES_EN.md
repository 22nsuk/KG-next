# Package Overview

> **KG-next:** Check [KG-next Releases](https://github.com/22nsuk/KG-next/releases) for the files actually published.
> If a package is unavailable, build from source using the [main Korean README](../README.md). The inherited upstream package descriptions below are not evidence that KG-next ships every listed package or has completed the same platform acceptance.

This document answers three practical questions:

1. which package types are currently recommended in public releases
2. what each package includes
3. which one a regular user should download first

## Quick Answer First

This page describes the public release layout of the maintained `LizzieYzy Next` fork, not the older historical `lizzieyzy` release layout.

- Each release publishes 24 files: the release page centers on 12 stable first-download assets, plus 1 optional Windows NVIDIA CUDA 13.2 portable package, 2 optional TensorRT offline split volumes (with 3 README, manifest, and SHA-256 files), 5 Windows experimental portable packages, and 1 Windows portable app-update package
- On Windows, the default recommendation is now `portable.zip`
- RTX 20/30/40/50 NVIDIA users should start with `windows-x64-nvidia-cuda12-portable.zip`
- AMD, Intel, and older NVIDIA users should choose `windows-x64-opencl-portable.zip`
- PCs without a suitable GPU, or where GPU builds cannot start, should use the `windows-x64-cpu-portable.zip` CPU compatibility build
- If OpenCL behaves poorly, switch to `windows-x64-cpu-portable.zip`
- RTX 20/30/40/50 NVIDIA users share the CUDA 12.8 `windows-x64-nvidia-cuda12-portable.zip`
- RTX 40/50 should use CUDA by default; TensorRT is an optional alternative for RTX 30 series and earlier
- Driver `570.65` or newer loads directly; `528.33–570.64` runs one lightweight real-inference probe; older drivers show an explicit repair state
- `KataGo Auto Setup` detects the local NVIDIA GPU / Compute Capability and shows recommended, try, not recommended, or unknown status before TensorRT install

### Embedded browser requirements and upgrades

Full Windows and macOS packages include JCEF 152.0.6 / Chromium 152.0.7977.83 for the matching CPU architecture. The embedded browser requires Windows 10+ or macOS 13+; see the [JCEF dependency notes](DEPENDENCY_UPGRADE.md) for the platform source.

Use a full package when moving from JCEF 127 to 152. `windows-x64-app-update.zip` replaces only the application JAR and launcher configuration and preserves JCEF, engines, weights, Java, readboard and user data. It is suitable only when the installation already has the matching JCEF runtime. Mixing the new JAR with an old runtime prevents embedded web pages from opening; KG-next does not automatically download missing browser runtimes.

## The 12 Stable Public Release Assets

| Package type | Typical filename | Best for |
| --- | --- | --- |
| Windows x64 NVIDIA CUDA portable | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-portable.zip` | Recommended for RTX 20/30/40/50 NVIDIA users |
| Windows x64 NVIDIA CUDA installer | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-installer.exe` | RTX 20/30/40/50 NVIDIA users who prefer an installer |
| Windows x64 OpenCL portable | `KG-next-<date>.<N>-windows-x64-opencl-portable.zip` | AMD, Intel, and older NVIDIA GPUs |
| Windows x64 OpenCL installer | `KG-next-<date>.<N>-windows-x64-opencl-installer.exe` | OpenCL users who prefer an installer |
| Windows x64 CPU fallback portable | `KG-next-<date>.<N>-windows-x64-cpu-portable.zip` | PCs without a suitable GPU or when GPU builds cannot start |
| Windows x64 CPU fallback installer | `KG-next-<date>.<N>-windows-x64-cpu-installer.exe` | CPU fallback with installer flow |
| Windows x64 no-engine portable | `KG-next-<date>.<N>-windows-x64-without-engine-portable.zip` | Custom KataGo setup |
| Windows x64 no-engine installer | `KG-next-<date>.<N>-windows-x64-without-engine-installer.exe` | Users who want installer flow with their own engine |
| macOS Apple Silicon bundle | `KG-next-<date>.<N>-macos-arm64-metal.dmg` | M-series Macs |
| Linux x64 bundle | `KG-next-<date>.<N>-linux-x64-cpu.zip` | Linux desktop users |
| Linux x64 OpenCL bundle | `KG-next-<date>.<N>-linux-x64-opencl.zip` | Linux users with AMD/Intel GPUs |
| Linux x64 NVIDIA CUDA bundle | `KG-next-<date>.<N>-linux-x64-nvidia-cuda12.zip` | Linux users with NVIDIA GPUs |

Notes:

- New filenames begin with `KG-next-<date>.<N>-`. Take `<date>.<N>` from the release tag by dropping `next-`; `<N>` is the release number for that day. For example, assets for a tag of `next-2026-12-08.1` would begin with `KG-next-2026-12-08.1-`. `next-2026-12-07.2` and earlier releases keep old names such as `<date>-windows64.…`.
- The maintained public release page keeps these 12 stable user-facing assets as the main list. The other files are the optional CUDA 13.2 package, the TensorRT split volumes and their verification files, the experimental packages below, and `windows-x64-app-update.zip`.
- `KG-next-<date>.<N>-windows-x64-nvidia-cuda13-portable.zip` is optional and portable-only. It carries its own CUDA 13.2 + cuDNN 9.24 runtime and needs an NVIDIA driver that supports CUDA 13.2; the CUDA 12.8 package above remains the main NVIDIA choice.
- Windows x64 is portable-first, with matching installers kept as optional alternatives.
- Older tags may still show compatibility zips, but those are now historical layouts.

### Windows experimental portable packages

These packages are outside the 12 stable recommendations and are published for matching-hardware validation:

| Package | Intended hardware |
| --- | --- |
| `KG-next-<date>.<N>-windows-x64-experimental-openvino-portable.zip` | Intel GPU (integrated or discrete) or a supported Intel NPU |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx103x-portable.zip` | AMD RDNA2 |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx110x-portable.zip` | AMD RDNA3 desktop GPU |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx1151-portable.zip` | AMD RDNA3.5 |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx120x-portable.zip` | AMD RDNA4 |

Each experimental package contains project-built KataGo v1.18.2, the B11 default weight, Java, and the application components. CI verifies asset integrity and launch structure; real performance and compatibility remain subject to reports from matching hardware.

ROCm experimental packages contain long internal paths. Move the zip to a short folder such as `C:\KG` before extracting it; Extract All inside Downloads can exceed the 260-character Windows path limit and fail.

## What Each Package Includes

| Package | Java | KataGo | Weight | How you start it |
| --- | --- | --- | --- | --- |
| `windows-x64-opencl-portable.zip` | Bundled | Bundled | Bundled | Unzip and run `KG-next OpenCL.exe` |
| `windows-x64-opencl-installer.exe` | Bundled | Bundled | Bundled | Install, then launch from Start Menu or desktop |
| `windows-x64-cpu-portable.zip` | Bundled | Bundled | Bundled | Unzip and run `KG-next.exe` |
| `windows-x64-cpu-installer.exe` | Bundled | Bundled | Bundled | Install, then launch from Start Menu or desktop |
| `windows-x64-nvidia-cuda12-portable.zip` | Bundled | Bundled | Bundled | Unzip and run `KG-next NVIDIA.exe` |
| `windows-x64-nvidia-cuda12-installer.exe` | Bundled | Bundled | Bundled | Install, then launch `KG-next NVIDIA` |
| `windows-x64-nvidia-cuda13-portable.zip` | Bundled | Bundled | Bundled | Unzip and run `KG-next NVIDIA CUDA13.exe` |
| `windows-x64-without-engine-portable.zip` | Bundled | Not bundled | Not bundled | Unzip and run `KG-next.exe` |
| `windows-x64-without-engine-installer.exe` | Bundled | Not bundled | Not bundled | Install, then launch from Start Menu or desktop |
| `macos-arm64-metal.dmg` | App runtime | Bundled | Bundled | Follow the installer artwork, drag to Applications, then eject the DMG |
| `linux-x64-cpu.zip` | Bundled | Bundled | Bundled | Run `start-linux64.sh` |
| `linux-x64-opencl.zip` | Bundled | Bundled | Bundled | Run `start-linux64.sh` |
| `linux-x64-nvidia-cuda12.zip` | Bundled | Bundled | Bundled | Run `start-linux64.sh` |

## Simple Download Advice

If you just want the shortest path:

- Windows with an RTX 20/30/40/50 NVIDIA GPU: choose the unified `windows-x64-nvidia-cuda12-portable.zip`
- Windows with an AMD, Intel, or older NVIDIA GPU: choose `windows-x64-opencl-portable.zip`
- Windows without a suitable GPU, or when CUDA/OpenCL cannot start: choose `windows-x64-cpu-portable.zip`
- macOS: choose `macos-arm64-metal.dmg` (Apple Silicon only)
- Linux: choose `linux-x64-cpu.zip`

If you already manage engines manually:

- Windows: choose `windows-x64-without-engine-portable.zip` if you do not want installation, or `windows-x64-without-engine-installer.exe` if you do
- macOS / Linux: you can still start from the standard bundle and point the app to your own engine later

## Why Windows Is Portable-First Now

Because regular users typically need this path:

1. download the app
2. unzip and run immediately
3. keep the option to install only if they want it
4. avoid manual Java setup
5. let first launch auto-configure bundled KataGo when possible

Installers still exist, but they are now secondary to the portable flow.

## Bundled Engine Details

Current bundled defaults:

- KataGo reports `v1.18.2`, except the 2 Windows NVIDIA targets, which report `v1.19.0`. All 15 platform/backend targets are built by this project, not taken from official releases: 13 from merged upstream commit `47aadc08518b3e121f22539796c911002f699584`, and the 2 Windows NVIDIA targets (CUDA 12.8 and CUDA 13.2) from `22nsuk/KataGo` commit `c30ddaf3d426056ebe10f26708a615c96ed75ba4`. Linux NVIDIA remains on CUDA `12.1` for runtime compatibility
- Downloads, full packages, and on-demand repair use the same SHA-256-pinned artifacts, never an old-engine fallback. See each archive's `source-release.json` and [source-build documentation](KATAGO_SOURCE_BUILD.md) for provenance, compilers, dependencies, and actual hardware acceptance
- Default weight: official flagship B11 Transformer `kata1-tf3-b11c768-s12652M-d6659M.bin.gz`, shown as “Transformer B11 · 2026-12-03”
- Default weight size: `262,042,114` bytes (about 250 MiB), SHA-256: `cd572caa3b23b68dc3c13ca516642855e600e8c43679b30c3a791db6e31be6a5`
- B11 makes stronger individual evaluations and performs better in complex positions, but search can be slower; B10 remains available as an on-demand speed-first model and is not duplicated in full packages
- The single Windows NVIDIA package uses CUDA `12.8` + cuDNN `9.8` for RTX 20/30/40/50; separate `nvidia50` assets are no longer published
- Windows NVIDIA runtimes include matching NVRTC compiler and builtins; release audits verify exact DLLs, official asset hashes, and manifest records
- Driver `570.65` or newer loads directly; `528.33–570.64` runs one lightweight real-inference probe; older drivers show an explicit repair state without silently changing backends
- Transformer performs best through CUDA or Metal; OpenCL remains fully offline-capable but is normally slower
- `windows-x64-app-update.zip` contains no engine or weight. Same-tree focus requires a new full package or a `focus`-capable engine. Unsupported engines keep ordinary analysis; focus stays unavailable without starting a second engine or switching to the old protocol. An installed TensorRT engine keeps the CUDA companion AI Coach loads: the previous Windows NVIDIA release's companion still runs and is replaced by the current one on the next TensorRT repair or reinstall in `KataGo Auto Setup`; an older companion needs that repair first, and until then the TensorRT engine itself does not start either unless the engine list has another bundled CUDA engine
- Full-bundle migration changes only managed engines still using the old bundled `zhizi 28B` / `default.bin.gz`; custom weights, remote compute, and startup modes are preserved
- Optional TensorRT: RTX 30 series and earlier (RTX 20, GTX 16, and RTX 30) users may install it on demand from `KataGo Auto Setup`; RTX 40/50 should prefer CUDA. Compare measured local speeds. Offline users may download every Release split plus its README, manifest, and SHA-256 file, then extract from `.001`
- The TensorRT runtime archive is pinned to SHA-256 `c2758eb60191f01a47b24f54700e5463f577ebe129cd18fe835d0aa9f1e1a16d`. TensorRT remains the main analysis backend, while a lightweight bundled CUDA companion loads HumanSL for AI Coach; preparation temporarily releases foreground GPU analysis and an idempotent lease restores only the captured engine when it is still current
- Legacy `nvidia50-cuda` configurations remain recognized, while new downloads use the unified `windows-x64-nvidia-cuda12` CUDA package
- The TensorRT install UI uses `nvidia-smi` to detect the local NVIDIA GPU, with a lightweight model-name fallback when Compute Capability is unavailable

Paths:

- Windows / Linux bundles: `Lizzieyzy/weights/default.bin.gz`
- macOS bundles: `KG-next.app/Contents/app/weights/default.bin.gz`

## Bundled Board Sync Helper

- Windows full packages pin [qiyi71w/readboard v3.2.0](https://github.com/qiyi71w/readboard/releases/tag/v3.2.0), asset `readboard-webview2-v3.2.0.zip`, SHA-256 `6abb1c2764fe14f72f77a2444d314e037d1d1e95c6c95974cd6c9c67de6e9512`.
- The complete upstream directory is included at `KG-next/app/readboard/` (the application directory name varies by backend): executable, self-contained .NET runtime, OpenCV, WebView UI, fonts and four languages including Korean. The executable retains its original bytes and requests normal user privileges (`asInvoker`).
- ReadBoard requires Windows 10 1809 (build 17763) or later, or Windows 11, and WebView2 Evergreen Runtime 123.0.2420.47 or later. Its shared browser runtime is a separate prerequisite; no separate .NET installation is needed. If WebView2 is missing or outdated, ReadBoard offers its official download page and Retry. Before offline use, install Microsoft's [Evergreen Standalone Installer (x64)](https://developer.microsoft.com/microsoft-edge/webview2/#download).
- `windows-x64-app-update.zip` preserves the installed ReadBoard version. **Use a new full package to move from 3.0.6.** Its updater cannot host-install the WebView2 asset and instead opens the release page for manual download. Exit both KG-next and ReadBoard, back up any existing `config.readboard.json`, `config_readboard.txt` and `config_readboard_others.txt` from the old `app/readboard/` (or legacy `readboard/`), and restore those settings into the new package's `app/readboard/`. ReadBoard owns settings migration.
- For helper versions that support hosted WebView2 updates, KG-next confirms helper exit before preserving those three settings files and replacing the directory. Directory replacement failures retain the existing rollback path; a later helper startup failure is reported without an automatic rollback.
- The native board-sync entry and line protocol remain unchanged. The retired simplified Java helper is not bundled.

## How To Read Old Versus New Release Layouts

From the new maintained releases onward:

- the main Windows x64 package is `portable.zip`
- Windows x64 exposes OpenCL, CPU fallback, and unified NVIDIA CUDA variants in both portable and installer forms
- the Windows x64 no-engine option now has both an installer and a portable `.zip`
- the public release page keeps the 12 stable first-download assets above as the main list, plus 1 optional CUDA 13.2 portable package, 5 experimental Windows portable packages, and the Windows app-update zip; TensorRT uses in-app installation by default, while an optional split offline package and its verification metadata remain Release assets
- older compatibility zips now stay in historical tags instead of the main recommendation area

## Related Docs

- [Installation Guide](INSTALL_EN.md)
- [Troubleshooting](TROUBLESHOOTING_EN.md)
- [Tested Platforms](TESTED_PLATFORMS.md)
- [Release Checklist](RELEASE_CHECKLIST.md)
- [Chinese README](../README_ZH_CN.md)
