# Local whole-game JSON: turn-group tree reuse on engines that support it

This change asks an engine that supports the fork's `reuseTurnGroupSize`
extension to carry the search tree along each request's consecutive turns.
The engine reuses a tree only with `ignorePreRootHistory=false`, so the arms
below separate that setting from reuse itself.

| Arm | `AnalysisEngine.java` | Requests of the two stages |
| --- | --- | --- |
| A | `b4e0349` (main) | the 54 requests of [PR #271](https://github.com/22nsuk/KG-next/pull/271) |
| B | this change | A, plus `ignorePreRootHistory=false` on all 54 and `reuseTurnGroupSize` (8, or 5 for the last group) on 52 |
| C | this change with `LOCAL_JSON_REUSE_MIN_CHAINS = Integer.MAX_VALUE` | A, plus `ignorePreRootHistory=false` on all 54 |
| D | main plus one line that sets `ignorePreRootHistory=false` | byte-identical to C, and no probe |

Setup: the [2026-12-15 harness](../2026-12-15-local-json/README.md) (same
205-move SGF, 206 positions, plan 32 then 500 visits, same `analysis.cfg`,
4 analysis threads with 1 search thread each), one cold JVM and one engine
per run, a 4-CPU Linux x86-64 container, OpenJDK 21. Engines are Eigen/AVX2
Release CPU builds of fork master `82329c7c` and of the bundled base
`47aadc08`, with the `g170-b6c96-s175395328-d26788732` test net. Every run of
every arm finished `COMPLETE` with 206 BASELINE and 206 DEEP replies and
6,592 and 103,000 published root visits.

**Summary.** On fork master B finished the session sooner than A in all six
rounds (median paired difference −3.98 s of about 57 s). Most of that also
appears with the history setting alone (C). A wall-time gain of reuse over C
is not established (3/6 rounds). B's results are not farther from an
independent 2,000-visit reference than C's. The bundled base does not support
the extension: B sends the same bytes as A there.

## Speed on fork master `82329c7c`

[Raw records](observations.jsonl) are in launch order, six rounds, arm order
ABC, BCA, CAB, repeated twice, no discarded runs. Times are seconds. Per-arm
medians and medians of paired differences are distinct statistics. Negative
differences mean the first arm was faster.

| Metric | A | B | C | B − A | B < A | C − A | C < A | B − C | B < C |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Wall, session | 57.120 | 53.402 | 53.695 | −3.977 | 6/6 | −2.703 | 6/6 | −0.823 | 3/6 |
| BASELINE | 4.395 | 4.086 | 4.298 | −0.389 | 6/6 | −0.137 | 4/6 | −0.282 | 6/6 |
| DEEP | 52.741 | 49.428 | 49.402 | −3.588 | 6/6 | −2.538 | 6/6 | −0.499 | 3/6 |
| Wall, process | 57.880 | 54.028 | 54.430 | −4.000 | 6/6 | −2.655 | 6/6 | −0.926 | 3/6 |
| CPU, engine | 219.565 | 197.755 | 205.620 | −20.495 | 6/6 | −10.815 | 6/6 | −7.745 | 5/6 |

| Round | Order | A session | B session | C session |
| ---: | --- | ---: | ---: | ---: |
| 1 | ABC | 56.976 | 51.805 | 55.027 |
| 2 | BCA | 59.811 | 54.006 | 57.632 |
| 3 | CAB | 57.264 | 54.984 | 56.804 |
| 4 | ABC | 58.023 | 53.122 | 50.747 |
| 5 | BCA | 55.694 | 53.683 | 52.362 |
| 6 | CAB | 53.710 | 50.657 | 50.484 |

B's timed session includes the probe round trip. The 1-minute load average
before a run was 2.6 to 4.7 (the previous run's engine); other load on the
shared host was not controlled.

**NN evaluations.** [One direct replay per arm](nn.jsonl) of the recorded
request stream (the 2026-12-15 `replay_nn.py`, not a KG-next session) reported
72,346 NN rows for A, 69,031 for C and 66,216 for B.

**What the engine reused.** Per B run, 205 finals of each stage carry the
counters (turn 0 is its own request). In DEEP the engine promoted a retained
tree for 137 to 140 of them, and 13,794 to 15,052 of the 102,500 reported
visits were retained. In BASELINE it promoted 108 to 113, with 1,012 to 1,076
of 6,560 visits retained. The first turn of each of the 26 groups has nothing
to inherit, and the engine does not promote a subtree above three quarters of
`maxVisits`.

## Results

Repeated runs of one arm are not identical on this setup: between two runs of
the same arm the mean absolute winrate difference over the 206 DEEP results
was 0.07 to 0.12 percentage points for A and 0.05 to 0.08 for B and for C.
Between arms it was 0.15 to 0.19 (A, C), 0.10 to 0.13 (C, B) and 0.19 to 0.21
(A, B).

The reference is one independent 2,000-visit session per history setting
(arm A and arm C with the DEEP target raised to 2,000). The table gives the
distance of each arm's DEEP results from the reference with the same history
setting, averaged over the six runs ([all rows](quality.jsonl), including
BASELINE and the other reference).

| Arm | Reference | Mean abs. winrate diff. (pp) | p90 | Max | Mean abs. score diff. | Same top move, of 206 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| A | default history | 0.383 | 0.874 | 5.054 | 0.896 | 145.7 |
| C | game history | 0.456 | 1.239 | 4.499 | 1.038 | 154.2 |
| B | game history | 0.441 | 1.137 | 4.609 | 0.955 | 155.7 |

The two references differ from each other by 0.129 pp on average (maximum
2.469 pp) and agree on the top move in 172 of 206 positions.

Per position, with each arm's distance averaged over its six runs, B was
never more than 1 pp farther from the game-history reference than C. C was
farther than B by more than 1 pp at one position: at turn 42 both references
give 71.3 to 71.4% with P8 on top, B gave 72.3 to 72.4% with P8 in all six
runs, and A and C gave 66.9 to 67.0% with S6.

## Bundled base `47aadc08`

Three rounds of A, B and D. In every B run the engine answered the probe
with its unused-field warning for `reuseTurnGroupSize`, KG-next logged
`Whole-game turn-group tree reuse disabled`, and the 54 requests were
byte-identical to A's (the same SHA-256 as A on fork master).

| Round | Order | A session | B session | D session |
| ---: | --- | ---: | ---: | ---: |
| 1 | ABD | 140.062 | 135.240 | 123.212 |
| 2 | BDA | 133.623 | 129.615 | 125.890 |
| 3 | DAB | 145.908 | 146.213 | 129.260 |

A and B send the same requests here, so their differences (−4.823, −4.008,
+0.305 s) show the run-to-run spread. D − A was −16.851, −7.733 and
−16.648 s.

## Limits

- One game, one small CPU test net, Eigen builds, 4 analysis threads with one
  search thread each, on a shared 4-CPU host. No GPU backend, no shipped
  bundled binary and no GUI run.
- Each reference is a single run and is itself subject to the run-to-run
  variation above.
- The fork-master build ran arm A in about 57 s and the bundled-base build in
  about 140 s. The cause was not examined.
- The engine's own caution applies: a reused tree is not an independent
  evaluation, and a speedup must not be inferred from retained visits alone.

## Reproduce

Apply [`harness.patch`](harness.patch) to `b4e0349`'s
`AnalysisEngineRequestTest.java` and compile it against arm A as the common
fixture; compile each arm's `AnalysisEngine.java` into its own directory and
write `<arm>.cp` as in the 2026-12-15 instructions. In a directory holding
`katago`, `model.bin.gz`, `analysis.cfg` and `game.sgf`:

```text
python3 run_arms.py --arms ABC --first 1 --rounds 6 > observations.jsonl
java -Dbench.deep=2000 -Dbench.minutes=40 -cp "$(cat A.cp)" \
  featurecat.lizzie.analysis.AnalysisEngineRequestTest refT full
java -Dbench.deep=2000 -Dbench.minutes=40 -cp "$(cat C.cp)" \
  featurecat.lizzie.analysis.AnalysisEngineRequestTest refF full
python3 quality.py <run-dir> <reference-dir> quality.jsonl
```

Each run writes `<label>.json` (the record), `<label>.jsonl` (the requests)
and `<label>.baseline.jsonl` / `<label>.deep.jsonl` (per-position saved
results, not kept here). The timed rounds ran the harness with the DEEP
target and the timeout as the literals 500 and 6; the patch reads the same
defaults from `bench.deep` and `bench.minutes`, which the references set.
The bundled-base rounds were `--arms ABD --rounds 3` with that engine as
`katago`; their records carry `"engine":"47aadc08"`.
