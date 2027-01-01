## Worklog

Keep one worklog of the goal or long task, current instructions, owners, unfinished work, and decisions. Reconcile new guidance with work already underway and update the relevant entries. Record decisions and their consequences, and notify affected agents directly, one-to-one. After compaction or handoff, read the worklog and check current state before continuing.

## Performance improvements

Read the relevant topic in [Performance lessons](docs/performance-lessons.md) before revisiting a kernel or dispatch decision. When evidence changes a decision, update the topic with the revision, result and conditions for retesting. Keep individual studies and detailed measurements local under `benchmarks/results/`.

Judge improvements by elapsed time per block on representative workloads. Use assembly and counters to explain the result.

### Kernels

- Preserve the 16-stream format. Check packed bytes and cross-decode between backends for each affected block size.
- Specialize in the generator. Duplication in generated Java is fine. Prefer width switches with direct calls over polymorphic lookup tables when widths vary.
- Remove redundant vector operations, shorten dependency chains and keep fewer vectors live at once. Check whether splitting or unrolling adds loads, bounds checks or spills. Scope scheduling fences to architectures where they help.
- Keep [KernelInliningTest](src/test/java/io/github/sherman/bitpacking/KernelInliningTest.java) current and verify actual C2 inlining. Constant-pool changes can enlarge untouched methods.
- Avoid shaping signatures or class hierarchies around one caller's register allocation. Verify caller-dependent gains in a second realistic caller.

### Measurement

- Use the [paired JMH harness](benchmarks/harness/README.md). Screen affected widths, modes and operations separately. For dispatch changes, test fixed and changing widths with 1 and 16 calls.
- Isolate changes with controls. Confirm promising gains and suspected regressions in fresh JVMs. Report uncertainty.
- Collect counters separately from timing. Inspect C2 callers and kernels for spills, unexpected calls and allocations. Check buffer alignment and stack placement when results vary.
- Record the CPU, JDK and backend. Recheck compiler-sensitive results after JDK changes. Verify that regenerated sources and shipped classes match the benchmarked implementation.
