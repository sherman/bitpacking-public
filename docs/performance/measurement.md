# Measuring a codec change

[Performance lessons](../performance-lessons.md) · [Paired JMH harness](../../benchmarks/harness/README.md)

Measure elapsed time per block through the public API. Use counters
and assembly to explain the result. A lower instruction count alone
does not tell you how fast the caller will run.

## Match the workload

- Record CPU, JDK, backend, block size, operation and mode. Retest
  compiler-sensitive results after a JDK or generator change.
- Supply the width per block. Test fixed widths separately and a
  representative changing stream. A uniform shuffle of widths 1–32
  gives equal weight to rare and common widths. Report what you used.
- Compare a direct call, one iteration of a counted loop and 16 calls
  on adjacent blocks if the caller matters. Keep width detection out
  of packing time unless the workload explicitly includes it.
- Normalize by the number of codec blocks in a JMH operation. For
  example, 16 calls at 128 values process 2,048 integers. A JMH score
  of 80 ns/op is then 5 ns/block. Keep the same denominator for worker
  counters and distinguish worker events from fork-wide measurements.

## Isolate the change

Change one thing at a time or add a control. When a receiver change
also requires explicit returns, include a static version with the
same returns. When a fence removes a spill, check whether the number
of broadcasts, bounds checks or folded memory operands changed too.

Inspect the C2 caller and kernels, including inlining logs, compilation
tiers and allocations. Check that the generated sources and shipped
classes match the measured build. Compare packed bytes and cross-decode
between backends at every affected block size.

## Count independent observations

For a two-build comparison, one randomized ABBA or BAAB group of four
fresh JVMs is one observation. Average the measured iterations within
each JVM. For time, take the log ratio of geometric means B/A within a
group. Convert the mean log ratio back to a percentage. A negative
value means less time in B. Compare allocation as a difference in bytes
so a zero baseline is valid.

Screen broadly, then recheck gains and suspected regressions in fresh
groups. Report individual intervals and the family of comparisons
adjusted together. The harness uses paired sign flips. With four groups
even a unanimous result has a minimum two-sided exact p-value of 0.125.
Treat small screens as descriptive. An interval spanning zero can still
allow a meaningful slowdown.

Collect profiling data separately. The harness adjusts the three
counter tests within a case using Holm. Define any adjustment across
timing cases before collecting them. For the [unroll](kernels.md#separate-fixed-width-gains-from-stream-gains)
at `2a06ecb`, separate planned families gave 111 improvements among
116 fixed cases. Including both prototype versions in one adjustment
left 107. Both counts describe the same selected kernels.

## Check placement and calibration

At the parent of `f61c04c`, moving the integer buffer from 0 to 32
modulo 64 raised mean time for 16 plain 128-value calls from 63.46 to
77.28 ns/op at 8-bit encode and from 58.16 to 65.80 at 1-bit decode.
Balance or control both buffer offsets. If results still separate into
bands, inspect [stack placement](scheduling.md#check-the-stack-address-before-explaining-a-spike)
and test a second caller.

Use a baseline-only A/A pilot to select budgets for the actual
workload. An earlier 16-bit plain decode pilot with the whole JVM
pinned, five 1 s warmups, three 1 s measurements and 12 groups per
stage estimated 80% detection for a 4.0% slowdown or a 3.6% increase
in cycles/op. Recalibrate when the environment or affinity changes.

In a separate 16-bit decode comparison on a Ryzen 9 9900X3D and
HotSpot 25.0.1, only the worker was pinned to CPU 2. Switching from
G1 to Serial changed elapsed time by −0.27% (95% interval −1.79%
to +1.07%) and worker cycles by +2.48%. The run used 12 groups for
timing and 12 for counters. The timing result gave no reason to switch
collectors. Record both the affinity and collector when comparing runs.
