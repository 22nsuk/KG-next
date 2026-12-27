# Installation Guide

This guide answers four practical questions:

1. which package to download
2. how to launch it after installation
3. whether first launch auto-configures the engine
4. how to fetch Fox games by nickname

## Quick Answer First

This installation guide is for the actively maintained `KG-next` fork, which is the practical `LizzieYzy replacement / maintained fork` many users are actually looking for.

- If you want a portable Windows `KataGo review software` package, start with `windows-x64-opencl-portable.zip`
- If you are looking for a maintained `LizzieYzy` build that still works, this is the project to check first
- If you want to enter a `Fox nickname`, fetch games, and review them right away, the maintained fork already supports that flow
- If you are worried about first-launch setup, the recommended bundles already include KataGo and a default weight
- If you care about board sync, the Windows release packages now include native `readboard.exe`; the app keeps a single board-sync entry for that native tool, so you do not need a separate repo first

## Pick The Right Package

The embedded browser uses JCEF 152.0.6 / Chromium 152.0.7977.83 and requires Windows 10+ or macOS 13+. Full Windows and macOS packages include the matching browser runtime; see the [JCEF dependency and upgrade notes](DEPENDENCY_UPGRADE.md).

**Use a new full package when upgrading from a JCEF 127 package.** `windows-x64-app-update.zip` contains only the application JAR and launcher configuration, so it is suitable only when the installation already has the same JCEF runtime. Replacing the JAR while keeping the old browser runtime prevents embedded web pages from opening. The app does not download a replacement runtime automatically.

Windows full packages also include **ReadBoard 3.2.0** and its self-contained .NET runtime. Board sync requires **Windows 10 version 1809 (build 17763) or later, or Windows 11**, plus **Microsoft Edge WebView2 Evergreen Runtime 123.0.2420.47 or later**. The shared WebView2 browser runtime is not bundled. ReadBoard provides an official download link and Retry when it is missing or outdated. For an offline PC, install the **Evergreen Standalone Installer (x64)** from [Microsoft's download page](https://developer.microsoft.com/microsoft-edge/webview2/#download) before use. See the [bundled helper and upgrade notes](PACKAGES_EN.md#bundled-board-sync-helper).

| Platform | Recommended package | Bundled Java | Bundled KataGo | Best for |
| --- | --- | --- | --- | --- |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-opencl-portable.zip` | Yes | Yes | Main recommendation for regular users, unzip and run |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-opencl-installer.exe` | Yes | Yes | OpenCL users who prefer the installer flow |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-cpu-portable.zip` | Yes | Yes | CPU fallback when OpenCL behaves badly |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-cpu-installer.exe` | Yes | Yes | CPU fallback with an installer |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-portable.zip` | Yes | Yes | RTX 20/30/40/50 NVIDIA users, no installer |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-installer.exe` | Yes | Yes | RTX 20/30/40/50 NVIDIA users who prefer an installer |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-without-engine-portable.zip` | Yes | No | Custom engine setup without installation |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-without-engine-installer.exe` | Yes | No | Installer flow with your own engine |
| macOS Apple Silicon | `KG-next-<date>.<N>-macos-arm64-metal.dmg` | App runtime | Yes | M-series Macs |
| Linux x64 | `KG-next-<date>.<N>-linux-x64-cpu.zip` | Yes | Yes | Linux desktop users |
| Linux x64 | `KG-next-<date>.<N>-linux-x64-opencl.zip` | Yes | Yes | Linux users with AMD/Intel GPUs |
| Linux x64 | `KG-next-<date>.<N>-linux-x64-nvidia-cuda12.zip` | Yes | Yes | Linux users with NVIDIA GPUs |

Quick rule:

- choose `windows-x64-opencl-portable.zip` if you want the shortest path
- choose `windows-x64-cpu-portable.zip` if OpenCL behaves badly on your PC
- choose the single `windows-x64-nvidia-cuda12-portable.zip` for RTX 20/30/40/50 NVIDIA GPUs
- use CUDA by default on RTX 40/50; TensorRT is an optional on-demand alternative for RTX 30 series and earlier
- `KataGo Auto Setup` detects the NVIDIA GPU / Compute Capability before recommending TensorRT
- driver `570.65` or newer loads directly; `528.33` through `570.64` runs one lightweight real-inference probe on first use; older drivers show an explicit repair state
- NVIDIA cards older than GTX 10 series should prefer the OpenCL package
- choose `windows-x64-without-engine-portable.zip` or `windows-x64-without-engine-installer.exe` on Windows if you plan to manage the engine yourself
- on Windows, regular users should start with the portable build and only switch to the installer if they want that flow

### Legacy tag note

Some older tags still show transitional names. `next-2026-12-07.2` and earlier tags use old file names such as `<date>-windows64.nvidia.portable.zip`; later releases use names such as `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-portable.zip`. The current maintained release centers on 12 stable first-download assets: 8 Windows, 1 macOS, and 3 Linux packages. Five Windows experimental portable packages cover OpenVINO and four AMD ROCm architecture families. In-app installation is the regular TensorRT path; the Release also retains an optional offline split package with its README, manifest, and checksum file.

### Windows experimental backends

These portable-only packages do not replace the stable packages above:

| Experimental package | Intended hardware |
| --- | --- |
| `KG-next-<date>.<N>-windows-x64-experimental-openvino-portable.zip` | Intel GPU (integrated or discrete) or a supported Intel NPU |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx103x-portable.zip` | AMD RDNA2 |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx110x-portable.zip` | AMD RDNA3 desktop GPU |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx1151-portable.zip` | AMD RDNA3.5 |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx120x-portable.zip` | AMD RDNA4 |

The app labels these backends experimental. Use the stable OpenCL package if the matching experimental backend is not compatible with your hardware.

The OpenVINO package starts on the Intel GPU. To use the NPU, install `OpenVINO (Intel NPU)` under the experimental backends in `KataGo Auto Setup`.

There is no DirectML package. If OpenCL does not work on your GPU, choose DirectML under the experimental backends in `KataGo Auto Setup`; the app downloads the same engine.

ROCm experimental packages contain long internal paths. Move the zip to a short folder such as `C:\KG` before extracting it; Extract All inside Downloads can exceed the 260-character Windows path limit and fail.

## Windows

### Windows x64 OpenCL portable build

1. Download `windows-x64-opencl-portable.zip`.
2. Extract it to a normal folder.
3. Open the extracted folder.
4. Run `KG-next OpenCL.exe`.

This is now the primary Windows path for regular users.
The OpenCL bundle can also open `KataGo Auto Setup` and run `Smart Optimize` to write a better thread setting automatically.

### Windows x64 OpenCL installer

If you prefer the installer flow:

1. Download `windows-x64-opencl-installer.exe`.
2. Double-click the installer.
3. Follow the setup wizard.
4. Launch the app from the Start Menu or desktop shortcut.

### Windows x64 CPU fallback

If OpenCL behaves badly on your PC:

1. Download `windows-x64-cpu-portable.zip`.
2. Extract it and run `KG-next.exe`.
3. If you prefer the installer flow, switch to `windows-x64-cpu-installer.exe`.

### Windows x64 NVIDIA bundle

If your PC has an NVIDIA GPU and you want higher analysis speed:

1. Download `windows-x64-nvidia-cuda12-portable.zip`.
2. Extract it.
3. Run `KG-next NVIDIA.exe`.
4. On first launch, the app automatically prepares the required official NVIDIA runtime files in your user folder.

If you prefer the installer flow:

1. Download `windows-x64-nvidia-cuda12-installer.exe`.
2. Double-click the installer.
3. Finish setup and launch `KG-next NVIDIA`.

This bundle ships with the official KataGo CUDA Windows build. If you want to tune speed further, open `KataGo Auto Setup` once and run `Smart Optimize` to apply a benchmark-based thread setting automatically. If you are not sure whether your PC has an NVIDIA GPU, use the regular `windows-x64-opencl-portable.zip` instead.

### Unified NVIDIA CUDA and optional TensorRT

RTX 20/30/40/50 users all download `windows-x64-nvidia-cuda12-portable.zip` and run `KG-next NVIDIA.exe`; use the matching installer only when you prefer that flow. The package uses CUDA 12.8 + cuDNN 9.8, and CUDA is the default recommendation for RTX 40/50.

TensorRT is no longer a huge standalone package recommended to regular users. RTX 30 series and earlier users may open `KataGo Auto Setup` and choose `Install TensorRT acceleration` as an optional alternative. The install UI detects the local NVIDIA GPU / Compute Capability and shows recommended, try, not recommended, or unknown status. The app downloads and verifies files from official KataGo / NVIDIA sources only; nothing is downloaded unless the user starts installation. Fully offline users can download every `.7z.00N` split asset, verify the matching README, manifest, and SHA-256 file, and extract from `.001`.

### Windows x64 no-engine build

If you want your own engine without installation:

1. Download `windows-x64-without-engine-portable.zip`.
2. Extract it and run `KG-next.exe`.
3. This package includes the application runtime but not KataGo.
4. Configure your own engine after launch.

If you prefer the installer flow:

1. Download `windows-x64-without-engine-installer.exe`.
2. Double-click the installer.
3. Finish setup and launch `KG-next`.
4. Configure your own engine after launch.

## macOS

### Pick the correct chip build

- Apple Silicon: `macos-arm64-metal.dmg`
- Intel: KG-next does not provide an Intel Mac package; see [README.md](../README.md)

### Installation steps

1. Open the correct `.dmg`.
2. Confirm that the chip label in the top-right corner matches your Mac.
3. Follow the arrow and drag `KG-next.app` onto the `Applications` folder.
4. Wait for the copy to finish, then eject the `KG-next - Apple Silicon` installer disk in Finder.
5. Open Finder's `Applications` folder and launch `KG-next` from there.

Do not launch the app directly from the installer disk. That only runs the temporary
copy mounted from the DMG and does not install the app.

### If Gatekeeper blocks first launch

KG-next releases are not signed with an Apple Developer ID or notarized: the repository has no
Apple Developer credentials, so the release workflow skips that step and the app carries only an
ad-hoc signature. macOS may therefore block the first launch. To open the app:

1. try opening the app once
2. go to `System Settings -> Privacy & Security`
3. click `Open Anyway`
4. launch the app again

## Linux

1. Download `linux-x64-cpu.zip`.
2. Extract it to a writable folder.
3. Start it from a terminal:

```bash
chmod +x start-linux64.sh
./start-linux64.sh
```

If double-click launch does nothing in your desktop environment, launching from a terminal is the fastest way to see the error.

## What First Launch Does Now

The maintained fork now tries to handle the common setup work automatically:

- detect bundled KataGo binaries, configs, and default weight
- write a usable default engine configuration
- offer a guided path to download a recommended official weight if needed
- fall back to manual setup only when auto setup still cannot produce a working configuration

That means most users of a bundled-engine package (`cpu`, `opencl`, `nvidia-cuda12`, and so on) should not need manual engine setup on day one.

## Fox Sync

1. Launch the app.
2. Open **Fox Kifu (search by nickname)**.
3. Enter a Fox nickname.
4. The app resolves the account automatically and fetches recent public games.

Notes:

- you do not need to know the numeric account ID first
- if the nickname is wrong, the account lookup can fail
- an empty result is normal if the account has no recent public games

## Bundled Engine Paths

- Windows / Linux bundles: `Lizzieyzy/weights/default.bin.gz`
- macOS bundles: `KG-next.app/Contents/app/weights/default.bin.gz`
- macOS engine directory: `KG-next.app/Contents/app/engines/katago/`

Current bundled defaults:

- KataGo reports `v1.19.0` for the Windows NVIDIA engines and `v1.18.2` for all others. Every engine is built by this project, not taken from an official release: the Windows NVIDIA engines from `22nsuk/KataGo` commit `c30ddaf3d426056ebe10f26708a615c96ed75ba4`, all others from merged upstream commit `47aadc08518b3e121f22539796c911002f699584`. Full packages include same-tree focus support; core updates contain no engine
- Weight: official flagship B11 Transformer `kata1-tf3-b11c768-s12652M-d6659M.bin.gz` (shown as “Transformer B11 · 2026-12-03”, `262,042,114` bytes, about 250 MiB)
- B11 makes stronger individual evaluations and handles complex positions better, but search can be slower; users who prioritize throughput can download and switch to B10 in `KataGo Auto Setup`
- Upgrading an older full bundle requires the latest full package; `windows-x64-app-update.zip` does not contain the new engine or weight

## Need More Help

- [Package Overview](PACKAGES_EN.md)
- [Troubleshooting](TROUBLESHOOTING_EN.md)
- [Tested Platforms](TESTED_PLATFORMS.md)
