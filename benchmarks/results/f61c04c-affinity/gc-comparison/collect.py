"""Collect the fixed worker-affinity GC comparison. Run from this checkout."""
import gzip
import hashlib
import json
import math
from pathlib import Path
import re
import sys

HERE = Path(__file__).resolve().parent
BENCH = HERE.parents[2]
sys.path.insert(0, str(BENCH))
from harness.cpu_policy import run_checked_fork, start_run
from harness.runner import make_schedule, utc

PROBE = Path(sys.argv[1]).resolve()
OUT = Path(sys.argv[2]).resolve()
ARCHIVE = BENCH / "results/f61c04c-plain/data"
archived = json.loads((ARCHIVE / "plan.json").read_text())
jar = ARCHIVE / archived["builds"]["A"]["jar"]
java = archived["java"]
assert hashlib.sha256(jar.read_bytes()).hexdigest() == archived["builds"]["A"]["sha256"]
policy, host = start_run(2)
name = "io.github.sherman.bitpacking.VectorCodecBenchmark.decompress"
params = {"bits": "16", "mode": "0", "blocks": "16"}
seed = 661402
blocks = [b for b in make_schedule([{}], seed=seed, calibration_blocks=1)
          if b["stage"] in ("timing", "profile")]
schedule = [dict(stage=b["stage"], block=b["block"], slot=i, label=label)
            for b in blocks for i, label in enumerate(b["order"], 1)]
gc = {"A": "G1", "B": "Serial"}
flags = ["--enable-native-access=ALL-UNNAMED", "--add-modules=jdk.incubator.vector",
         "-Xms512m", "-Xmx1g", "-XX:ObjectAlignmentInBytes=64"]
jmh_args = ["-t", "1", "-f", "1", "-wi", "5", "-w", "1s", "-i", "3", "-r", "1s", "-foe", "true"]
OUT.mkdir(exist_ok=True, parents=True)
plan = dict(build=archived["builds"]["A"], benchmark=name, params=params, java=java, cpu=2,
            background="0-23", governor=policy, host_profile=host, seed=seed, labels=gc, jvm_flags=flags,
            jmh_args=jmh_args, schedule=schedule)
plan_file = OUT / "plan.json"
if plan_file.exists():
    assert json.loads(plan_file.read_text()) == plan
else:
    plan_file.write_text(json.dumps(plan, indent=2) + "\n")
records = OUT / "forks.jsonl"
done = [json.loads(s) for s in records.read_text().splitlines()] if records.exists() else []
keys = tuple(schedule[0])
assert [{k: row[k] for k in keys} for row in done] == schedule[:len(done)]
pattern = r"WORKER tid=(\d+) cpu=(\d+) ops=(\d+) ns=(\d+) cycles=(\d+) instructions=(\d+) enabled=(\d+) running=(\d+)"
with records.open("a", buffering=1) as f:
    for seq, slot in enumerate(schedule[len(done):], len(done) + 1):
        profile = slot["stage"] == "profile"
        collector = gc[slot["label"]]
        d = PROBE / f"fork-{seq:03d}"
        d.mkdir(exist_ok=True)
        cp = [PROBE / "affinity"]
        fork_flags = flags + [f"-XX:+Use{collector}GC", f"-Dprobe.masks={d}/masks.tsv",
                              f"-Xlog:gc=info:file={d}/gc.log:uptime"]
        if profile:
            cp.append(PROBE / "counters")
            fork_flags.append(f"-Dcounter.lib={PROBE}/counters.so")
        cmd = ["taskset", "-c", "0-23", java, "--add-modules=jdk.incubator.vector", "-cp",
               ":".join(map(str, cp + [jar])), "org.openjdk.jmh.Main", "^" + re.escape(name) + "$"]
        for k, v in params.items():
            cmd.extend(["-p", f"{k}={v}"])
        cmd.extend(jmh_args + ["-jvmArgsAppend", " ".join(fork_flags), "-rf", "json", "-rff", str(d / "jmh.json")])
        if profile:
            cmd.extend(["-prof", "perfnorm:events=cycles,instructions", "-prof", "gc"])
        start = utc()
        with (d / "console.txt").open("w") as log:
            before, after = run_checked_fork(cmd, log, 2)
        j, = json.loads((d / "jmh.json").read_text())
        assert j["params"] == params and j["benchmark"] == name and j["forks"] == j["threads"] == 1
        assert j["warmupIterations"] == 5 and j["measurementIterations"] == 3
        assert j["primaryMetric"]["scoreUnit"] == "ns/op" and len(j["primaryMetric"]["rawData"][0]) == 3
        masks = [line.split("\t") for line in (d / "masks.tsv").read_text().splitlines()]
        worker, = [r for r in masks if r[3] == "true"]
        assert worker[2] == "2" and all(r[2] == "0-23" for r in masks if r[3] == "false"), masks
        assert any(r[1] == "VM Thread" for r in masks)
        gc_log = (d / "gc.log").read_text().splitlines()
        assert any("Using " + collector in line for line in gc_log), gc_log
        console = (d / "console.txt").read_text()
        counts = [dict(zip(("tid","cpu","ops","ns","cycles","instructions","enabled","running"), map(int, m)))
                  for m in re.findall(pattern, console)]
        assert len(counts) == (3 if profile else 0)
        for c, score in zip(counts, j["primaryMetric"]["rawData"][0]):
            assert c["tid"] == int(worker[0]) and c["cpu"] == 2 and 0 < c["running"] <= c["enabled"]
            assert math.isclose(c["ns"] / c["ops"], score, abs_tol=1e-6)
        if profile:
            assert {"gc.count","gc.alloc.rate.norm","cycles","instructions"} <= j["secondaryMetrics"].keys()
        else:
            assert not j["secondaryMetrics"]
        row = dict(**slot, start=start, end=utc(), command=cmd, governor=[before, after],
                   jmh=j, masks=masks, gc_log=gc_log, worker_counters=counts)
        with gzip.open(OUT / "console.txt.gz", "at") as logs:
            logs.write(f"\n--- fork {seq} {slot} ---\n" + console)
        f.write(json.dumps(row, separators=(",", ":")) + "\n")
        if seq <= 4 or seq % 8 == 0 or seq == 49:
            print(seq, slot["stage"], collector, j["primaryMetric"]["score"], gc_log, flush=True)
