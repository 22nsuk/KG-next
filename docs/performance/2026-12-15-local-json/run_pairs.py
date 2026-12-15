"""Launch one cold JVM and local engine for every arm on the same selected Linux CPUs."""
import argparse, datetime as dt, json, os, pathlib, resource, subprocess, time, hashlib


def cpu_sample(cpus):
    per_cpu = {}
    for row in pathlib.Path("/proc/stat").read_text().splitlines():
        label, *counts = row.split()
        if label.startswith("cpu") and label[3:].isdigit() and int(label[3:]) in cpus:
            user, nice, system, idle, iowait, irq, softirq, steal = map(int, counts[:8])
            per_cpu[label] = [user + nice + system + irq + softirq, idle + iowait, steal]
    assert len(per_cpu) == len(cpus)
    return [sum(c) for c in zip(*per_cpu.values())]


def run(variant, pair, cpus):
    label = f"p{pair:02}{variant}"
    logfile = pathlib.Path(label + ".log")
    if logfile.exists() or pathlib.Path(label + ".json").exists():
        raise FileExistsError(label)
    env = dict(os.environ, OMP_NUM_THREADS="1", OPENBLAS_NUM_THREADS="1")
    home = pathlib.Path("jhome") / label
    home.mkdir(parents=True)
    cp = pathlib.Path(variant + ".cp").read_text().strip()
    cmd = [
        "java", "-Duser.home=" + str(home.resolve()), "-Djava.awt.headless=true", "-cp", cp,
        "featurecat.lizzie.analysis.AnalysisEngineRequestTest", label, "full",
    ]
    wall = dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds")
    startusage = resource.getrusage(resource.RUSAGE_CHILDREN)
    load0 = os.getloadavg()[0]
    cpu0 = cpu_sample(cpus)
    t0 = time.monotonic_ns()
    with logfile.open("x") as out:
        status = subprocess.run(
            cmd, stdout=out, stderr=subprocess.STDOUT, env=env, timeout=480
        ).returncode
    elapsed_ms = (time.monotonic_ns() - t0) / 1e6
    cpu1 = cpu_sample(cpus)
    load1 = os.getloadavg()[0]
    usage = resource.getrusage(resource.RUSAGE_CHILDREN)
    if status:
        raise RuntimeError(f"{label} exit {status}; see local run log")
    record = json.loads(pathlib.Path(label + ".json").read_text())
    wire = pathlib.Path(label + ".jsonl").read_bytes()
    if (record["label"] != label or record["bytes"] != len(wire)
            or record["replies"] != 412 or record["finalVisits"] != 103000):
        raise ValueError("inconsistent completion " + label)
    cpu_ms = (usage.ru_utime + usage.ru_stime - startusage.ru_utime - startusage.ru_stime) * 1000
    busy, idle, steal = [
        (v1 - v0) * 1000 / os.sysconf("SC_CLK_TCK") for v0, v1 in zip(cpu0, cpu1)
    ]
    record.update(
        variant=variant, pair=pair, startedUtc=wall, cpuList=sorted(cpus),
        loadBefore=load0, loadAfter=load1, processTreeCpuMs=round(cpu_ms, 2),
        processWallMs=round(elapsed_ms, 3), busyMs=busy, idleMs=idle, stealMs=steal,
        wireSha256=hashlib.sha256(wire).hexdigest(),
    )
    print(json.dumps(record, separators=(",", ":")), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("first", type=int)
    parser.add_argument("last", type=int)
    a = parser.parse_args()
    cpus = os.sched_getaffinity(0)
    for pair in range(a.first, a.last + 1):
        for variant in ("AB" if pair % 2 else "BA"):
            run(variant, pair, cpus)
