"""Validate this 205-move A/B recording; use --wire DIR for the original command streams."""
import argparse
import datetime
import hashlib
import json
import math
import statistics
from pathlib import Path


def expand(row, wire_dir):
    raw = (wire_dir / (row["label"] + ".jsonl")).read_bytes()
    if len(raw) != row["bytes"] or hashlib.sha256(raw).hexdigest() != row["wireSha256"]:
        raise ValueError("wire size or digest mismatch")
    if not raw.endswith(b"\n") or b"\r" in raw:
        raise ValueError("expected LF-delimited JSON")
    lines = [json.loads(line) for line in raw.splitlines()]
    if len(lines) != row["lines"] or sum(len(q["moves"]) for q in lines) != row["replayMoves"]:
        raise ValueError("command or move count mismatch")
    positions = []
    for q in lines:
        if q["id"] != str(len(positions) + 1):
            raise ValueError("unexpected logical request identifier")
        turns = q["analyzeTurns"]
        if not 1 <= len(turns) <= 8 or turns[-1] != len(q["moves"]) or "reuseTurnGroupSize" in q:
            raise ValueError("bad turn grouping")
        for offset, turn in enumerate(turns):
            positions.append(dict(q, id=str(int(q["id"]) + offset),
                                  analyzeTurns=[turn], moves=q["moves"][:turn]))
    expected = [(budget, [i]) for budget in (32, 500) for i in range(206)]
    if [(q["maxVisits"], q["analyzeTurns"]) for q in positions] != expected:
        raise ValueError("target order or visit budget mismatch")
    return positions


def validate(rows, pairs, wire_dir):
    expected = [(p, v) for p in range(1, pairs + 1) for v in ("AB" if p % 2 else "BA")]
    if pairs < 1 or not rows or not rows[0]["cpuList"] or [(r["pair"], r["variant"]) for r in rows] != expected:
        raise ValueError("incomplete or out-of-order set of pairs")
    digests = {}
    arms = {"A": [], "B": []}
    previous = None
    for row in rows:
        v = row["variant"]
        if row["label"] != f'p{row["pair"]:02}{v}' or row["cpuList"] != rows[0]["cpuList"]:
            raise ValueError("unexpected label or CPU affinity change")
        timestamp = datetime.datetime.fromisoformat(row["startedUtc"])
        if previous and timestamp <= previous:
            raise ValueError("out-of-order start timestamps")
        previous = timestamp
        if any(not math.isfinite(value) or value < 0 for key, value in row.items() if key.endswith("Ms")):
            raise ValueError("invalid elapsed or CPU time")
        if not 0 < row["ms"] <= row["processWallMs"] or not math.isclose(
                row["ms"], row["baselineMs"] + row["deepMs"], abs_tol=0.001):
            raise ValueError("inconsistent duration")
        if not (0 < row["firstBaselineReplyMs"] <= row["baselineMs"]
                and 0 < row["firstDeepReplyMs"] <= row["deepMs"]):
            raise ValueError("invalid first response timing")
        if (row["baselineVisits"], row["finalVisits"], row["turns"],
                row["baselineReplies"], row["replies"]) != (6592, 103000, 412, 206, 412):
            raise ValueError("incomplete visits or replies")
        expected_wire = (206, 412, 42230, 595524) if v == "A" else (27, 54, 5610, 80131)
        if (row["baseLines"], row["lines"], row["replayMoves"], row["bytes"]) != expected_wire:
            raise ValueError("unexpected transport counters")
        if len(row["wireSha256"]) != 64 or digests.setdefault(v, row["wireSha256"]) != row["wireSha256"]:
            raise ValueError("unstable wire within one arm")
        row["engineCpuMs"] = row["engineBaselineCpuMs"] + row["engineDeepCpuMs"]
        row["jvmCpuMs"] = row["jvmBaselineCpuMs"] + row["jvmDeepCpuMs"]
        arms[v].append(row)
    if wire_dir:
        for a, b in zip(arms["A"], arms["B"]):
            if expand(a, wire_dir) != expand(b, wire_dir):
                raise ValueError(f'pair {a["pair"]}: expanded queries differ')
    return arms


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("file", type=Path)
    parser.add_argument("--pairs", type=int, required=True)
    parser.add_argument("--wire", type=Path)
    args = parser.parse_args()
    arms = validate([json.loads(s) for s in args.file.read_text().splitlines()], args.pairs, args.wire)
    print("Verified", args.pairs, "pairs:", "receipts + expanded wire" if args.wire else "receipts only")
    print("metric    A median, B median, paired delta median/min/max (ms), count B > A")
    for field in ("ms", "baselineMs", "deepMs", "engineCpuMs", "jvmCpuMs", "processWallMs",
                  "firstBaselineReplyMs", "firstDeepReplyMs", "stealMs"):
        a, b = ([r[field] for r in arms[v]] for v in "AB")
        deltas = [y - x for x, y in zip(a, b)]
        values = (statistics.median(a), statistics.median(b), statistics.median(deltas),
                  min(deltas), max(deltas))
        print(field, *(round(x, 2) for x in values), sum(x > 0 for x in deltas))
