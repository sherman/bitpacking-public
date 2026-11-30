# Paired JMH performance harness

Use this Python harness to compare single-threaded JMH benchmarks on the same logical CPU. The timing verdict uses one prespecified endpoint per benchmark case. The [plain codec experiment](../results/f61c04c-plain/README.md) includes the collection command, build inputs, published reports and raw JMH results for a complete run.

## Replay the saved experiment

From the repository root, regenerate the HTML reports and the 13-bit execution log, then independently verify the estimates against the fork records and Git revisions. Replay uses Python 3.10 or newer and Git. It does not launch a JVM.

```sh
study=benchmarks/results/f61c04c-plain
python3 "$study/report.py" "$study"
python3 "$study/verify.py" "$study"
```

Run the harness tests from the same directory. They cover the governor guard, randomized schedule, interval coverage, verdicts, allocation units and calibration against independent generated fork timings.

```sh
PYTHONPATH=benchmarks python3 -m unittest discover -s benchmarks/harness/tests
```

## Worker affinity and garbage collection

New runs pin the single JMH worker to the selected logical CPU before warmup. The fork starts with the launcher's allowed CPUs, so GC, JIT and other JVM threads can use that set, including the worker CPU. G1 is the default. Set `gc="serial"` in `ForkSettings` or use `--gc serial` on the command line to select Serial. The same collector applies to both builds and all stages of a paired run.

To run one 16-bit decode fork from the repository root, build the benchmark JAR and use the harness launcher:

```sh
mvn -Pbenchmarks verify
python3 -m benchmarks.harness --cpu 2 \
  target/bitpacking-java-0.1.0-SNAPSHOT-benchmarks.jar \
  io.github.sherman.bitpacking.VectorCodecBenchmark.decompress \
  -p bits=16 -p mode=0 -p blocks=16
```

The command uses five 1 s warmups and three 1 s measurements. Add `--profile` to collect fork-wide JMH `perfnorm` and `gc` counters. The JSON on stdout includes the selected collector, worker TID, and the Linux CPU lists observed before and after pinning and on the fork's main thread. JMH console output goes to stderr.

The runner compiles a small JMH executor once per JDK per collection process. It works with the archived JARs. Every worker, including a replacement, calls Linux `sched_setaffinity(0, …)` through the JDK foreign function API and reads its mask back before executing its first benchmark task. The executor also checks that HotSpot enabled the selected collector. A pinning failure stops the fork before the affected worker runs benchmark code. The archived reproduction scripts explicitly request their original whole-JVM affinity and ergonomic GC selection. [G1 and Serial comparison on 16-bit decode](../results/f61c04c-affinity/gc-comparison/README.md)

## Run a comparison

The [plain codec collector](../results/f61c04c-plain/collect.py) is a working example. A new experiment supplies its JARs, cases and budgets to [runner.py](runner.py).

1. Select a logical CPU and call `start_run(cpu)` to check its kernel governor. Fresh worker-pinned measurements require 64-bit Linux, JDK 25 with `javac` for the benchmark JARs, and permission to read hardware performance counters for profiling. Each selected method must accept the case's parameters and report time in ns/op.
2. Call `make_schedule` with case dictionaries, a seed and `calibration_blocks`. Each case defaults to 12 A/B timing blocks and 12 A/B profiling blocks (96 JVM forks plus calibration). Override either budget with `timing_blocks` or `profile_blocks`. Save the plan, JAR hashes, CPU, JVM and iteration settings before collection. Cases are shuffled each round. Each four-fork block draws ABBA or BAAB independently.
3. Call `run_schedule(output, plan, jars, settings, describe_case)` in a fresh output directory. Supply JAR paths keyed by `A` and `B`, a `ForkSettings` instance, and a function mapping a plan entry to a unique case key, the JMH method (a shared name or an A/B pair) and a dictionary of string parameters. Each slot launches a fresh JVM with one pinned benchmark worker. A governor change stops the run. The output includes a JSON record per completed fork, a compressed console log and the frozen calibration forecast.
4. To estimate sensitivity for the selected profiling budget, set `profile_calibration_blocks=8` in `make_schedule`. The runner profiles the baseline in both slots, then saves `profile-calibration.json` before profiling the candidate. The seeded simulation resamples whole three-counter vectors, using one random sign per vector to preserve correlation. It injects one increase at a time and estimates the probability that Holm identifies that counter in the correct direction. Supply the grid in percent for CPU counters and in B/op for allocation using `profile_grid`. This calibration supports exact-test budgets through 20 profiling blocks.
5. Group the raw records by case, stage and four-fork block, in slot order. Use `timing_summary` on the unprofiled A/B blocks and `profile_summary` on the profiled blocks. The [timing card renderer](report_card.py) combines those summaries with the A/A forecast for the case.

For 16-bit plain decode, use five 1 s warmup iterations and three 1 s measurement iterations in `ForkSettings` (`-f 1 -wi 5 -w 1s -i 3 -r 1s`). With the historical whole-JVM affinity and 12 timing and 12 profiling blocks, the A/A calibration forecasts 80% detection for a 4.0% slowdown or a 3.6% increase in cycles/op. [16-bit decode block-budget sweep](../results/f61c04c-duration/five-warmups-aa/block-budgets.tsv)

## Select block counts from A/A

To compare the same method across two revisions, build `baseline.jar` from the old revision and `candidate.jar` from the new one. The CLI runs each case's `benchmark` with the same `params` in both JARs.

Fixed runs default to 12 timing and 12 profiling A/B blocks per case. To select those counts independently from a fresh baseline pilot, save a study such as the following as `study.json`. This example asks for 80% estimated power to detect a 5% slowdown in time/op and a 5% increase in cycles/op on 16-bit decode.

```json
{
  "seed": 92,
  "timing": {
    "targets": {"time": 5}, "target_power": 0.8,
    "calibration_blocks": 8, "min_blocks": 6, "max_blocks": 20
  },
  "profile": {
    "targets": {"cycles": 5}, "target_power": 0.8,
    "calibration_blocks": 8, "min_blocks": 6, "max_blocks": 20
  },
  "cases": [{
    "name": "decode-16",
    "benchmark": "io.github.sherman.bitpacking.VectorCodecBenchmark.decompress",
    "params": {"bits": "16", "mode": "0", "blocks": "16"}
  }]
}
```

```sh
python3 -m benchmarks.harness.adaptive baseline.jar candidate.jar study.json --output results/adaptive
```

Each case inherits the stage settings. An object such as `"timing": {"max_blocks": 12}` inside a case overrides that setting. Omit the top-level `profile` policy for timing-only runs, or set `"profile": null` in one case to skip its counters. The launcher uses CPU 2, G1, five 1 s warmups and three 1 s measurements. Use `--cpu` and `--gc` to change the CPU or collector.

1. The harness saves the study, seeds, JAR hashes and randomized pilot schedule in `pilot-plan.json`. It then runs the baseline JAR in all four slots of each A/A block. Timing and profiling use separate pilots.
2. For each case and stage, it tests A/B budgets in ascending order from `min_blocks` to `max_blocks`, within the exact-test range of 1–20. Timing power counts regression calls at the requested slowdown. Profiling resamples whole counter vectors and injects one requested increase at a time. Every requested counter must individually reach the threshold under Holm correction across all three counters. Use percentages for time, cycles and instructions and B/op for `gc.alloc.rate.norm`.
3. The smallest passing budget wins. Each budget gets 2,000 draws. If the lowest estimated power among the targets falls within two percentage points of the threshold, the harness rechecks it with 50,000 draws using the same seed. Configure these counts with top-level `draws` and `recheck_draws`. An optional stage `power_margin` adds to the selection threshold, so 0.80 target power and a 0.05 margin require 85% estimated power. More draws reduce simulation noise. The forecast still depends on how well the pilot represents future forks.
4. Before the first A/B fork, `ab-plan.json` records every selected budget, target, power estimate, seed, fallback decision and randomized ABBA/BAAB block. If the selection threshold is unreachable within the tested range, the stage runs at its cap and records `fallback: "run_at_max"`. The full schedule runs to completion regardless of interim A/B results.
5. Read `results.json` for the timing verdicts and counter comparisons. Each stage includes its estimated power and whether it met the requested target and margin. Each block costs four JVM forks. The pilot forks are additional.

## Generate an HTML report for an adaptive run

From the repository root, pass the output directory of a completed adaptive run.

```sh
python3 -m benchmarks.harness.report results/adaptive
```

Open `results/adaptive/report/index.html` for the measured timing verdicts and the A/A power forecasts. Each case links to its timing interval, measured counters (when profiled) and estimated power at each requested effect. A capped stage shows whether it missed the target power or only the additional margin. The command uses Python and the saved `results.json`, `pilot-plan.json` and `ab-plan.json`. Running it again regenerates the HTML from those files.

## Compare two methods in one JAR

Suppose `benchmarks.jar` contains `EncodeBench.encodeOld` and `EncodeBench.encodeNew`, both using the same input data. Save this timing-only comparison as `study.json`. Set `benchmark.A` to the baseline method and `benchmark.B` to the candidate method. Both receive the case's `params`.

```json
{
  "seed": 42,
  "timing": {
    "targets": {"time": 5}, "target_power": 0.8,
    "calibration_blocks": 8, "min_blocks": 6, "max_blocks": 12
  },
  "cases": [{
    "name": "encode-1024",
    "benchmark": {
      "A": "com.example.EncodeBench.encodeOld",
      "B": "com.example.EncodeBench.encodeNew"
    },
    "params": {"size": "1024"}
  }]
}
```

```sh
python3 -m benchmarks.harness.adaptive benchmarks.jar study.json --output results/methods
```

Passing one JAR uses it for both sides. A/A calibration runs `encodeOld` in all four forks. An A/B block scheduled as `ABBA` runs old, new, new, old. Adding a `profile` policy applies the same method selection to profiling. The HTML case card identifies the baseline and candidate methods alongside the shared parameters.

## Read the result

| Stage | Builds and measurement | Result |
| --- | --- | --- |
| A/A calibration | Both randomized labels run the baseline method from the baseline JAR with the timing settings. | Smallest positive slowdown for which at least 80% of 2,000 seeded resamples call `REGRESSED`, on a 0.1-percentage-point grid. The forecast is saved before A/B starts. |
| A/B timing | Each label runs its configured method and JAR without a profiler. | Change in ns/op and its per-case 95% confidence interval. A wholly negative interval gives IMPROVED, a wholly positive interval gives REGRESSED, and an interval containing zero gives INCONCLUSIVE. |
| A/B profiling | Separate forks run JMH `perfnorm` and `gc` together. | Relative changes in cycles/op and instructions/op, plus the candidate-minus-baseline difference in allocated heap B/op. |

Timing slowdown power counts a resample when the estimated candidate time increases and the two-sided sign-flip p-value is at most 0.05. At zero injected shift, `power_at_grid_points["0"]` is the false regression rate. The separate `null_rejection_rate` counts significant calls in either direction at zero shift. Archived forecasts without `detection_verdict` counted both directions at every shift.

Timing and CPU counters use the average of the block log ratios, converted back to percent. Each complete block has the same weight. The timing interval inverts a two-sided sign-flip test under a common multiplicative change. The final test enumerates sign assignments through 20 blocks and uses seeded sampling for larger budgets. The archived experiment used 12 timing blocks per case.

## Counter evidence

Each counter has a two-sided block sign-flip p-value and a marginal 95% interval obtained by inverting that test. Cycles and instructions use a common shift in log ratios, with limits transformed back to percent. Allocated heap uses an additive shift in B/op, including when the baseline is zero. A JSON null bound denotes an unbounded interval on the analysis scale.

The card highlights a direction only if its Holm-adjusted p-value is at most 0.05 among the three counters for that benchmark case. The interval is individual to the counter. It can exclude zero while the adjusted p-value still exceeds 0.05. The timing verdict comes from the separate timing comparison.

The default 12 profiling blocks give a minimum exact two-sided p-value of 0.0004883. Sensitivity depends on the case and metric. [Measured 16-bit profiling study and known controls](../results/f61c04c-profile-16/README.md)
