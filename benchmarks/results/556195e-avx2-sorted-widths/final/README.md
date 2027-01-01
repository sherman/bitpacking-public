# AVX2 sorted compression across the remaining 29 widths

We compared the 256-value encoders with `556195e`. That revision already
combined the two groups of eight streams at 6, 9 and 16 bits. We kept those
three kernels byte for byte and applied the approach to the other widths.
Of 116 fixed-width comparisons, **111 improved** after Holm correction
and 5 were inconclusive. All four shuffled tests showed a reduction after Holm correction.

## When each block has its own width

A caller supplied a width, initial value and offsets for each block. The
stream contained 32,768 blocks with exactly 1,024 occurrences of each
width from 1 to 32. The width changed 31,742 times. Sixteen calls means
sixteen ordinary calls in a loop. All times are nanoseconds per block.

| Mode | Calls | Baseline ns | Tested ns | Time change | Individual 95% interval | Holm p | Faster groups |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Sorted | 1 | 31.218 | 28.859 | **−7.56%** | −8.36% to −6.76% | 0.0001 | 16/16 |
| Sorted | 16 | 29.966 | 25.846 | **−13.75%** | −14.83% to −12.67% | 0.0001 | 16/16 |
| Strictly sorted | 1 | 33.024 | 29.808 | **−9.74%** | −11.15% to −8.29% | 0.0001 | 16/16 |
| Strictly sorted | 16 | 31.518 | 27.191 | **−13.73%** | −14.88% to −12.56% | 0.0001 | 16/16 |

## When the width stays fixed

The next table gives equal weight to each of the 29 changed widths. It
uses geometric means of the fixed-width times. The next-to-last column
combines the median paired change at each width the same way. The
shuffled stream above measures a different workload. Both the width
sequence and the size of the working set change.

| Mode | Calls | Baseline ns | Tested ns | Time change | Using group medians | Faster after Holm |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Sorted | 1 | 12.350 | 11.652 | −5.65% | −5.81% | 26/29 |
| Sorted | 16 | 11.294 | 10.777 | −4.58% | −4.43% | 27/29 |
| Strictly sorted | 1 | 12.766 | 11.884 | −6.91% | −7.00% | 29/29 |
| Strictly sorted | 16 | 11.705 | 10.905 | −6.83% | −6.72% | 29/29 |

Negative means less time. **Bold** marks a reduction with Holm p ≤ 0.05.
Each cell compares one mode, width and call count against the same case
in `556195e`.

| Bits | Sorted ×1 | Sorted ×16 | Strictly sorted ×1 | Strictly sorted ×16 |
| ---: | ---: | ---: | ---: | ---: |
| 1 | **−2.91%** | **−1.31%** | **−5.22%** | **−0.86%** |
| 2 | **−2.73%** | **−1.58%** | **−4.86%** | **−2.79%** |
| 3 | **−5.18%** | **−0.78%** | **−7.15%** | **−1.91%** |
| 4 | −2.62% | **−5.58%** | **−5.30%** | **−5.17%** |
| 5 | −2.39% | −1.10% | **−5.84%** | **−2.40%** |
| 7 | **−2.07%** | **−1.51%** | **−5.40%** | **−3.07%** |
| 8 | **−3.21%** | **−2.00%** | **−6.51%** | **−4.92%** |
| 10 | **−2.29%** | **−1.34%** | **−5.32%** | **−4.17%** |
| 11 | **−5.42%** | **−4.15%** | **−7.39%** | **−6.96%** |
| 12 | **−6.71%** | **−3.79%** | **−8.28%** | **−5.88%** |
| 13 | −1.72% | **−4.87%** | **−8.20%** | **−8.22%** |
| 14 | **−7.14%** | **−4.22%** | **−6.60%** | **−7.44%** |
| 15 | **−5.75%** | **−4.25%** | **−8.57%** | **−8.72%** |
| 17 | **−5.70%** | **−4.42%** | **−7.40%** | **−8.07%** |
| 18 | **−8.68%** | **−4.16%** | **−7.64%** | **−7.33%** |
| 19 | **−5.02%** | **−3.78%** | **−9.38%** | **−6.99%** |
| 20 | **−6.11%** | **−4.68%** | **−8.54%** | **−7.09%** |
| 21 | **−7.63%** | **−5.29%** | **−7.20%** | **−8.60%** |
| 22 | **−5.45%** | **−6.67%** | **−6.43%** | **−8.98%** |
| 23 | **−4.16%** | **−7.02%** | **−7.30%** | **−9.15%** |
| 24 | **−9.76%** | **−5.73%** | **−6.41%** | **−7.87%** |
| 25 | **−7.53%** | **−6.22%** | **−6.65%** | **−7.74%** |
| 26 | **−8.58%** | **−4.01%** | **−6.96%** | **−7.21%** |
| 27 | **−7.54%** | **−5.47%** | **−7.27%** | **−7.73%** |
| 28 | **−8.37%** | −2.87% | **−5.73%** | **−9.14%** |
| 29 | **−5.64%** | **−6.78%** | **−6.54%** | **−7.61%** |
| 30 | **−7.38%** | **−8.66%** | **−9.98%** | **−9.54%** |
| 31 | **−8.04%** | **−9.62%** | **−5.46%** | **−10.47%** |
| 32 | **−7.40%** | **−9.93%** | **−6.63%** | **−11.08%** |

The time estimate favored the new code in 116 of 116 fixed cases.
In 115 cases it stayed lower in both JVM orders and after removing
any one group. We kept every completed group. A few slow JVMs moved
the geometric mean. These cases had the largest gaps between the
estimate and the median group change.

| Case | Time change | Median | Range after omitting one group | Faster groups |
| --- | ---: | ---: | ---: | ---: |
| 4 bits, sorted ×16 | −5.58% | −2.05% | −5.91% to −2.03% | 16/16 |
| 30 bits, strictly sorted ×1 | −9.98% | −6.98% | −10.63% to −6.71% | 15/16 |
| 3 bits, sorted ×1 | −5.18% | −2.22% | −5.57% to −2.94% | 12/16 |

All the inconclusive comparisons were in sorted mode. Their intervals
leave room for small slowdowns. We kept these widths in the same dispatch
because both strictly sorted cases improved at each of them.

| Bits | Calls | Time change | Individual 95% interval | Holm p | Faster groups |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 4 | 1 | −2.62% | −5.10% to +0.12% | 0.1768 | 14/16 |
| 5 | 1 | −2.39% | −4.99% to +0.30% | 0.1768 | 12/16 |
| 5 | 16 | −1.10% | −3.66% to +1.08% | 0.5038 | 12/16 |
| 13 | 1 | −1.72% | −4.49% to +1.05% | 0.2092 | 10/16 |
| 28 | 16 | −2.87% | −5.88% to +0.30% | 0.1406 | 11/16 |

In a separate experiment we moved the caller arrays through all 64
cache-line positions within a 4 KiB page. Giving each position equal
weight, sorted time fell 4.13% at 13 bits for one call and 6.61% at
28 bits for 16 calls. These results each use eight new groups and
Holm p = 0.03125 across four placement tests. The original measurements
remain inconclusive. The experiment could not explain the occasional
slow JVMs seen in the original sample.

## Why the approach depends on width

The [generator](../../../../tools/plain256/generate.py) emits both groups
with constant offsets. Previously six widths used a loop and 23 called
separate left and right kernels. The new code still reads 63 input vectors.
The successful C2 paths now have four or six range-check branches.
Both groups run in a single compiled method.

For strict gaps we use `current - previous - 1 == ~(previous - current)`
modulo 2³². Pack the low bits of the reversed differences, then complement
each complete output word. Carry any high bits into the next word unchanged.
At odd widths, invert the final half-word before narrowing. There are no
unused bits in the 16-stream format.

At width `b` the strict encoder replaces 32 extra vector subtractions with
`2 × ceil(b / 2)` XORs and uses an all-ones vector. At 31 and 32 bits the
XOR count reaches 32. The combined result at these widths also reflects
fewer calls and checks. A separate test kept the old split and changed
only the strict gap calculation. Eleven of 18 comparisons improved after
Holm correction, including the 16-call cases at 4, 8 and 11–15 bits.
At 24 bits both results were inconclusive. At 26 bits only one call
showed a clear reduction.

| Bits | How the generator keeps the kernel compilable |
|---|---|
| 1–3 | Extract three rows. Balance the ORs and omit per-row fences. |
| 4–10 | Extract three rows. Retain the x86-64 scheduling guard. |
| 11–14 and 32 | Extract four rows. Write complete words and return a carry only when needed. |
| 15 and 17–31 | Nest three helpers that handle three rows each. |
| 16 | Keep the existing method with no prefix helper. |

At 1–3 bits per-row fences in the first unrolled prototype caused spills.
Removing the fences alone still left one spill at 1 and 2 bits in sorted
mode. Keeping the original balanced OR tree as well eliminated those
spills. At wider widths a single large method could exhaust C1 virtual
registers. With three consecutive helper calls, C2 sometimes reached
`NodeCountInliningCutoff` before the third call and the separate writer
allocated 128 bytes per block. Nesting the calls let C2 see all three
before expanding the vector operations. The selected encoders had no
vector stack moves, hardware fences or measured allocation in the
JMH diagnostic JVMs.

## Checking for temporary byte arrays

The initial combined code sometimes allocated a temporary `byte[32]`
in a separate writer even after C2 inlined every helper. The writer
trained on widths 30, 9 and 16. This happened at 30 bits in 15 of 48
JVMs for the initial version and 2 of 48 for the baseline. With
30, 16 and 16 it happened in neither version across 16 JVMs apiece.

When prefix helpers write complete words, the selected code uses
`reinterpretShape(ByteVector.SPECIES_256, 0)` for every full-word
store in that encoder. This applies at 11–15 and 17–32 bits. With the
shape explicit only in the helpers, one 27-bit run still allocated
192 bytes per block under delayed tier 3. Here are the subsequent
independent repeats. Each entry counts JVMs that allocated on the
listed width after 3.2 seconds of warmup with that width, 9 and 16.
Delayed tier 3 uses `Tier3DelayOn=1` and `Tier3DelayOff=1`.

| Sorted bits | Tier 3 | Baseline | Initial combined | Selected |
| ---: | --- | ---: | ---: | ---: |
| 30 | Normal | 1/32 | 5/32 | 0/32 |
| 27 | Delayed | 3/32 | 9/32 | 0/32 |

These are diagnostic counts. They do not predict the incidence in
production. In separate checks the unchanged 6- and 16-bit encoders
also allocated occasionally when trained together with 9 bits.

## Protocol and checks

We used the [paired harness](../../../harness/README.md) with JMH 1.37 on
a Ryzen 9 9900X3D, Oracle HotSpot 25.0.1+8, `-XX:UseAVX=2`, G1, 64-byte
object alignment and disabled assertions. CPU 2 ran the worker. The first
input and output page offsets were 16 and 2,064. Width detection, setup
and validation stayed outside the timed region.

Each observation is one randomized ABBA or BAAB group of four fresh
JVMs. Fixed tests used four 200 ms warmups and three 200 ms measurements.
Shuffled tests used four 1,400 ms warmups and three 300 ms measurements.
We averaged iterations per JVM, then took geometric means. Confirmation
used 16 new groups per case, or 14 in the inversion control. No three-group
screen entered confirmation. Individual 95% intervals invert a two-sided
sign-flip test on paired log ratios under a common shift. We kept the
original Holm correction across 116 cases for the eight widths with
byte-identical class files in both candidates. The 21 updated widths use a fresh 84-case
family. Each shuffled confirmation has four cases. The inversion control
has 18. Including both versions in one adjustment per workload still
gives 107 fixed and 4 shuffled reductions among the selected
results. Counter JVMs were separate from all timing samples.

Seven files of 1,152 blocks matched byte for byte, with six cross-decodes
between JVMs. A reference packer checked 394,780 blocks per backend,
including every field value in every position through 16 bits. The AVX2
and AVX-512 fingerprints matched. Each of the 112 shipped classes matched
the measured build. The 29 changed classes added 53,836 uncompressed bytes.
Retest C1 compilation, C2 inlining, allocation and timing when the JDK,
caller or CPU changes. Performance here covers AVX2 only.
