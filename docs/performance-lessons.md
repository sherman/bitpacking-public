# Performance lessons

Judge a change by **elapsed time per block through the public API**.
The same kernel can behave differently when a caller changes width on
every block. Use the measurements below to decide what to check next.

| If you are changing… | Read about… |
|---|---|
| Packed bytes, SIMD lanes or the number of blocks per call | [The 16-stream format, masking and the Java/Rust comparison](performance/format.md) |
| Method size, helper order or vector stores | [C1 and C2 inlining, compilation limits and temporary arrays](performance/compilation.md) |
| Width switches, static methods or caller state | [Dispatch, local variables and register allocation](performance/dispatch.md) |
| Delta packing, splitting or unrolling a loop | [Strict gaps, address dependencies and prefix sums](performance/kernels.md) |
| Load order or acquire fences | [Mask reuse, register pressure and stack placement](performance/scheduling.md) |
| A benchmark or a performance claim | [Workloads, independent samples, counters and uncertainty](performance/measurement.md) |

Unless stated otherwise, the measurements describe a Ryzen 9 9900X3D
with HotSpot 25.0.1. Each lesson names the revisions tested. Results
can change with the CPU, JDK, caller and width distribution.

For the algorithms, see the [128-value AVX-512 walkthrough](vector-kernels.md).

## Before accepting a change

1. Preserve the 16-stream format. Check bytes and cross-decode between
   backends for each affected block size, width and mode.
2. Run the [paired JMH harness](../benchmarks/harness/README.md#run-a-comparison)
   on representative workloads. For dispatch, test fixed and changing
   widths with one and 16 calls. Confirm suspected changes in fresh JVMs.
3. Inspect the compiled caller and kernel. Check inlining, allocation,
   repeated constants, spills and buffer placement. Collect counters
   separately from timing.
4. [Regenerate and test](../README.md#build-and-test) the affected
   backends. Verify that shipped classes match the measured build.

When evidence changes a decision, update the relevant topic with the
revision, key result, limits and conditions for retesting. Keep individual
runs, charts and replay archives local under `benchmarks/results/`.
