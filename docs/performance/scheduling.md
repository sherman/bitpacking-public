# Load scheduling, mask reuse and spills

[Performance lessons](../performance-lessons.md)

When C2 moves loads earlier, more vector values can be live at once.
Look for **repeated constants as well as stack traffic**. Either can
increase even when the Java arithmetic stays the same.

On the Ryzen 9 9900X3D with HotSpot 25.0.1 and `-XX:UseAVX=2`, guarded
`VarHandle.acquireFence()` calls constrained C2's scheduling without
emitting a hardware fence on the measured paths. The codec is correct
without these fences. Their performance effect depends on the compiler
and target. An eight-lane Arm SVE backend can emit a hardware barrier.
Keep the [x86-64 and eight-lane guard](../../src/main/java/io/github/sherman/bitpacking/KernelConfig.java)
at each AVX2 site. A wrapper left 11 calls in each half of a 29-bit strictly
sorted encoder at `767c38f`.

## Count repeated mask broadcasts

At `2a06ecb` the 256-value AVX2 sorted encoder separated successive
rows inside each group of eight streams at widths 4–32. There are 15
boundaries per group and two groups per block. We disabled only the
guard. The 32 width classes had identical bytecode across builds.

At 13 bits, C2 broadcast the field mask `0x1fff` once and reused it.
Without fences, it repeatedly broadcast the same constant from the
same address. Count the `vpbroadcastd` instructions for that mask
separately from broadcasts of unrelated constants.

| Sorted, 13 bits | Fences on | Fences off |
|---|---:|---:|
| Field-mask broadcasts | 1 | 30 |
| Peak live vector registers | 7 | 16 |
| Vector saves and reloads | 0 | 0 |
| Instructions through the first return | 249 | 278 |

At 24 bits, strictly sorted compression uses an all-ones vector to
[invert completed words](kernels.md#adjust-strict-gaps-once-per-packed-word).
C2 built it with `vpcmpeqd` once with fences and 24 times without.
Without fences that path also had 12 vector saves and 15 reloads.
Ordinary sorted compression at the same width kept one field-mask
broadcast in both builds but went from zero stack moves to 11 saves
and 17 reloads.

## Measure the entire schedule

The earlier screen at `1305e6d` found a higher mean time without
per-row fences in 87 of 92 fixed-width comparisons. Each case used
four groups. The later comparison at `2a06ecb` used a shuffled stream
of 32,768 adjacent blocks with 1,024 occurrences of each width. The
caller supplied the width every time.

| Mode | Calls | Fences on, ns/block | Off, ns/block | Change when disabled | Individual 95% interval |
|---|---:|---:|---:|---:|---:|
| Sorted | 1 | 28.582 | 32.489 | +13.67% | +11.36% to +16.23% |
| Sorted | 16 | 25.925 | 29.665 | +14.43% | +12.48% to +16.36% |
| Strictly sorted | 1 | 29.839 | 34.040 | +14.08% | +11.89% to +16.05% |
| Strictly sorted | 16 | 26.982 | 31.079 | +15.19% | +13.95% to +16.41% |

Each comparison used eight [paired groups](measurement.md). All
32 groups favored the fenced build. Each Holm-adjusted p-value was
0.03125 across the four comparisons. Separate workers retired 26.375
more instructions per sorted block and about 35.22 more per strictly
sorted block without fences. The totals agreed with the mean assembly
counts to within 0.001 instructions per block.

This measures the entire policy. It cannot isolate the time spent
rebuilding masks or show that every boundary helps. The [25-bit
split](kernels.md#count-the-work-added-by-a-split) also cut broadcasts
from 30 to one, yet added checks and took longer. After a generator
or JDK change, count broadcasts, spills, folded loads and checks, then
remeasure the public calls.

## Why widths 1–3 differ

Many deltas feed a single packed word at narrow widths. A three-group
screen against `556195e` varied both the OR tree and the fences. Each
number counts 32-byte vector saves in the ordinary sorted encoder.

| Schedule | 1 bit | 2 bits | 3 bits |
|---|---:|---:|---:|
| Sequential OR, fenced | 11 | 13 | 2 |
| Balanced OR, fenced | 11 | 13 | 2 |
| Sequential OR, unfenced | 1 | 1 | 0 |
| Balanced OR, unfenced | 0 | 0 | 0 |

Only the balanced tree with freely scheduled loads avoided spills at
all three widths in both sorted modes. The generated encoders use that
combination. Plain compression still separates successive eight-lane
loads, including the boundary between the two groups.

## Decoding 256 values

All three AVX2 modes share the [same unpacker](../../tools/plain256/generate.py).
It separates output rows at widths 3–32. At 1 and 2 bits every row
uses the same packed word per stream. The unpacker reloads the input
every four rows and fences only between those groups. Reloading keeps
fewer vectors live across the stores.

## Decoding 128 values

The [generator](../../tools/fallback128/generate.py) unrolls the
eight-lane decoder in row order. It loads the partial final word
[early](compilation.md#put-helper-calls-before-the-vector-work) and
stores both halves of each row together. On AVX2, three guarded fences
after rows 2, 4 and 6 limit how far C2 can move subsequent loads.

Compared with the loop at `b1decb9`, the complete change cut elapsed
time per block in all six workloads with shuffled widths 1–32.
Each case used nine [paired groups](measurement.md). All six Holm-adjusted
p-values were 0.0234.

| AVX2 decoding | 1 call | 16 calls |
|---|---:|---:|
| Plain | −17.38% | −17.79% |
| Sorted | −10.79% | −11.68% |
| Strictly sorted | −10.82% | −11.55% |

In the 16-call plain profile, the unrolled paths averaged 40.6 fewer
`cmp` and `jae` instructions and 35.1 fewer `lea`, `movslq` and `add`
instructions per block. The worker retired 75.69 fewer instructions
per block.

Three fences give every width the same schedule. They prevented the
spills and repeated field-mask broadcasts seen without fences. The
plain screen compared three fences with seven at all 32 fixed widths.
The median change was +0.04% at one call and +0.14% at 16 calls, with
only one paired group per case.

We directly compared the loop, three fences and seven fences at fixed
widths 19, 23 and 32. The three-fence decoder beat the loop in all six
cases. No difference between three and seven passed the Holm cutoff.
At 23 bits, 16 calls took 2.03% longer with three fences (individual
95% interval +0.39% to +3.92%, adjusted p = 0.1406). Retest that case
and the shuffled workload after changing HotSpot or the generator.

The fixed 19-bit loop spilled across a page boundary. Neither 19 nor
20 bits had that placement in the shuffled workers. Check the stack
slot before generalizing the size of a fixed-width improvement.

### Earlier loop schedule

At `2a06ecb` C2 loaded both groups of eight streams before storing
any results. One guarded fence after the eighth store in the loop
kept the next group's loads after the current stores. At 26 bits the
original saved six vectors and reloaded seven. The new schedule needed
neither.

| Build | Fenced widths | Saves + reloads across 32 compiled unpackers |
|---|---:|---:|
| Original | 0 | 139 |
| First selection, timed with shuffled widths | 20 | 10 |
| Final selection at `5512c77` | 23 | 4 |

For the first 20 selected widths, plain decoding with 16 calls took
6.98% less time on average with spills kept inside a page. Shuffling
widths 1–32 reduced the gain to 3.24% (individual 95% interval 1.71%
to 4.73% less time). The single-call plain shuffle was inconclusive.
These timings apply to the **20-width build**. We checked the final
selection against 192 compiled paths across 32 widths, three modes
and two call counts.

The loop at `5512c77` fenced widths 4–5, 8–10, 12–18 and 21–31. We kept
the original schedule at the seven widths without spills and at 19
and 20 bits. Three additions explain why counting spills alone is
insufficient.

- **10 bits.** Two whole words per stream yield six rows before the
  two-byte tail. At 11 bits they yield five. The original kernels peaked
  at 17 and 15 live vector values respectively. Only 10 bits spilled.
  We favored the 3.34% improvement for 16 consecutive plain calls
  despite a 2.32% slowdown for one iteration of the same loop. A direct
  call without the loop took 3.24% less time. Warming with either trip
  count preserved the direction. C2 produced the same decoder for each
  caller within a build.
- **14 and 15 bits.** Removing a page-crossing spill nearly halved the
  time. When the spill fit inside a cache line, median time fell 1.13%
  and 0.37%. At 19 and 20 bits it rose 0.91% and 0.16%. The placement
  sweep used one JVM per build and width. All positions shared the same
  compilation, so the sweep cannot estimate variation across JVMs.

Check output reuse too. In a separate 10-bit loop of 16 calls, repeatedly
writing one output position cost 3.53–3.86% with the fence. Advancing
the output reduced the difference to under 1% at the same starting
addresses. This changes the working set and which stores cross pages.
Retest both call counts and stack placement after JDK or loop changes.
A JDK 27.0.1.1 probe already produced different plain code with the same
spill count in both earlier builds.

## Test the AVX-512 path separately

- **256-value AVX-512 plain decoding.** Against `2a06ecb`, a boundary
  every four packed loads reduced peak live vector registers at 28 bits
  from 20 to nine. Neither version spilled. The prototype changed 12, 14,
  17–22, 26–28 and 30 bits. Each improved for 16 fixed-width calls
  (3.44% less time on average). Single fixed-width calls were inconclusive.
  With widths 1–32 shuffled, a single call at output page offset 16 took
  3.55% less time. The other three combinations of call count and alignment
  were inconclusive after correction. The encoding screen found higher
  times in both sorted modes. Recheck both output alignments and allocation
  after JDK changes. A JDK 27.0.1.1 probe allocated 660 bytes per block in
  both builds, compared with zero on 25.0.1.
- **Width detection.** At `2a06ecb` on AVX-512, an acquire
  fence per input row cut the time for a single plain width check by 4.42%
  for 128 values and 3.08% for 256. With 16 calls it increased time by
  1.90% and 22.60%, respectively. C2 left two loop backedges in the
  256-value detector. The worker retired about 46 more instructions and
  11 more branches per block. Recheck unrolling and both call counts if
  the reduction loop or JDK changes.

## Check the stack address before explaining a spike

In the 13-bit sorted encoder at `1305e6d` a 32-byte spill at offset
4,080 crossed a 4 KiB page. At 4,064 it fit. Moving the 16-call loop's
spill from 4,064 to 4,080 raised the median from 12.12 to 22.19 ns/block.
The later kernel at `2a06ecb` had no such spill. Moving the caller's
initial values, offsets and widths through 64 cache lines did not
reproduce the roughly 2 ns gap between groups of JVMs.

An untimed JDK 27.0.1.1 probe of the earlier kernel also found no such
spill. With or without a fence after row eight, both versions allocated
four temporary byte arrays per block, 256 bytes with 64-byte alignment
and 192 bytes with ordinary alignment. Recheck allocation, load order
and the current assembly before attributing a new spike to an old cause.
