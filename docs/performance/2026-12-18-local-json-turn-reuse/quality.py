"""Distance of each arm's 500-visit results from independent 2000-visit references."""
import json, pathlib, statistics as st, sys

run = pathlib.Path(sys.argv[1]); ref = pathlib.Path(sys.argv[2])
def load(p): return [json.loads(l) for l in p.read_text().splitlines()]
refs = {k: load(ref / f"{k}.deep.jsonl") for k in ("refT", "refF")}
for k, rows in refs.items():
    v = [r["rootVisits"] for r in rows]; print(k, "rootVisits", min(v), max(v))
def dist(x, y):
    wr = [abs(a["winrate"] - b["winrate"]) for a, b in zip(x, y)]
    sc = [abs(a["scoreMean"] - b["scoreMean"]) for a, b in zip(x, y)]
    top = sum(a["moves"][0]["move"] == b["moves"][0]["move"] for a, b in zip(x, y))
    return st.mean(wr), sorted(wr)[int(.9 * len(wr))], max(wr), st.mean(sc), max(sc), top
print("refT vs refF", [round(v, 3) for v in dist(refs["refT"], refs["refF"])])
out = []
for stage in ("deep", "baseline"):
    for arm in "ABC":
        files = sorted(run.glob(f"r0[1-6]{arm}.{stage}.jsonl"))
        for k in ("refT", "refF"):
            ds = [dist(load(f), refs[k]) for f in files]
            row = dict(stage=stage, arm=arm, ref=k, runs=len(ds),
                       wrMean=round(st.mean(d[0] for d in ds), 3), wrMeanMin=round(min(d[0] for d in ds), 3), wrMeanMax=round(max(d[0] for d in ds), 3),
                       wrP90=round(st.mean(d[1] for d in ds), 3), wrMax=round(max(d[2] for d in ds), 3),
                       scMean=round(st.mean(d[3] for d in ds), 3), scMax=round(max(d[4] for d in ds), 3),
                       sameTop=round(st.mean(d[5] for d in ds), 1))
            out.append(row); print(json.dumps(row))
if len(sys.argv) > 3:
    pathlib.Path(sys.argv[3]).write_text("".join(json.dumps(r, separators=(",", ":")) + "\n" for r in out))
