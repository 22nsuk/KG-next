# Local whole-game JSON: fewer requests, similar completion times

[PR #271](https://github.com/22nsuk/KG-next/pull/271) changes transport, not the
search budget. Every run finished with 206 BASELINE and 206 DEEP replies,
6,592 and 103,000 published root visits respectively. Each arm emitted a
stable command stream. Expanding every group to its original logical IDs and
move prefixes reproduced **all fields of the 412 individual queries** in all
eight pairs. This does not test candidate-move or numerical output equivalence.

| Two stages | A | B |
| --- | ---: | ---: |
| JSON commands | 412 | 54 |
| UTF-8 bytes, one LF per command | 595,524 | 80,131 |
| Moves sent, counting repeated prefixes | 42,230 | 5,610 |

## Paired observations

[Raw trial records](observations.jsonl) are in launch order: AB, BA, repeated
four times, no discarded runs. Per-arm medians and the median of paired
differences are distinct statistics. All times below are seconds. Positive
differences mean **B took longer**.

| Metric | A median | B median | Paired B − A median | B > A |
| --- | ---: | ---: | ---: | ---: |
| Wall, session | 70.164 | 68.778 | +0.501 | 5/8 |
| First BASELINE reply | 0.167 | 0.149 | -0.015 | 2/8 |
| BASELINE | 4.936 | 5.355 | +0.479 | 6/8 |
| First DEEP reply | 1.277 | 1.157 | -0.048 | 1/8 |
| DEEP | 65.180 | 63.884 | +0.672 | 5/8 |
| Wall, process | 70.919 | 69.534 | +0.535 | 5/8 |
| CPU, engine | 267.995 | 263.385 | +2.895 | 5/8 |
| CPU, JVM | 3.790 | 3.390 | -0.295 | 1/8 |

| Pair | Order | A session | B session | B − A |
| ---: | --- | ---: | ---: | ---: |
| 1 | AB | 70.477 | 81.928 | +11.451 |
| 2 | BA | 81.912 | 82.430 | +0.517 |
| 3 | AB | 76.228 | 73.593 | -2.635 |
| 4 | BA | 72.892 | 72.550 | -0.342 |
| 5 | AB | 69.850 | 62.425 | -7.425 |
| 6 | BA | 63.504 | 65.006 | +1.501 |
| 7 | AB | 63.717 | 64.202 | +0.485 |
| 8 | BA | 62.489 | 64.068 | +1.579 |

Other short test and boundary runs overlapped parts of pairs 1–3 on separate
CPUs (6–8). The additional four pairs (5–8) avoided overlapping engine jobs
from this experiment; their median paired difference was +0.993 s
(3/4 slower). VM steal time and engine CPU varied across the series.
JVM CPU fell in 7/8 pairs (median paired delta −0.295 s), while the
engine CPU deltas ranged from −27.650 to +43.050 s.
The earlier non-interleaved 92.8 vs 222.7 s observation under unequal load
did not recur. Neither a repeatable full-session slowdown nor a speedup is
established. Don't infer first-result latency from full-stage completion:
the first BASELINE reply was earlier in six pairs, but BASELINE as a
whole took longer in six pairs (including the last four). The paired
BASELINE delta had a median of +0.829 s in AB order versus −0.021 s in BA
order. The follow-up below probes that signal without changing the product.

**NN counters are separate.** KG-next can forcibly close its process before
KataGo reports counters at EOF. [One direct replay per arm](nn.jsonl) used the
first pair's verified commands, waited for all 206 finals at each budget,
then closed stdin cleanly. These are independent engine runs, **not** NN
counts from the timed Java sessions. Rate uses the two stages after preflight
and before shutdown, including pipe I/O.

| Stream | NN rows | NN batches | Seconds | Rows/s |
| --- | ---: | ---: | ---: | ---: |
| p01A.jsonl | 72,404 | 71,782 | 73.132 | 990.05 |
| p01B.jsonl | 72,382 | 71,854 | 65.406 | 1106.65 |

A single replay per arm does not establish an NN-throughput effect.

## BASELINE-only group-size control

After observing that stage split, we ran [four additional blocks](caps.jsonl)
with the same fixture, preflight, CPU mask, model, seed settings and budgets.
A is the unmodified old dispatch; 1, 2, 4 and 8 are B with only the compile-time
group cap varied in temporary classes. Order: A1248, 8421A, 481A2, 2A184.
At the first DEEP notification the probe records the BASELINE duration and
**intentionally cancels**. These are 20 CANCELLED sessions with 206 published
32-visit results each, no DEEP request and no claim of whole-game completion.
Every expanded command matched the primary A baseline. A and B1 sent
byte-identical requests. Each row shows medians across the four blocks.

| Dispatch | Commands | Bytes | First reply (ms) | BASELINE (s) | Range (s) | Engine CPU (s) | JVM CPU (s) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| A | 206 | 297,605 | 154.8 | 4.939 | 4.651–5.492 | 18.500 | 2.250 |
| B1 | 206 | 297,605 | 149.7 | 4.709 | 4.304–5.063 | 17.525 | 2.280 |
| B2 | 104 | 151,175 | 153.0 | 5.041 | 4.744–5.356 | 18.705 | 2.180 |
| B4 | 53 | 77,961 | 138.3 | 4.604 | 4.308–5.185 | 17.125 | 2.200 |
| B8 | 27 | 40,044 | 127.3 | 4.599 | 4.356–5.189 | 17.150 | 2.095 |

The full-run BASELINE delay did not consistently repeat: B8 was slower
than A in two of four blocks (median paired delta −0.144 s). Even A and B1,
which sent the same bytes, differed by −0.330 s (B1 − A, paired median).
Command count decreased monotonically, time did not. The B4 and B8 medians
differed by less than 5 ms with overlapping ranges. This small control cannot
separate engine scheduling, JVM work and host variability or select an optimum.
We retained the cap of eight for transport reduction. We did not measure
complete DEEP runs at the intermediate caps.

## Measurement boundary

A = [ce058f1d](https://github.com/22nsuk/KG-next/commit/ce058f1d9975fe91659c4d853a83f88aec01b6b3) (one line per position);
B = [059fd9d3](https://github.com/22nsuk/KG-next/commit/059fd9d3f0361ce10828fbbf9ac510f21e8ccf4b) (root separate, then up to eight).
These are the **product** revisions. The harness was not added to the product or to CI.
Both arms used the same patched A test fixture, the same compiled dependencies
and an overlay of each revision's `AnalysisEngine.java`, the only production file
that changed between A and B. Each trial starts a fresh headless JVM and a fresh
dedicated local KataGo after resetting the test environment. No shared GTP, SSH,
WebSocket, GUI rendering, installed package, or GPU is measured.

- Linux x86-64, AMD EPYC 9V74 VM, 9 visible CPUs. JVM and engine pinned to CPUs
  0–5; OMP and OpenBLAS thread counts 1. OpenJDK 21.0.13.1, `javac --release 17`.
- [KataGo 1.18.2](https://github.com/22nsuk/KataGo/commit/ed6b11058e6c51f69a4e8177e94e9f540d5af3f3),
  GCC 14.2, CMake Release, Eigen 3.4.0, AVX2/FMA, no libzip, no git revision.
  One rebuilt binary for every trial here, **not** the binary from the earlier
  single A/B observation. Four analysis threads × one search thread, two NN
  servers, max NN batch eight, fixed seeds (not deterministic scheduling).
- Chinese rules, no saved analyses or prewarming searches, 206 positions from
  the same 19×19 SGF. No `reuseTurnGroupSize` request or tree-reuse experiment.

| Input | SHA-256 |
| --- | --- |
| Executable | `5819cc195724c4884223f873b5d90a035f74c904b15f2356e39bbcdce419beaf` |
| KataGo `cpp/tests/models/g170-b6c96-s175395328-d26788732.bin.gz` | `f5d32604e3675c480c7c8f6aa579a1ea857135628a0afccc8fa56330fbacd38d` |
| [analysis.cfg](analysis.cfg) | `037e3e4ffcea0d5d03982d6b5f9519b91a9b30b3c0a54c70682603fd3b7f982d` |
| [issue223-reporter-205-moves.sgf](../../../src/test/resources/featurecat/lizzie/rules/issue223-reporter-205-moves.sgf) | `b12e7c395f4a507cf4253ed2c527f4758a7148d4f695f3929e76b0ddfdad4df8` |

`ms` measures `WholeGameAnalysisSession.start()` to its COMPLETE notification,
**after** `query_version` and engine startup. The first DEEP notification splits
the two stages. First-reply fields time the arrival of a final engine result,
not display latency; the first position to finish can differ. CPU fields are accumulated, not elapsed: JVM and engine
use process CPU counters from start through DEEP to the normal shutdown callback;
`processTreeCpuMs` and `processWallMs` cover the entire launched process including
startup and shutdown. Host one-minute load and aggregate affinity-CPU
`/proc/stat` deltas (busy, idle including iowait, steal) cover that outer interval.
They are neither per-process nor proof of exclusive CPUs. Filesystem caches,
frequency, hypervisor scheduling and external load were not controlled.

## Does a later illegal move lose earlier positions?

The [session observations](boundaries.jsonl) contain 26 normal-dispatch and 12
deliberately delayed-dispatch attempts. `requests` lists outgoing analyzeTurns;
it does **not** mean those positions finished. `visits` comes from the KG-next
nodes after termination and process exit (`-1` = no published analysis here).
Retries use the same history and a fresh engine. “Trimmed” removes the invalid
last node first. Each recovered five-position case ended at 500 visits per node.

| 9×9 fixture, forced Chinese analysis | A and B through the ordinary parser |
| --- | --- |
| New Zealand record, two-stone self-capture then a legal move | All 9 positions complete, both stages. B separates the self-capture. |
| Single-stone suicide A9 / occupied A8 / immediate ko recapture | The last action did not enter these main lines; the remaining 5 / 5 / 2 positions complete. |
| A9 with no-capture recording enabled | Both reject the zero-liberty snapshot **before any analysis line** on original and retry; trimming recovers. |

This engine's [tolerant replay](https://github.com/22nsuk/KataGo/blob/ed6b11058e6c51f69a4e8177e94e9f540d5af3f3/cpp/game/boardhistory.cpp#L954-L962)
ignores ko for legality and allows multi-stone suicide even under Chinese rules.
[Direct replay through EOF](native-boundaries.jsonl) accepted the explicit ko
recapture and multi-stone suicide. In KG-next, [recorded moves](../../../src/main/java/featurecat/lizzie/rules/BoardHistoryList.java#L1232-L1257)
and [suicide checks](../../../src/main/java/featurecat/lizzie/rules/BoardHistoryList.java#L956-L962)
matter before grouping. This is evidence about the tested inputs, not proof that
every malformed record is unreachable.

**Negative controls.** Injecting an impossible fifth node *after* import bypasses
those checks. KataGo [rejects the entire offending line](https://github.com/22nsuk/KataGo/blob/ed6b11058e6c51f69a4e8177e94e9f540d5af3f3/cpp/command/analysis.cpp#L1552-L1569).
In the ordinary asynchronous schedule **neither** arm published any nodes before
FAILED in either synthetic case. Delaying the bad line until every previous line
had been parsed exposes the difference below. These are counts including root,
not a promise about racing responses.

| Injected invalid fifth move | A / B published at 32 visits, delayed | A / B emitted by engine alone through EOF |
| --- | ---: | ---: |
| Single-stone suicide, falsely marked as still on board | 5 / 1 | 5 / 1 |
| Occupied point | 5 / 5 | 5 / 5 |

For the synthetic suicide, B sends `[0]` then `[1,2,3,4,5]`; only the root
can finish. The existing occupied-point split sends `[0]`, `[1,2,3,4]`, `[5]`.
Every malformed session and unchanged retry failed, preserving already published
nodes; trimming recovered. A stderr reader also logged `Stream closed` during
one delayed B occupied-point retry after the engine error. The process exited and
the session remained FAILED. The injected state and artificial ordering show a
real protocol limit, not a reproduced regression in a normally imported game.
No automatic retry or new product fallback was added.

## Reproduce on Linux

For the archived summaries alone, run `python3 verify.py observations.jsonl --pairs 8`
in this directory. That does **not** rerun KataGo or check the original request
contents. For a fresh measurement use Bash, Python 3.10+, JDK 21, a Maven
build environment and the same engine and model in both arms. The patches insert
a temporary main into a copy of A's test fixture; **do not** install them into
the application. Build KataGo from the source above with CMake Release,
`-DUSE_BACKEND=EIGEN -DUSE_AVX2=1 -DNO_GIT_REVISION=1` and Eigen headers.
A rebuilt executable need not have an identical digest. Record it, adjust the
CPU lists to the host, and use a fresh directory for every series.

```bash
set -eu
# A and B: absolute paths to clean, disposable KG-next checkouts of the two revisions.
# P: absolute path to this evidence directory. K: the KataGo source checkout.
# BIN: absolute path to the built KataGo binary. Use paths with no spaces or colons.
test "$(git -C "$A" rev-parse HEAD)" = ce058f1d9975fe91659c4d853a83f88aec01b6b3
test "$(git -C "$B" rev-parse HEAD)" = 059fd9d3f0361ce10828fbbf9ac510f21e8ccf4b
R=$(mktemp -d)
T=src/test/java/featurecat/lizzie/analysis/AnalysisEngineRequestTest.java
E=src/main/java/featurecat/lizzie/analysis/AnalysisEngine.java
C=featurecat.lizzie.analysis.AnalysisEngineRequestTest
(
  cd "$A"
  ./mvnw -B -ntp -Dfmt.skip=true -Djava.awt.headless=true \
    -Dtest=AnalysisEngineRequestTest#localWholeGameUsesRootVisitsWithoutRequiringTopChildToReachTarget test
)
CP=$(python3 -c 'import sys, xml.etree.ElementTree as ET
print(ET.parse(sys.argv[1]).find(".//property[@name=\"java.class.path\"]").attrib["value"])' \
  "$A/target/surefire-reports/TEST-$C.xml")
cd "$R"
cp "$BIN" katago
cp "$K/cpp/tests/models/g170-b6c96-s175395328-d26788732.bin.gz" model.bin.gz
cp "$P/analysis.cfg" .
cp "$A/src/test/resources/featurecat/lizzie/rules/issue223-reporter-205-moves.sgf" game.sgf
sha256sum katago model.bin.gz analysis.cfg game.sgf
for arm in A B; do
  checkout=$A
  if [ "$arm" = B ]; then checkout=$B; fi
  javac --release 17 -proc:none -cp "$CP" -d "$arm" "$checkout/$E"
  printf '%s\n' "$R/common:$R/$arm:$CP" > "$arm.cp"
done
mkdir -p "$(dirname "$T")"
cp "$A/$T" "$T"
git apply --no-index "$P/probe.patch"
javac --release 17 -proc:none -cp "$R/A:$CP" -d common "$T"
taskset -c 0-5 python3 "$P/run_pairs.py" 1 8 > raw.jsonl
python3 "$P/verify.py" raw.jsonl --pairs 8 --wire .
taskset -c 0-5 timeout 480s python3 "$P/replay_nn.py" p01A.jsonl p01B.jsonl > nn.jsonl
```

Optional error-boundary probes, from that same shell, after timed runs:

```bash
for mode in normal prefix-first; do
  (
    mkdir "$mode"
    cd "$mode"
    cp "$R"/{katago,model.bin.gz,analysis.cfg} .
    mkdir -p "$(dirname "$T")" jhome
    cp "$A/$T" "$T"
    git apply --no-index "$P/boundaries.patch"
    if [ "$mode" = prefix-first ]; then git apply --no-index "$P/delay-prefix.patch"; fi
    taskset -c 6 javac --release 17 -proc:none -cp "$R/A:$CP" -d common "$T"
    for arm in A B; do
      taskset -c 6 java -Duser.home="$PWD/jhome" -Djava.awt.headless=true \
        -cp "$PWD/common:$R/$arm:$CP" "$C" "$arm" > "$arm.log" 2>&1
      grep '^BOUNDARY ' "$arm.log"
    done
    if [ "$mode" = normal ]; then taskset -c 6 python3 "$P/check_engine.py"; fi
  )
done
```

These probes launch local processes. Use trusted inputs in disposable checkouts
and do not commit working classpaths, engine binaries, logs, or home directories.

For the exploratory group-size control use the same shell **after** the timed
and NN runs. It changes only scratch files, not the checkouts.

```bash
mkdir "$R/caps"
cd "$R/caps"
mkdir -p "$(dirname "$T")" "$(dirname "$E")"
cp "$R"/{katago,model.bin.gz,analysis.cfg,game.sgf} .
cp "$R/$T" "$T"
cp "$P/run_pairs.py" .
git apply --no-index "$P/baseline-only.patch"
javac --release 17 -proc:none -cp "$R/A:$CP" -d common "$T"
for arm in A 1 2 4 8; do
  case "$arm" in
    A) overlay="$R/A" ;;
    8) overlay="$R/B" ;;
    *)
      sed "s/LOCAL_JSON_GROUP_LIMIT = 8;/LOCAL_JSON_GROUP_LIMIT = $arm;/" "$B/$E" > "$E"
      grep -q "LOCAL_JSON_GROUP_LIMIT = $arm;" "$E"
      javac --release 17 -proc:none -cp "$CP" -d "$arm" "$E"
      overlay="$PWD/$arm"
      ;;
  esac
  printf '%s\n' "$PWD/common:$overlay:$CP" > "$arm.cp"
done
taskset -c 0-5 python3 run_pairs.py > caps.jsonl
```
