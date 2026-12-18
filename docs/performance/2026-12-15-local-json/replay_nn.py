"""Replay complete, already measured JSON stages. This is NOT a KG-next session timer."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import json
import os
import re
import subprocess
import sys
import tempfile
import time


def replay(path):
    lines = path.read_bytes().splitlines(keepends=True)
    payload = [json.loads(line) for line in lines]
    if [q["maxVisits"] for q in payload for _ in q["analyzeTurns"]] != [32]*206 + [500]*206:
        raise ValueError("expected 206 targets at each budget")
    command = ["./katago", "analysis", "-model", "model.bin.gz", "-config", "analysis.cfg",
               "-override-config", "numAnalysisThreads=4,numSearchThreadsPerAnalysisThread=1"]
    # Kill the child before joining its writer if a malformed response aborts the reader.
    with tempfile.TemporaryFile() as log, ThreadPoolExecutor(max_workers=1) as writes, subprocess.Popen(
        command, stdout=subprocess.PIPE, stdin=subprocess.PIPE, stderr=log,
        env=dict(os.environ, OMP_NUM_THREADS="1", OPENBLAS_NUM_THREADS="1")
    ) as child:
        def send(data):
            child.stdin.write(data)
            child.stdin.flush()

        try:
            send(b'{"id":"check","action":"query_version"}\n')
            version = json.loads(child.stdout.readline())
            if version["id"] != "check" or not version.get("version"):
                raise ValueError("engine is not ready")
            summary = {"wire": path.name, "version": version["version"],
                       "cpus": sorted(os.sched_getaffinity(0))}
            start = time.monotonic_ns()
            for budget in (32, 500):
                rows = [q for q in payload if q["maxVisits"] == budget]
                targets = {(q["id"], t) for q in rows for t in q["analyzeTurns"]}
                if len(targets) != 206:
                    raise ValueError("duplicate targets")
                # Drain replies while writing: both sides can exceed an OS pipe buffer.
                stage = b"".join(line for line, q in zip(lines, payload) if q["maxVisits"] == budget)
                sent = writes.submit(send, stage)
                visits = 0
                while targets:
                    response = json.loads(child.stdout.readline())
                    if response.get("isDuringSearch") or not response.get("moveInfos"):
                        raise ValueError("expected a final moveInfos response")
                    targets.remove((response["id"], response["turnNumber"]))
                    n = response["rootInfo"]["visits"]
                    if n != budget:
                        raise ValueError("unexpected visit count")
                    visits += n
                sent.result()
                summary[str(budget)+"Visits"] = visits
            duration = (time.monotonic_ns()-start)/1e9
            child.stdin.close()
            if child.wait(timeout=10):
                raise RuntimeError("KataGo did not exit cleanly")
            if child.stdout.read():
                raise ValueError("unclaimed response after the last stage")
            log.seek(0)
            text = log.read().decode("utf-8")
            for key in ("rows", "batches"):
                matches = re.findall(r"NN "+key+r": (\d+)", text)
                if len(matches) != 1:
                    raise ValueError("missing or ambiguous NN "+key)
                summary[key] = int(matches[0])
            summary.update(seconds=round(duration,6), rowsPerSecond=round(summary["rows"]/duration,2))
            return summary
        finally:
            if child.poll() is None:
                child.kill()


if __name__ == "__main__":
    if not sys.argv[1:]:
        raise SystemExit("expected one or more JSONL request files")
    for arg in sys.argv[1:]:
        print(json.dumps(replay(Path(arg)), separators=(",", ":")), flush=True)
