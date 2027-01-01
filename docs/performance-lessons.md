# Performance lessons

Measure **time per block through the public API**. A faster kernel can lose
its advantage when the caller changes width on every block. Use the generated
code and counters to explain the result.

Unless stated otherwise, these studies used 256-value blocks on a Ryzen 9
9900X3D with HotSpot 25.0.1. The numbers describe the revisions tested.
For the algorithms, see the [128-value AVX-512 walkthrough](vector-kernels.md).

## Keep packed bytes independent of vector width

AVX2 handles each row of 16 streams in two groups of eight. AVX-512 handles
the same row in one vector. The [decoder study][decode] verified identical
bytes and cross-decoding on 12,288 blocks across all widths and modes.

An [eight-stream prototype][format] matched Rust `BitPacker8x` 0.9.3 for
plain inputs that fit. With both Java encoders masking fields, eight streams
saved 1.9% for one call and 4.6% for 16 calls, averaging widths 1–32 equally.
The one-call result reversed in one process order. Below 32 bits the layouts
need different decoders. We kept 16 streams (`086d21f`, `6ecdc84`). Revisit
the format if the workload justifies supporting both layouts. Compare
masking, width selection and dispatch frequency separately.

## Check what C2 compiled

**Protect inlining.** An unrelated edit moved a mask to a higher constant
pool index. Eight `ldc` instructions became `ldc_w`. The 128-value, 16-bit
encoder grew from 325 to 333 bytes without a source change. It exceeded
that JVM's `FreqInlineSize` of 325 bytes. The [extra call][inline] cost
13 instructions per block (`1d58372`). After regeneration, run
[KernelInliningTest][guard] to check eligibility and inspect the caller's
inlining log to see what C2 actually did.

**Check the path to C2.** An early version of the unrolled encoders
with inverted strict gaps allocated zero bytes after a 1–32 shuffle.
Training a separate writer on 6, 9 and 16 bits exposed a failure in the
6-bit strictly sorted encoder and both 9-bit encoders. C1 ran out of
virtual registers at tier 3. Some JVMs still reached C2 and allocated
nothing. Others kept tier 2 code that allocated 14,912–16,064 bytes per
affected block.

At 6 and 9 bits we moved the first three rows of the first group into
a helper. C1 compiled the shorter methods and C2 inlined the early call.
Adding a matching helper at the start of the second group cost 64 bytes
per block in the same writer. Check compilation logs and allocation under
several width mixes after generator or JDK changes. A C2 dump alone can
miss the failure.

**Put the helper calls before the vector work.** When we [extended the
unrolled encoders][expanded] beyond `556195e`, some four-row helpers
exceeded `FreqInlineSize`. At 15 and 17–31 bits, three consecutive calls
of three rows each let C1 compile the method. C2 sometimes reached
`NodeCountInliningCutoff` at the third call, leaving 128 bytes of
allocation per block. Nesting the calls (`firstRows` → `first6Rows` →
`first3Rows`) lets C2 consider all three before expanding the vector
operations. It inlined all the expected helpers in the fixed and shuffled
diagnostics. Check both the inlining log and allocation when changing
the order or number of rows.

**Check vector stores even after successful inlining.** Fixed widths
and a shuffle of all 32 widths showed zero allocation. A separate
writer trained on widths 30, 9 and 16 exposed an occasional `byte[32]`
at `reinterpretAsBytes()`. C2 stored the same vector to the temporary
and the output. When prefix helpers write complete words, use
`reinterpretShape(ByteVector.SPECIES_256, 0)` for full-word stores
throughout the encoder. With the shape explicit only in the helpers,
one 27-bit run still allocated 192 bytes per block.

The [independent repeat][expanded] counted JVMs that allocated on
the first width listed after 3.2 seconds of warmup in sorted mode.

| Widths | Tier 3 | `556195e` | Initial unroll | Explicit shape |
|---|---|---:|---:|---:|
| 30, 9, 16 | Default | 1/32 | 5/32 | 0/32 |
| 27, 9, 16 | Delayed | 3/32 | 9/32 | 0/32 |

The delayed runs used `Tier3DelayOn=1` and `Tier3DelayOff=1`.
The unchanged 6- and 16-bit kernels also sometimes allocated when
trained with 9 bits. Retest small mixes of odd and even widths on
each new JDK. Measure thread allocation alongside the inlining logs.

**Give each switch arm a concrete target.** With shuffled widths 1–32,
`KERNELS[bits]` left a virtual call in the AVX2 plain encoder. Across six
operations the table took about 22% longer than a switch using the same
per-width classes. The [generator] splits dispatch at 16 and specializes
modes even where this duplicates Java. Recheck both switch halves when
changing signatures or extracting helpers (`ceb32f6`, `da6ffe5`).

**Keep the 128-value fallback decoder's single switch.** At `27f129b`,
splitting the 476-byte `unpackPreferred` at width 16 let C2 inline both
dispatch and unpacking into the caller at fixed widths 1–12, 16 and 32.
In both sorted modes this left calls to `prefix` in the restore loop. At
8 bits HotSpot reported `NodeCountInliningCutoff` for two of the four
calls. A separate reader using the default object alignment allocated
1,024 bytes per block with the split and zero with the original switch.
Forcing the original dispatch to inline reproduced the allocation in JMH.
With shuffled widths, fresh one-call tests took 2.27% longer for plain,
2.59% longer for sorted and 1.51% longer for strictly sorted decoding.

Moving the 32 unpackers to [per-width classes][fallback128] while keeping
one switch preserved the inlining decisions on JDK 25.0.1 with AVX2.
At fixed widths C2 inlined the unpacker into the switch for widths 1–12,
16 and 32. The switch stayed separate from the caller. Recheck both
fixed and changing widths after changes to C2 or the restore loop.
The shuffled runs alone missed the allocation caused by splitting the switch.

**Separate caller effects from kernel improvements.** The [AVX2 fallback][fallback]
uses static per-width methods. In the original field-reading loop, static
plain compression took 6.8% longer than shared instances for one call and
10.7% longer for 16 across eight fixed widths.

In the study against `52cbf3c`, both callers saved the block count and stable
array references in locals. Static plain compression differed by −0.03%
at each call count.
With shuffled widths 1–32, fresh checks found that static calls cut
single-block sorted compression time by 5.14% and strictly sorted compression
time by 5.74%. The 23 split wrappers shrank from 38 to 35 bytes, meeting
HotSpot's `MaxInlineSize` limit. C2 inlined them in the static caller.
At 16 calls the public encoder stayed out of line and the gain was inconclusive.

Check individual widths when one width dominates. In fresh one-call tests,
3-bit sorted decoding took 0.53% longer and 16-bit sorted compression took
1.72% longer with static methods. Neither result passed Holm correction
across the 11 fixed-width checks.

Use parameters or locals when the loop can safely keep the same
references. Read the width, offset and initial value for each block.
Compare the `Native` and `NativeFields` JMH loops and recheck inlining after
caller or JDK changes.

AVX-512 keeps static methods. In the width-9 instance experiment against
`c8a9a98`, two callers of the same plain decoder showed opposite changes
in scalar stack loads per loop iteration.

| Caller | Static | Instance | Time per block with instances |
|---|---:|---:|---|
| JMH, one call at a fixed width | 9 | 1 | −15.85% |
| Page reader advancing by the returned byte count | 7 | 8 | Assembly only |

Adding `this` shifted argument registers. C2 chose where to keep each
caller's live values. The all-width prototype also added explicit returns
to keep the switches small. With changing widths, all 12 individual 95%
intervals for the time change included zero. Retest with the target caller.

## Follow the dependencies

**Count the work added by a split.** Two passes reduced register pressure
in the 26-, 30- and 31-bit fallback packers (`1910ab3`). In a [25-bit
trial][split] the split removed a vector spill but repeated loads and
subtractions for a field crossing the boundary. C2 also emitted more bounds
checks. Sorted compression took 6.13% longer at 16 calls. Check the work
on both sides of each proposed split.

**Adjust strict gaps once per packed word.** In 32-bit arithmetic,
`current - previous - 1` equals `~(previous - current)`. For strictly
sorted blocks of 256 integers, the AVX2 encoder packs reversed differences,
then inverts each complete word before storing it. Carry any remaining
bits forward uninverted. Every stored bit belongs to a field, including
the final half-word at odd widths. At width `b`, this replaces 32 vector
subtractions of one with `2 × ceil(b / 2)` vector XORs per block.

At 6, 9 and 16 bits, combining this change with unrolling cut strictly
sorted compression time by 4.7–7.5% for one call and 3.0–4.1% for 16
calls against `1bc3605`.

The two sorted modes improved in 11 of 12 [fixed-width tests][unroll]
after Holm correction. One sorted call at 6 bits was inconclusive. With widths 1–32
shuffled, the three new kernels handled only 3 of every 32 blocks on
average. None of the four shuffled comparisons passed Holm correction.

**Compare the arithmetic change with the combined kernel.** At 31
and 32 bits, replacing 32 subtractions takes 32 XORs. At 24 bits,
changing only the formula in the split kernel gave inconclusive results.
Combining both groups in one compiled method removed a call and five
range checks at 24 bits. Strictly sorted time fell 6.41% for one call
and 7.87% for 16 calls.

Against `556195e`, [the other 29 widths][expanded] improved in 111 of
116 fixed-width comparisons after the planned Holm corrections. All 58
strictly sorted cases improved. Sorted compression was inconclusive
at 4, 5 and 13 bits for one call and at 5 and 28 bits for 16 calls.
Adjusting across both versions of the fixed-width study together
left 107 improvements and no confirmed slowdowns.

With the caller supplying a shuffled width from 1–32 for each block,
sorted compression took 7.56% less time for one call and 13.75% less
for 16. Strictly sorted compression took 9.74% and 13.73% less time,
respectively. In the 16-call diagnostics C2 inlined the new dispatch
into the caller and left the old one out of line. Recheck the caller,
width distribution and working set when interpreting these gains.

**Isolate the carry in sorted decoding.** The [eight-lane scan][scan] computes
prefix sums independently for four vectors, then adds each vector's last
lane to the running total. We kept precomputed integer masks and the lane-7
carry. Across seven widths, [adding a half-vector step][hybrid] saved 0.132 ns
per sorted block but cost 0.151 ns per strictly sorted block for one call.
It saved about 0.43 ns per block in both 16-call loops. Revisit that step
for long runs at one width (`699540e` → `9826561`).

**Check addresses as well as vector arithmetic.** Some compiled sorted
encoders at 1, 3, 5, 7 and 9 bits recovered an input offset from a vector
register before the second group. Advancing the index by eight avoided
that dependency. We used the same update in all nine looped encoders
per sorted mode (`ceb32f6`). The preferred-width loops retain that update.
The eight-lane sorted kernels now use constant offsets.

## Test scheduling, placement and allocation together

- **Scheduling.** Removing per-row acquire fences increased mean time in
  87 of 92 cases across both sorted modes in the AVX2 screen. C2 sometimes moved
  loads earlier and spilled vectors. No hardware fence appeared in those
  kernels. Keep the [eight-lane x86-64 guard][config] at each site. A wrapper
  left 11 calls in each half of a 29-bit strictly sorted encoder (`767c38f`).
- **128-value AVX2 decoding.** At `2a06ecb` on a Ryzen 9 9900X3D and
  HotSpot 25.0.1, C2 loaded both groups of eight streams before storing
  any results. One guarded acquire fence at the end of the [unpacking
  loop][fallback128] kept the next group's loads after the current stores.
  At the first 20 selected widths, plain decoding with 16 calls took 6.98%
  less time on average (geometric mean) with spills kept inside a page.
  That build took 3.24% less time for 16 plain calls with widths 1–32
  shuffled. The single-call shuffle was inconclusive.
- **Select widths by workload.** The revised generator also includes 10,
  14 and 15 bits. At 10 bits, two complete words per stream yield six rows
  before unpacking the two-byte tail. At 11 bits they yield five. The
  original kernels peaked at 17 and 15 live vector values respectively.
  Only 10 bits spilled. We favor its 3.34% gain over 16 consecutive plain
  calls despite a 2.32% slowdown for one call in the same counted loop.
  A direct call without that loop took 3.24% less time with the fence.
  C2 produced the same decoder for each caller within a build. Warming
  the loop with one or 16 calls preserved the sign of the measured effect.
  Test a direct call separately from one iteration of a counted loop.
  Check buffer reuse too. In a separate 16-call loop, writing repeatedly
  to the same output position cost 3.53–3.86% with the fence. Advancing
  the output reduced the difference to under 1% at the same starting
  addresses. This changes the working set and which stores cross pages.
  At 14 and 15 bits removing a page-crossing spill nearly halved the time
  in the placement sweep. When the spill fit in a cache line, median time
  fell by 1.13% and 0.37%. At 19 and 20 bits it rose by 0.91% and 0.16%.
  Keep the original schedule there and at all seven widths without spills.
  The sweep used one JVM per build and width. Recheck both call counts and
  stack positions after JDK or loop changes. JDK 27.0.1.1 already emitted
  different plain code with the same spill count in both earlier builds.
- **Very narrow widths.** At 1, 2 and 3 bits the first unrolled sorted
  encoders with per-row fences spilled 11, 13 and 2 vectors respectively.
  Removing the fences still left one spill at 1 and 2 bits with a
  sequential OR chain. Keeping the original balanced OR tree and omitting
  fences removed all three widths' spills. Recheck both choices together
  if the instruction scheduler changes.
- **Placement.** In the earlier 13-bit sorted encoder a 32-byte stack spill
  at offset 4,080 crossed a 4 KiB page. At 4,064 it fit. Forcing the spill
  to cross the page in the 16-call loop reproduced the spike. When results
  vary, check stack placement as well as input and output alignment.
  In the [later 13-bit kernel][expanded] we saw no such spill. Moving the
  caller's initial values, offsets and widths through 64 cache lines did
  not reproduce the roughly 2 ns gap between groups of JVMs. Check the
  current assembly before attributing a new spike to an old cause.
- **JDK changes.** An untimed JDK 27.0.1.1 probe of that earlier kernel
  found no such spill, but four temporary byte arrays per block with or
  without the fence. Recheck allocations, load order and assembly after
  changing the JVM or vector backend.

## Before accepting a change

1. Use the [paired JMH harness][harness] against the current revision. Screen
   each affected mode, operation and width. For dispatch, compare fixed and
   shuffled widths with one and 16 ordinary calls. Supply the width per block.
2. Isolate each change with a control. Confirm gains and suspected regressions
   in fresh JVMs. Count each randomized ABBA or BAAB group as one observation.
   Report intervals and which comparisons share a correction. Collect counters
   separately. An inconclusive screen can still hide a regression.
3. [Regenerate and test][build] the affected backends. Compare packed bytes,
   cross-decode within each block size and verify that the library classes
   match the ones measured.

<details>
<summary>Where to find the original experiments</summary>

The linked studies and source files are in Git. For the other experiments,
the following directory names identify local archives under
`benchmarks/results/` when available. Run `git show <revision>` for the
implementation decisions above.

| Question | Local archive |
|---|---|
| Switch or indexed table | `8d5baee-avx2-sealed256` |
| 128-value fallback decoder switch and per-width classes | `27f129b-fallback128-split`, `27f129b-fallback128-classes` |
| Scheduling the two groups in 128-value AVX2 decoding | `2a06ecb-avx2-128-fences` |
| Caller and buffer effects in 10-bit AVX2 decoding | `2a06ecb-avx2-128-width10` |
| Unrolling, inverted strict gaps and C1 compilation | `1bc3605-avx2-sorted256` |
| Combining both groups at the remaining widths, nested helpers and narrow OR trees | `556195e-avx2-sorted-widths` |
| Second-group input offset | `8d5baee-avx2-offset-scope` |
| Static or instance methods | `3dc0407-avx2-static256`, `c8a9a98-avx512-receivers256` |
| Caller state and dispatch | `52cbf3c-avx2-sequential256`, `52cbf3c-avx2-alias-groups256`, `52cbf3c-avx2-local-dispatch256` |
| Two passes and prefix scan | `9826561-avx2-pack25-28`, `6ecdc84-avx2-scan-harness` |
| Stack placement and scheduling | `1305e6d-avx2-ordered256`, `1305e6d-avx2-ordered256-selective` |
| JDK comparison | `1305e6d-avx2-pack13-jdk27` |

</details>

[format]: ../benchmarks/experiments/avx2-plain256/README.md#final-results
[decode]: ../benchmarks/experiments/avx2-plain256/decoding.md
[inline]: ../benchmarks/results/f61c04c-profile-16/encode-investigation/README.md
[guard]: ../src/test/java/io/github/sherman/bitpacking/KernelInliningTest.java
[generator]: ../tools/plain256/generate.py
[unroll]: ../benchmarks/results/1bc3605-avx2-sorted256/final/README.md
[expanded]: ../benchmarks/results/556195e-avx2-sorted-widths/final/README.md
[fallback128]: ../tools/fallback128/generate.py
[fallback]: ../src/main/java/io/github/sherman/bitpacking/Block256Fallback.java
[split]: ../WORKLOG.md#retest-two-pass-avx2-packing-for-25-and-28-bits
[scan]: ../src/main/java/io/github/sherman/bitpacking/PreferredVectorSupport.java
[hybrid]: ../WORKLOG.md#keep-the-tuned-full-vector-scan-for-256-value-decoding
[config]: ../src/main/java/io/github/sherman/bitpacking/KernelConfig.java
[harness]: ../benchmarks/harness/README.md#run-a-comparison
[build]: ../README.md#build-and-test
