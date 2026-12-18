"""Unmodified JSON engine, stdin to EOF. This bypasses KG-next's fail-fast session."""
import json
import subprocess
from pathlib import Path


def rows(name):
    queries = [json.loads(line) for line in Path(name + ".jsonl").read_text().splitlines()]
    return [q for q in queries if q["maxVisits"] == 32]


def replay(label, queries):
    result = subprocess.run(
        ["./katago", "analysis", "-model", "model.bin.gz", "-config", "analysis.cfg",
         "-override-config", "numAnalysisThreads=4,numSearchThreadsPerAnalysisThread=1"],
        input="".join(json.dumps(q) + "\n" for q in queries), capture_output=True,
        text=True, timeout=60, check=True,
    )
    replies = [json.loads(line) for line in result.stdout.splitlines()]
    info = dict(
        label=label, requests=[q["analyzeTurns"] for q in queries],
        completed=sorted(r["turnNumber"] for r in replies if r.get("moveInfos")),
        diagnostics=[r for r in replies if not r.get("moveInfos")],
    )
    print(json.dumps(info, separators=(",", ":")), flush=True)


if __name__ == "__main__":
    for kind in ("single", "occupied"):
        for arm in ("A", "B"):
            key = arm + "-synthetic-" + kind + "-original"
            replay(key, rows(key))

    # The ordinary parser dropped the immediate recapture. Try it directly in the engine.
    ko = rows("A-ko-original")[-1]
    replay("ko-recapture", [dict(ko, moves=ko["moves"] + [["W", "B8"]], analyzeTurns=[1, 2])])
    nz = rows("A-nz-original")[-1]
    replay("nz-under-chinese", [dict(nz, analyzeTurns=list(range(1, 9)))])
