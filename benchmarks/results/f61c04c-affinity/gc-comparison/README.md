# G1 and Serial GC with worker-only CPU affinity

This comparison uses the archived parent JAR for plain 16-bit vector decode. A JMH operation decodes 16 blocks of 128 integers. The 48 timing forks and 48 profiling forks each follow 12 randomized four-fork blocks (G1/Serial/Serial/G1 or the reverse). Each JVM uses one worker, five 1 s warmups, three 1 s measurements, a 512 MiB initial heap, a 1 GiB maximum heap and 64-byte object alignment. The host is an AMD Ryzen 9 9900X3D running Linux 6.8 and Oracle JDK 25.0.1.

The launcher allows CPUs 0–23 for both collectors. The worker restricts its own affinity to CPU 2 in trial setup and snapshots the allowed CPUs of every live JVM thread before warmup. The host's CPU 14 is CPU 2's SMT sibling. Neither CPU is reserved.

## Timing and repeatability

G1 measured 61.51 ns/op and Serial 61.35 ns/op. Switching to Serial changed mean time by −0.27% (paired 95% CI −1.79% to +1.07%, p = 0.780). The 24 Serial fork scores had a relative SD of 1.90%, compared with 2.96% for G1. The ratio of relative SDs was 0.64 (exploratory 95% bootstrap interval 0.41–1.12). The middle half spanned 2.02 ns/op with G1 and 2.07 ns/op with Serial. The slowest G1 fork measured 67.46 ns/op and the slowest Serial fork measured 63.46 ns/op. All scheduled forks are included.

## Worker counters and collections

| Metric | G1 | Serial | Serial change (95% interval) |
|---|---:|---:|---:|
| Worker cycles/op | 321.33 | 329.29 | +2.48% (+1.55% to +3.38%) |
| Worker instructions/op | 1,980.416 | 1,980.423 | +0.00035% (+0.00011% to +0.00057%) |
| Fork-wide allocation, B/op | 0.03186 | 0.03245 | +0.00059 (+0.00003 to +0.00113) |

The Holm-adjusted p-values were 0.00293 for cycles, 0.0186 for instructions and 0.0415 for allocation. Worker cycles/op had a fork-to-fork relative SD of 2.26% with G1 and 1.26% with Serial. All 144 worker measurement windows ran on CPU 2 with the event group counting for 100% of its enabled time. The profiling forks themselves measured 60.59 ns/op with G1 and 61.93 ns/op with Serial (+2.21%, 95% CI +1.37% to +3.03%). The separate unprofiled timing forks gave the −0.27% estimate above.

All 48 G1 JVMs recorded one young collection by 0.233 s of uptime, during startup or early warmup. All 24 unprofiled Serial JVMs completed without a collection. Nine of the 24 profiled Serial JVMs reported a young collection at 8.215–8.221 s of uptime. JMH recorded zero collections in all 144 profiled measurement iterations. The GC logs record times and leave the CPU of each collection unidentified.

Both collectors are viable for this case. Serial preserves the collector used in the earlier whole-JVM-pinned harness. The uncertainty in timing spread still allows equal repeatability. Serial collection uses the VM thread and pauses the benchmark worker regardless of which allowed CPU executes it. [OpenJDK Serial heap implementation](https://github.com/openjdk/jdk/blob/jdk-25%2B36/src/hotspot/share/gc/serial/serialHeap.cpp) · [Linux affinity semantics](https://man7.org/linux/man-pages/man2/sched_setaffinity.2.html)

## Measurement

The timing stage uses the archived JMH timing loop. In the profiling stage, a Linux hardware event group opens on the worker TID with inheritance disabled, around the same average-time loop. Worker cycles/op and instructions/op divide each fork's total events by its measured operations, scaling individual iterations for counter running time when needed. The stock JMH perfnorm profiler runs simultaneously and its fork-wide counts are retained in the raw data. The JMH GC profiler records fork-wide allocation and collection counts for each profiling iteration. Every fork writes a separate HotSpot GC log at info level.

The timing and worker hardware effects compare geometric means across the randomized blocks. Allocation compares arithmetic means in B/op. The 95% intervals use the harness's exact, two-sided block sign-flip method. The three profiled comparisons share a Holm correction. Relative standard deviation is the sample standard deviation of the 24 fork scores for one collector divided by their arithmetic mean. An exploratory 95% percentile bootstrap interval for the ratio of these relative standard deviations resamples the 12 complete timing blocks 50,000 times.

## Evidence and reproduction

[Run plan](plan.json) · [Raw forks, GC logs, thread masks and worker events](forks.jsonl) · [JMH console](console.txt.gz) · [Analysis](analysis.json)

To recompute the results, run `python3 -B analyze.py` in this directory. To repeat collection on the same machine, use fresh directories. The probe build reads the JMH-generated Java source under `target/generated-sources/annotations` produced by the repository Maven build, and checks the archived baseline JAR during collection.

```bash
jdk=/home/sherman/.sdkman/candidates/java/25.0.1-oracle
run_dir=$(mktemp -d)
bash probe/build.sh "$run_dir" "$jdk"
python3 -B collect.py "$run_dir" "$run_dir/results"
python3 -B analyze.py "$run_dir/results"
```
