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
- The updated bundled engine. Older bundled engines do not support INT8, and the status line then says that the engine use could not be confirmed.
- A transformer model that the INT8 kernels fit, such as the default b11c768. Models that do not fit, such as the b10 lightweight model, keep running without INT8.
- CUDA graphs on, unless you use the graphs switch below.
- FP16 on (the default). KataGo runs INT8 only together with FP16; with `cudaUseFP16=false` in a `.cfg` file or the engine command, the INT8 check runs the same way, finds no INT8 and keeps it off.
- It applies to the main engine, the analysis engine and benchmarks. The AI coach, your own engines and KataGo contribution never use it.

KG-next confirms the engine and model with one short benchmark run (the INT8 check) and stores the result for that engine, model, config files (every `-config` in order and the files they `@include`), driver, GPUs, kernel switches and every `-override-config` value the engine is started with, exactly as it is passed, so later starts do not run it again. The check is passed those same values and sets only its own board, network buffer, search and log settings: it plays KataGo's 19x19 benchmark positions whatever board the engine plays, and leaves out search keys that need a human model. On Windows, KG-next reads each value as KataGo receives it from the Windows command line; if it cannot (for example, a double quote without its pair), it still passes the value unchanged and applies its other settings, such as the fused FFN switch, but that start runs without INT8.

Do not turn `cudaUseInt8` on in a `.cfg` file or in the engine command yourself. KG-next leaves a value you set alone, so the checks above, the server thread limit and the automatic shutoff below do not reach it. Do not add it to a contribution config either.

Where the numbers below come from (all from one PC with an RTX 4090; other GPUs and models will differ):

- `s12382M` is the earlier default model `kata1-tf3-b11c768-s12382M-d6533M`, measured with KG-next's KataGo build `a51f2e03` (some of the runs on driver 610.88 used an earlier commit of the same change).
- `s12652M` is the current default model `kata1-tf3-b11c768-s12652M-d6659M`, measured on driver 616.92 with builds of upstream KataGo: INT8 with KataGo pull request lightvector/KataGo#1315 (not merged upstream), the fused FFN kernel and FP16 without INT8 with commit `ffe7a0aa`. Both were changed so that MSVC can compile the fused FFN kernel. The INT8 kernel source files in the pull request are the same as in KG-next's build.

Speed: with `s12382M` (drivers 610.88 and 616.92), INT8 with CUDA graphs searched about 10–15% faster than the fused FFN kernel (§6), with a larger gain at fewer search threads. With `s12652M` it was 9% faster at 16 threads and 11% at 44, with one neural net server thread per GPU on both sides. With INT8 off, KG-next can use two when the benchmark recommends them; with INT8 on it keeps one (see the overlap notes below). On such a PC the gain is much smaller: with `s12652M` on 616.92, INT8 with one server thread was about as fast as FP16 without INT8 with two at 16 threads (within about 1.5% either way) and about 2% faster at 44. This compares separate runs and KataGo builds, so read it as a rough figure.

Accuracy depends on the model. In KataGo's `testgpuerror` (19x19, not batched), the raw winrate differed from FP32 by 1.82 percentage points on average (5.41 at the 99th percentile) with `s12652M`, and by 0.58 (2.91) with `s12382M` (driver 610.88). FP16 without INT8 differed by 0.08 (0.40) with `s12652M`.

KG-next's INT8 precision acceptance test passed every pre-registered check with `s12382M` on driver 616.92. It has not been run with `s12652M`. Its results for `s12382M`:

- In very short analysis (2 visits), winrates lean about +0.1 percentage points toward Black, +0.25 points in positions that are still undecided. The lean disappears as the search goes deeper.
- INT8 is more sensitive to batch size: between batch 1 and 64 the raw winrate moves 0.235 points on average, against 0.072 for the fused FFN kernel.
- In positions where INT8 recommends a different move, that move is about 0.18–0.25 points worse (a reference reading).

**Turn off CUDA graphs while INT8 is on**:

- With graphs off, most of the speed gain disappears; with few search threads it is slower than INT8 off (44 threads +1.5%, 16 threads −13.4%, measured with `s12382M` on driver 610.88).
- On driver 610.88 every INT8 failure happened with graphs on, and runs with graphs off had 0 failures in 76. The sample is small, so this does not show that graphs off is more stable. On 616.92, graphs on had 0 failures in 400 runs with `s12382M` and 1 in 15 later runs, mostly with `s12652M` (see below).
- So graphs stay on by default; the box is for users who prefer stability over speed.
- If `cudaUseCudaGraphs` is turned off in a `.cfg` file, INT8 is not used (status: CUDA graphs are off). To turn graphs off, use this box instead.

Stability and automatic shutoff:

- KataGo's `testgpuerror` with INT8 and CUDA graphs on failed 9 of 325 runs with `s12382M` on driver 610.88 (a crash or a wrong value); runs with INT8 off (111) or graphs off (76) did not fail. On 616.92 it failed 0 of 400 runs with `s12382M`. On 2026-12-24, also on 616.92, 1 of 15 runs with the pull request build (13 with `s12652M`, 2 with a small test model) ended with `illegal memory access`.
- The two results on 616.92 cannot be compared directly: the 400 were quick runs, three at a time. The 15 were run one at a time and were a mix of full (9) and quick (6) runs with different settings. The run that failed was a full run with `s12652M`.
- These are results from one PC. The cause is not known, and a problem of that PC cannot be ruled out.
- In a KG-next load test on 616.92 with `s12382M`, INT8 with CUDA 12.8 ran about 1.03 engine-hours per engine, the fused FFN control 0.52 and CUDA 13.2 0.26, all without an incident.
- Limits of that load test: zero incidents in that time still allows up to about 2.9 incidents per engine-hour (95% upper bound), so a rate of one per engine-hour cannot be ruled out. INT8 with graphs off was not part of this load test.
- KG-next turns INT8 off for that engine, driver and GPUs when it sees an INT8 failure: a CUDA error or illegal memory access, a non-finite network output, a rejection of INT8 at engine start, or an analysis value that no board can produce (a score beyond the board area plus the komi plus one, or a winrate outside 0–100%). The main engine then restarts once without INT8, the analysis engine runs without it from its next start, and a benchmark asks you to run it again. The status line shows that INT8 was turned off after an error; **Check now / retry** clears that. A new engine or driver also lifts it. If that record cannot be saved, INT8 still stays off until the app closes and KG-next tells you; it may come back after the app restarts.
- The value check has limits. A wrong value that stays in range, such as a winrate, policy or ownership value, or a wrong score within the bound, cannot be caught. In rare positions with handicap compensation or many captures, a correct score can come near the bound; such a false alarm only turns INT8 off.
- On driver 610.88 one corruption (values around 1e31) came from the FP32 evaluator in the same process as an INT8 one: corruption can spread between evaluators in one process. Each KG-next engine runs one evaluator per process.

**INT8 while other work runs on the same GPU**:

With INT8, an engine can rarely return a wrong value or stop with `illegal memory access` when its work overlaps other work on the same GPU. The wrong values look normal, so the automatic shutoff does not catch them. The cause is not known. Measured on 2026-12-26 on one RTX 4090 with driver 616.92, `s12652M` and CUDA graphs on, by comparing each batch bit by bit with a reference:

| INT8 kernels | What ran on the GPU | Wrong batches |
| --- | --- | --- |
| Current bundled engine's (#1315) | one engine, 2 server threads | 1 of 81,446 |
| Current bundled engine's (#1315) | one engine, 1 server thread | 0 of 32,556 |
| Newer version (lightvector/KataGo#1335, not bundled yet) | one engine, 2 server threads | 43 of 169,898, and 3 more runs crashed |
| Newer version (#1335) | one engine, 1 server thread | 0 of 97,858 |
| Newer version (#1335) | two INT8 engines, 1 server thread each | one crashed within 29 seconds, the other had 1 of 37,638 |
| Newer version (#1335) | an INT8 and an FP16 engine, 1 server thread each | INT8 3 of 19,183, FP16 0 of 13,941 |

- With INT8 on, KG-next therefore keeps one neural network server thread per GPU. Its benchmarks do not try two, and a saved recommendation of two is not used; neither is the batch size measured with it. The saved values stay, and launches without INT8 still use the ones measured without it.
- This does not help when two engines run at once (two-engine mode, or the analysis engine beside the main engine), or when a game, a video or another AI program uses the GPU. Two engines were tested only with the newer version. If the values matter, turn INT8 off for such use.
- KG-next does not change a `numNNServerThreadsPerModel` you typed into the engine command, and cannot see one in a `.cfg` file. With INT8, keep it at the number of GPUs the engine uses (1 for one GPU).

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
