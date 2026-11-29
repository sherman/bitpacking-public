# Inlinable 5–7-bit plain encoders

Baseline `fd16b42` against a candidate whose `pack0_5`, `pack0_6` and `pack0_7` omit the redundant `v7` mask and fold their loads into the declarations. The tail store keeps only 8, 16 or 24 bits per lane, so the omitted mask cannot change any output byte. The kernels shrink from 322, 326 and 329 to 283, 287 and 290 bytecode bytes. With HotSpot 25.0.1 defaults, C2 now inlines `pack0_6` and `pack0_7` into `pack0` at the hot call site; `pack0_5` was already inlined and serves as a control. The two JARs differ only in `Vector512Kernels.class`.

The [adaptive harness](../../harness/README.md#select-block-counts-from-aa) ran [study.json](study.json) on CPU 2 with G1, five 1 s warmups and three 1 s measurements: `VectorCodecBenchmark.compress`, mode 0, 16 blocks per operation. Each case had 8 baseline A/A pilot blocks and 12 A/B timing blocks. Encode-6 and encode-7 also had 8 profiling pilot blocks and 8 A/B profiling blocks. All 368 forks completed.

| Case | Baseline ns/op | Candidate ns/op | Time change (95% CI) | Verdict | Cycles/op | Instructions/op |
|---|---:|---:|---:|---|---:|---:|
| encode-5 (control) | 66.93 | 67.21 | +0.42% (−0.72% to +1.55%) | INCONCLUSIVE | – | – |
| encode-6 | 78.66 | 68.90 | −12.41% (−13.33% to −11.40%) | IMPROVED | −12.93% | −9.43% |
| encode-7 | 89.82 | 81.18 | −9.62% (−12.16% to −7.01%) | IMPROVED | −9.36% | −8.01% |

Timing p = 0.000488 for encode-6 and encode-7 (exact sign-flip, 12 blocks). Both counter changes have Holm-adjusted p = 0.0234 at 8 blocks, the minimum for that budget. The pilot estimated 79.5% (encode-6) and 60.5% (encode-7) power to detect a 5% cycles increase at 8 profiling blocks, below the 80% target; the observed effects are larger than that target. Allocation changed by about −0.002 B/op in both cases.

[HTML report](index.html) · [Encode-5 card](cards/encode-5.html) · [Encode-6 card](cards/encode-6.html) · [Encode-7 card](cards/encode-7.html) · [Results](run/results.json) · [A/B plan](run/ab-plan.json) · [Pilot plan](run/pilot-plan.json) · [Raw forks](run/forks.jsonl) · [JMH console](run/console.txt.gz)

The A/A pilot forecasts a 3.7% (encode-5), 0.9% (encode-6) and 2.9% (encode-7) slowdown MDE at 12 timing blocks. [report.py](report.py) checks all 368 forks against the frozen plans and JAR hashes, recomputes every summary in `results.json`, computes these MDEs and renders the HTML. Regenerate it from the repository root with `python3 -B benchmarks/results/fd16b42-encode-5-7/report.py`.

To repeat from the repository root:

```sh
d=benchmarks/results/fd16b42-encode-5-7
python3 -m benchmarks.harness.adaptive $d/jars/baseline-fd16b42.jar $d/jars/candidate.jar $d/study.json --output /tmp/encode-5-7
```
