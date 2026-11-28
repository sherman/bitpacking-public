"""Summarize the completed G1/Serial comparison from its raw JMH forks."""
from collections import defaultdict
import json
import math
from pathlib import Path
import re
import random
from statistics import fmean, geometric_mean, median, quantiles, stdev
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[2]))
from harness.analysis import COUNTERS, profile_summary, timing_summary


def summarize(values):
    quartiles = quantiles(values, n=4, method="inclusive")
    return dict(n=len(values), mean=fmean(values), median=median(values), p25=quartiles[0],
                p75=quartiles[2], min=min(values), max=max(values),
                relative_sd_pct=100 * stdev(values) / fmean(values))


def grouped(rows, stage):
    blocks = defaultdict(list)
    for row in rows:
        if row["stage"] == stage:
            blocks[row["block"]].append(row)
    assert len(blocks) == 12 and all(len(b) == 4 for b in blocks.values())
    return list(blocks.values())


def timing_spread_ratio(groups, draws=50000):
    # Resample whole blocks to retain both collectors and their time ordering.
    moments = []
    for block in groups:
        sides = []
        for label in ("A", "B"):
            xs = [r["jmh"]["primaryMetric"]["score"] for r in block if r["label"] == label]
            sides.extend([sum(xs), sum(x * x for x in xs)])
        moments.append(sides)

    def ratio(sample):
        ta, ssa, tb, ssb = map(sum, zip(*sample))
        n = len(sample) * 2
        return math.sqrt((n * ssb / tb**2 - 1) / (n * ssa / ta**2 - 1))

    rng = random.Random(400612)
    samples = [ratio(rng.choices(moments, k=len(groups))) for _ in range(draws)]
    cuts = quantiles(samples, n=40, method="inclusive")
    return dict(serial_over_g1=ratio(moments), lower=cuts[0], upper=cuts[-1],
                confidence=0.95, method="paired_block_percentile_bootstrap", draws=draws)


def worker_metric(row, event):
    counts = row["worker_counters"]
    return sum(c[event] * c["enabled"] / c["running"] for c in counts) / sum(c["ops"] for c in counts)


def worker_profile_row(row):
    secondary = dict(row["jmh"]["secondaryMetrics"])
    for event in ("cycles", "instructions"):
        secondary[event] = dict(score=worker_metric(row, event))
    return dict(label=row["label"], jmh=dict(secondaryMetrics=secondary))


def analyze(out):
    plan = json.loads((out / "plan.json").read_text())
    rows = [json.loads(line) for line in (out / "forks.jsonl").read_text().splitlines()]
    assert [{k: row[k] for k in plan["schedule"][0]} for row in rows] == plan["schedule"]
    timing = grouped(rows, "timing")
    profile = grouped(rows, "profile")
    worker = [[worker_profile_row(r) for r in group] for group in profile]
    summary = dict(timing=timing_summary(timing), timing_spread_ratio=timing_spread_ratio(timing),
                   profile=profile_summary(worker), profiled_timing=timing_summary(profile), by_collector={})
    seconds = re.compile(r"\[([\d.]+)s\].*GC\(\d+\)")
    for label, name in plan["labels"].items():
        side = [r for r in rows if r["label"] == label]
        t = [r for r in side if r["stage"] == "timing"]
        p = [r for r in side if r["stage"] == "profile"]
        assert len(t) == len(p) == 24
        for r in side:
            j = r["jmh"]
            assert j["measurementTime"] == j["warmupTime"] == "1 s" and j["mode"] == "avgt"
            assert f"-XX:+Use{name}GC" in j["jvmArgs"] and "-XX:ObjectAlignmentInBytes=64" in j["jvmArgs"]
            assert j["jmhVersion"] == "1.37" and j["jdkVersion"] == "25.0.1"
            assert sum(m[3] == "true" for m in r["masks"]) == 1
            assert all(m[2] == ("2" if m[3] == "true" else "0-23") for m in r["masks"])
            assert all(v["scaling_governor"] == "performance" for v in r["governor"])
        measurements = [c for r in p for c in r["worker_counters"]]
        assert len(measurements) == 72 and all(c["cpu"] == 2 and c["ops"] > 0 for c in measurements)
        gc_counts = [v for r in p for v in r["jmh"]["secondaryMetrics"]["gc.count"]["rawData"][0]]
        assert len(gc_counts) == 72 and min(gc_counts) >= 0
        gc_by_stage = {}
        for stage, members in (("timing", t), ("profile", p)):
            logged = [float(m[1]) for r in members for line in r["gc_log"] if (m := seconds.search(line))]
            gc_by_stage[stage] = dict(forks_with_events=sum(any(seconds.search(line) for line in r["gc_log"]) for r in members),
                                      event_lines=len(logged), earliest_uptime_s=min(logged, default=None),
                                      latest_uptime_s=max(logged, default=None))
        info = dict(timing_ns=summarize([r["jmh"]["primaryMetric"]["score"] for r in t]),
                    median_within_fork_relative_sd_pct=median(summarize(r["jmh"]["primaryMetric"]["rawData"][0])["relative_sd_pct"] for r in t),
                    profiled_measurement_gc_count=sum(gc_counts),
                    gc_log_by_stage=gc_by_stage,
                    min_counter_running_fraction=min(c["running"] / c["enabled"] for c in measurements),
                    worker={}, fork_wide={})
        for key in COUNTERS:
            values = [r["jmh"]["secondaryMetrics"][key]["score"] for r in p]
            assert all(math.isfinite(v) for v in values)
            if key == "gc.alloc.rate.norm":
                info["fork_wide"][key] = dict(mean=fmean(values))
            else:
                w = [worker_metric(r, key) for r in p]
                info["worker"][key] = dict(geometric_mean=geometric_mean(w), **summarize(w))
                info["fork_wide"][key] = dict(geometric_mean=geometric_mean(values))
        summary["by_collector"][name] = info
    return summary


if __name__ == "__main__":
    print(json.dumps(analyze(Path(sys.argv[1]) if len(sys.argv) > 1 else HERE), indent=2, allow_nan=False))
