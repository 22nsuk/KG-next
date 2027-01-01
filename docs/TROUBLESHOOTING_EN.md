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
- Turning the kernel off costs some speed. On one RTX 4090 with the earlier default model `kata1-tf3-b11c768-s12382M-d6533M` (CUDA 12.8 and 13.2, 16–44 search threads, two runs each), search was about 4–7% slower with the kernel off. Other GPUs and models will differ, so keep it on unless you need to turn it off.
- Saved benchmark GPU settings and measured tuning were measured with the other kernel, so they stop applying after a change. Engine settings and the benchmark page show that the environment changed; benchmark again.
- The analysis engine prints its KataGo startup lines to the GTP console, where they look like errors. `Cuda backend: using CUTLASS fused FFN kernel` is one of them; it is information only, and it no longer appears after the kernel is turned off. With the bundled `gtp.cfg`, the main GTP engine writes this line only to KataGo's own log files (`gtp_logs`).
- The diagnostics package records the setting as `katago-cuda-fused-ffn-disabled`.

## 7. Experimental INT8 kernels (NVIDIA CUDA)

The bundled CUDA engine can run transformer models with KataGo's INT8 kernels. They are faster but less accurate, so KG-next offers them as an experimental switch that is off by default:

1. Open **KataGo Auto Setup → NVIDIA GPU speed** and check **Experimental INT8 kernels (faster, less accurate)** under **CUDA kernel options**.
2. Restart the engine. The setting applies from the next engine start.

The status line under the box says whether the next engine start uses INT8 and, if not, why. **Check now / retry** checks again in the background.

When INT8 is used. KG-next adds `cudaUseInt8=true` only when every condition below holds; anything it cannot confirm keeps INT8 off:

- Windows with NVIDIA driver 616.92 or newer. This is the lowest version INT8 can be turned on with, not one confirmed to be free of failures (see the stability notes below).
- Every detected GPU is an RTX 40 series GPU (compute capability 8.9). Other GPUs have not been measured yet.
- A bundled engine with INT8. The measurements below are for the current one, KataGo fork `kg-next-c30ddaf3d426`. The one before it, `kg-next-a51f2e034a27`, which an app-only update keeps, has an earlier INT8 that is less accurate and does not run the b10 lightweight model. With older bundled engines the status line says that the engine use could not be confirmed.
- A transformer model that the INT8 kernels fit, such as the default b11c768 and the b10 lightweight model (32 channels per attention head). Models that do not fit keep running without INT8.
- CUDA graphs on, unless you use the graphs switch below.
- FP16 on (the default). KataGo runs INT8 only together with FP16; with `cudaUseFP16=false` in a `.cfg` file or the engine command, the INT8 check runs the same way, finds no INT8 and keeps it off.
- It applies to the main engine, the analysis engine and benchmarks. The AI coach, your own engines and KataGo contribution never use it.

KG-next confirms the engine and model with one short benchmark run (the INT8 check) and stores the result for that engine, model, config files (every `-config` in order and the files they `@include`), driver, GPUs, kernel switches and every `-override-config` value the engine is started with, exactly as it is passed, so later starts do not run it again. The check is passed those same values and sets only its own board, network buffer, search and log settings: it plays KataGo's 19x19 benchmark positions whatever board the engine plays, and leaves out search keys that need a human model. On Windows, KG-next reads each value as KataGo receives it from the Windows command line; if it cannot (for example, a double quote without its pair), it still passes the value unchanged and applies its other settings, such as the fused FFN switch, but that start runs without INT8.

Use the checkbox to control INT8. For bundled CUDA engines KG-next sends `cudaUseInt8=false` when the box is off, a check fails or the engine restarts after an INT8 error. This also keeps INT8 off for AI Coach and the GTP settings check in the engine manager. These launch settings take precedence over the engine default and the `.cfg` file. A value you type in the engine command takes priority on launch and bypasses the automatic checks and shutoff. The separate driver check always forces INT8 off. Leave INT8 out of contribution configs.

On Linux and macOS, if you enter just the engine name and `PATH` includes an executable bundled engine, KG-next selects the first executable in search order, even when it is external. If that file cannot start (for example, a script has a missing interpreter), startup fails to prevent another engine from inheriting the selected settings. Fix that file or specify the full path to the engine you want. If all candidates are external, the operating system can try another file after a launch failure. Use an absolute path for benchmarking and play in that case so the thread settings stay with the intended engine.

If the selected engine, its working directory or its CUDA settings change, run the benchmark again. KG-next compares the saved measurement with the engine it starts before applying the recommended thread counts and batch size. A change in `PATH` can select a different engine even when the command looks the same.

Where the numbers below come from: one PC with an RTX 4090 on driver 616.92, the default model `kata1-tf3-b11c768-s12652M-d6659M` on a 19x19 board, and the GPU at its default settings (2026-12-27). Other GPUs and models will differ. The test build has the same INT8 code as the bundled engine, but it is not the same executable file.

Speed: INT8 with CUDA graphs searched faster than FP16 with the fused FFN kernel (§6), which is what runs with INT8 off:

| NN server threads | Search threads | INT8 off | INT8 on | Difference |
| --- | --- | --- | --- | --- |
| 1 | 16 | 2,969 visits/s | 3,948 visits/s | +33% |
| 1 | 44 | 3,325 visits/s | 4,989 visits/s | +50% |
| 2 | 16 | 3,121 visits/s | 4,406 visits/s | +41% |
| 2 | 44 | 3,698 visits/s | 5,534 visits/s | +50% |

These are medians of five runs. With INT8 on, the engine took about 5 seconds longer to start, because it first evaluates some positions to choose its INT8 weights.

Accuracy: in KataGo's `testgpuerror` (not batched), the raw winrate differed from FP32 by 0.31 percentage points on average (1.85 at the 99th percentile) with INT8, and by 0.08 (0.41) without it. This is the difference of a single network evaluation, before any search. KG-next's own INT8 precision acceptance test has not been run with this engine, and the error on the b10 lightweight model has not been measured with the GPU at its default settings.

**Turn off CUDA graphs while INT8 is on**:

- With graphs off, INT8 is slower than with them. How much of the speed gain is left has not been measured with this engine at default GPU settings, nor whether graphs off is more stable.
- So graphs stay on by default; the box is for users who want to rule graphs out.
- If `cudaUseCudaGraphs` is turned off in a `.cfg` file, INT8 is not used (status: CUDA graphs are off). To turn graphs off, use this box instead.

Stability and automatic shutoff:

- INT8 needs a GPU that is stable at its settings. On the PC above, with the memory overclocked by 1000 MHz and a lowered core voltage, INT8 with two NN server threads got 41 of 127,391 batches wrong, and 3 of 9 runs stopped with a GPU error. After a return to the default settings it got none of 271,917 batches wrong in 10 runs. Whether the memory or the voltage was at fault is not known.
- These are results from one PC. None wrong in 271,917 batches still allows about one in 90,000 (95% upper bound).
- **If your GPU is overclocked or undervolted, return it to the default settings before you turn INT8 on, or now if INT8 is already on.** A wrong value can stay in the normal range and go unnoticed (see below).
- KG-next's load test, which runs the app's engines for a longer time, has not been repeated with this engine.
- KG-next turns INT8 off for that engine, driver and GPUs when it sees an INT8 failure: a CUDA error or illegal memory access, a non-finite network output, a failed INT8 calibration, a rejection of INT8 at engine start, or an analysis value that no board can produce (a score beyond the board area plus the komi plus one, or a winrate outside 0–100%). The main engine then restarts once without INT8, the analysis engine runs without it from its next start, and a benchmark asks you to run it again. The status line shows that INT8 was turned off after an error; **Check now / retry** clears that. A new engine or driver also lifts it. If that record cannot be saved, INT8 still stays off until the app closes and KG-next tells you; it may come back after the app restarts. A failed calibration is an exception: the engine that is running goes on in FP16 and does not restart. With the default settings KG-next does not see this failure in the main engine, so the status line still shows INT8 as on.
- The value check has limits. A wrong value that stays in range, such as a winrate, policy or ownership value, or a wrong score within the bound, cannot be caught. In rare positions with handicap compensation or many captures, a correct score can come near the bound; such a false alarm only turns INT8 off.

Other details:

- Turning INT8 or the graphs box on or off changes the launch, so saved benchmark GPU settings and measured tuning stop applying; benchmark again.
- The diagnostics package records the settings as `katago-cuda-int8-experimental` and `katago-cuda-int8-graphs`, and the checks in `snapshots/katago-cuda-options.json`: each check's result, the last decision of each engine kind, stored INT8 check results and shutoff markers.

## 8. What should I include in a bug report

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
