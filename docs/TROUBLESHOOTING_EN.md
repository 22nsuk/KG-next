# Troubleshooting

## 1. The app does not open

Check these first:

- the package matches your platform
- the package was fully extracted or installed
- your OS security policy is not blocking first launch

### Windows

- Installer build: rerun `windows-x64-cpu-installer.exe`
- NVIDIA CUDA bundle: RTX 20/30/40/50 all use the unified `windows-x64-nvidia-cuda12-installer.exe` or `windows-x64-nvidia-cuda12-portable.zip`; do not use the separate `nvidia50` package from an old tag
- Driver `570.65` or newer loads directly; `528.33–570.64` runs one lightweight real-inference probe; older drivers show a repair state. RTX 40/50 default to CUDA, while RTX 30 series and earlier may optionally install TensorRT in `KataGo Auto Setup`
- Portable build: make sure you are launching `KG-next.exe`
- The current public release should not require `.bat` launchers for the main Windows path

### macOS

If Gatekeeper blocks the app:

1. try opening it once
2. go to `System Settings -> Privacy & Security`
3. click `Open Anyway`
4. launch it again

### Linux

Start it from a terminal first:

```bash
chmod +x start-linux64.sh
./start-linux64.sh
```

That is the fastest way to see Java, permission, or library errors.

## 2. First launch did not auto-configure the engine

The maintained fork tries to auto-detect:

- bundled KataGo
- the default weight
- bundled config files

If auto setup fails:

1. confirm you downloaded a bundled-engine package (`cpu`, `opencl`, or `nvidia` in the file name, not `without-engine`)
2. confirm `weights/default.bin.gz` is still present
3. confirm `engines/katago/` was not removed
4. relaunch the app once

Only switch to manual configuration after that.

## 3. Fox sync returned no games

Check these first:

- you entered the correct **Fox nickname**
- the account really has recent public games
- there is no temporary network issue

Notes:

- the maintained fork now defaults to **nickname search** and resolves the account automatically
- if the nickname is wrong, the account lookup can fail
- an empty result is normal if the account has no recent public games

## 4. I want to replace the bundled weight

You can replace the default weight file directly, but keep the filename and location consistent.

Default locations:

- Windows / Linux: `Lizzieyzy/weights/default.bin.gz`
- macOS: `KG-next.app/Contents/app/weights/default.bin.gz`

The main window and Auto Setup read the internal model name from the current weight header. Native KataGo `.bin`, `.bin.gz`, `.txt`, and `.txt.gz` files are supported, including files renamed to `default.bin.gz`. Unlisted Transformer versions keep their full internal names; unreadable headers fall back to the filename. The name supplies display metadata and compatibility hints for recognized naming conventions, not an integrity check. KataGo still determines whether the model can load. Download SHA-256 verification is unchanged.

If the app stops starting after the change, restore the original weight first to confirm whether the new weight file is the problem.

## 5. I want to use my own engine instead of bundled KataGo

Recommended path:

- Windows: choose `windows-x64-without-engine-portable.zip`
- macOS / Linux: keep using the current main bundle and point the app to your own KataGo in settings

If you only want to replace the weight, you can usually keep the bundled KataGo.

You can rename managed KataGo profiles in engine settings. Restarts and Auto Setup preserve their names, identities, selected models (including explicitly selected older models), board settings and preload choices. CUDA12 and CUDA13 profiles remain separate when applying or reusing a model. Replacing `default.bin.gz` at the same path changes model information, not entry ownership.

When moving a portable package, move the complete folder, including `app` and `user-data`. Every managed profile is reconnected to matching engine, model and config files that exist in the new location, including downloaded models under `user-data/weights`; external files retain their original paths. User-edited engine commands, Java SSH settings and customized independent analysis commands are preserved. A complete package still recreates its bundled default entry when needed.

If a selected model is missing from both locations, or files required by an old local Java launcher are missing, the existing bundled-resource recovery can still apply.

Legacy entries are migrated when their bundled ownership can be established. The recognized legacy `KataGo Bundled` / `KataGo Auto Setup` pair can still be deduplicated. Already-renamed legacy entries pointing to another complete package and other historical duplicates are not merged by guesswork.

## 6. Turning off the CUTLASS fused FFN kernel (NVIDIA CUDA)

The bundled CUDA engine can run transformer models with a CUTLASS fused FFN kernel. KataGo turns it on by itself on RTX 30 series or newer GPUs (compute capability 8.0+) when the model runs in FP16. If an engine with a transformer model stops starting, gives clearly abnormal results, or gets slower on your GPU after an update, you can turn the kernel off:

1. Open **KataGo Auto Setup → NVIDIA GPU speed** and clear **Use CUTLASS fused FFN** under **CUDA kernel options**.
2. Restart the engine. The setting applies from the next engine start.

Details:

- KG-next then adds `cudaUseFusedFFN=false` to the `-override-config` of bundled CUDA launches only: the main engine, the analysis engine, the AI coach (including its CUDA companion when TensorRT is active), benchmarks and the CUDA compatibility check. TensorRT, OpenCL, Metal and your own engines are not changed, and neither is KataGo contribution.
- The setting overrides a `cudaUseFusedFFN` value in the `.cfg` file. A `cudaUseFusedFFN` value you typed into the engine command takes precedence over the setting. KataGo matches keys exactly, so it must be spelled `cudaUseFusedFFN`. The CUDA compatibility check runs with the same value as the engine.
- With the box checked (the default), KG-next adds nothing and the engine keeps its own default (`auto`). KG-next never forces the kernel on, because `cudaUseFusedFFN=true` stops an engine without the kernel, or a GPU below compute capability 8.0, from starting.
- Turning the kernel off costs some speed. On one RTX 4090 with the default b11c768 model (CUDA 12.8 and 13.2, 16–44 search threads, two runs each), search was about 4–7% slower with the kernel off. Other GPUs and models will differ, so keep it on unless you need to turn it off.
- Saved benchmark GPU settings and measured tuning were measured with the other kernel, so they stop applying after a change. Engine settings and the benchmark page show that the environment changed; benchmark again.
- The analysis engine prints its KataGo startup lines to the GTP console, where they look like errors. `Cuda backend: using CUTLASS fused FFN kernel` is one of them; it is information only, and it no longer appears after the kernel is turned off. With the bundled `gtp.cfg`, the main GTP engine writes this line only to KataGo's own log files (`gtp_logs`).
- The diagnostics package records the setting as `katago-cuda-fused-ffn-disabled`.

## 7. What should I include in a bug report

The most useful items are:

- the release asset filename
- your OS and version
- whether you used a bundled-engine package such as `cpu`, `opencl`, or `nvidia-cuda12`, or the `without-engine` package
- a full screenshot or exact reproduction steps

If the app can start, open **Help → Diagnostics and Logs → Export package** and attach the ZIP to the issue. The package is privacy-sanitized. If the app cannot start, attach `logs/app.log`, and `logs/crash.log` if present.

Related docs:

- [Installation Guide](INSTALL_EN.md)
- [Package Overview](PACKAGES_EN.md)
- [GitHub Issues](https://github.com/22nsuk/KG-next/issues)
