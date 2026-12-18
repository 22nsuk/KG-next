"""Launch one cold JVM and one local engine per arm, rotating the arm order every round."""
import argparse, datetime as dt, hashlib, json, os, pathlib, resource, subprocess, time


def run(variant, rnd):
    label = f"r{rnd:02}{variant}"
    logfile = pathlib.Path(label + ".log")
    if logfile.exists() or pathlib.Path(label + ".json").exists():
        raise FileExistsError(label)
    env = dict(os.environ, OMP_NUM_THREADS="1", OPENBLAS_NUM_THREADS="1", LC_ALL="C.UTF-8")
    env.pop("JAVA_TOOL_OPTIONS", None)
    home = pathlib.Path("jhome") / label
    home.mkdir(parents=True)
    cp = pathlib.Path(variant + ".cp").read_text().strip()
    cmd = ["java", "-Duser.home=" + str(home.resolve()), "-Djava.awt.headless=true",
           "-Dfile.encoding=UTF-8", "-cp", cp,
           "featurecat.lizzie.analysis.AnalysisEngineRequestTest", label, "full"]
    wall = dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds")
    usage0 = resource.getrusage(resource.RUSAGE_CHILDREN)
    load0 = os.getloadavg()[0]
    t0 = time.monotonic_ns()
    with logfile.open("x") as out:
        status = subprocess.run(cmd, stdout=out, stderr=subprocess.STDOUT, env=env, timeout=900).returncode
    elapsed_ms = (time.monotonic_ns() - t0) / 1e6
    usage = resource.getrusage(resource.RUSAGE_CHILDREN)
    if status:
        raise RuntimeError(f"{label} exit {status}; see {logfile}")
    record = json.loads(pathlib.Path(label + ".json").read_text())
    wire = pathlib.Path(label + ".jsonl").read_bytes()
    if record["label"] != label or record["bytes"] != len(wire) or record["replies"] != 412:
        raise ValueError("inconsistent completion " + label)
    cpu_ms = (usage.ru_utime + usage.ru_stime - usage0.ru_utime - usage0.ru_stime) * 1000
    record.update(variant=variant, round=rnd, startedUtc=wall, loadBefore=load0,
                  loadAfter=os.getloadavg()[0], processTreeCpuMs=round(cpu_ms, 2),
                  processWallMs=round(elapsed_ms, 3), wireSha256=hashlib.sha256(wire).hexdigest())
    print(json.dumps(record, separators=(",", ":")), flush=True)


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--arms", default="ABC")
    ap.add_argument("--first", type=int, default=1)
    ap.add_argument("--rounds", type=int, default=1)
    a = ap.parse_args()
    for rnd in range(a.first, a.first + a.rounds):
        k = (rnd - 1) % len(a.arms)
        for variant in a.arms[k:] + a.arms[:k]:
            run(variant, rnd)
