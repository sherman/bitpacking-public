# AVX2 sorted compression at 6, 9 and 16 bits

We kept the new kernels for 256 integers. Eleven of twelve fixed-width
comparisons improved after Holm correction. A single sorted call at 6 bits
was inconclusive. The shuffled workload showed no clear change.

## How the encoder works

Each block has 16 streams. AVX2 processes eight at a time. At these three
widths the [generator](../../../../tools/plain256/generate.py) expands both
iterations of the old loop into one kernel per mode. The offsets are constants.
Only the first eight inputs need the caller's initial value. Both versions
read 63 input vectors. C2 reduced range-check branches from 13 to 4 at 6
and 16 bits and from 15 to 6 at 9 bits on the successful paths. Neither
version spilled a vector there.

The strictly sorted encoder uses the identity
`current - previous - 1 == ~(previous - current)` modulo 2³².
It packs the low bits of the reversed differences. Every output bit belongs
to a field, so complementing the completed word adjusts all of its fields
at once. If a field crosses a word boundary, the next accumulator receives
its uninverted high bits. At 9 bits each group ends with a half-word. The
encoder inverts it before narrowing to 16 bits.

The old strict path used 64 vector subtractions per block. The new one
uses 32, creates an all-ones vector once and issues 6, 10 or 16 vector XORs
at the respective widths. At 16 bits one call retired 401 instructions
before and 317 after, including the caller. These counts come from separate
diagnostic JVMs. The timing measures the combined effect of all changes.

## Why extract just the first three rows?

An early version passed a 1–32 allocation check. A separate writer trained
on just 6, 9 and 16 bits exposed a C1 tier 3 failure. HotSpot ran out of
virtual registers in the 6-bit strictly sorted method and both 9-bit methods.
JVMs that stayed at tier 2 allocated 14,912–16,064 bytes per affected block.

The first three rows fill 18 or 27 bits without a store. Extracting these
rows from the first group shortened the method enough for C1. C2 inlined
the helper in all 16 fixed and shuffled captures. A second such helper for
the other group cost 64 bytes per affected block in the writer. With one
early helper the final kernels allocated zero bytes after warmup in the
harness and in five width mixtures in the independent writer. No helper
was needed at 16 bits.

## Confirmation against `1bc3605`

Times are nanoseconds per 256 integers. Each invocation made one or 16
ordinary public calls. A negative change means less time. The 1–32 rows
use 32,768 consecutive blocks, shuffled with 1,024 occurrences of each
width. Only 3 of 32 widths changed.

| Width | Input | Calls | Loop ns | Tested ns | Time change | Individual 95% interval | Holm p | Faster groups |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| 6 | Sorted | 1 | 11.460 | 11.293 | −1.45% | −5.04% to +2.26% | 0.4751 | 10/12 |
| 6 | Sorted | 16 | 10.275 | 10.104 | −1.66% | −2.18% to −1.16% | 0.0059 | 12/12 |
| 6 | Strictly sorted | 1 | 11.705 | 11.152 | −4.73% | −7.07% to −2.30% | 0.0059 | 11/12 |
| 6 | Strictly sorted | 16 | 10.446 | 10.136 | −2.96% | −3.62% to −2.28% | 0.0059 | 12/12 |
| 9 | Sorted | 1 | 11.781 | 11.405 | −3.20% | −4.93% to −1.56% | 0.0073 | 11/12 |
| 9 | Sorted | 16 | 10.805 | 10.557 | −2.30% | −2.97% to −1.65% | 0.0059 | 12/12 |
| 9 | Strictly sorted | 1 | 12.294 | 11.705 | −4.79% | −7.89% to −1.56% | 0.0195 | 10/12 |
| 9 | Strictly sorted | 16 | 11.066 | 10.609 | −4.13% | −5.81% to −3.02% | 0.0059 | 12/12 |
| 16 | Sorted | 1 | 12.444 | 11.355 | −8.75% | −10.60% to −6.68% | 0.0059 | 12/12 |
| 16 | Sorted | 16 | 10.786 | 10.505 | −2.61% | −3.39% to −1.81% | 0.0059 | 12/12 |
| 16 | Strictly sorted | 1 | 12.242 | 11.319 | −7.54% | −9.23% to −5.98% | 0.0059 | 12/12 |
| 16 | Strictly sorted | 16 | 10.993 | 10.616 | −3.43% | −4.40% to −2.47% | 0.0059 | 12/12 |
| 1–32 | Sorted | 1 | 31.586 | 31.644 | +0.18% | −1.60% to +2.10% | 1.0000 | 5/10 |
| 1–32 | Sorted | 16 | 30.027 | 30.168 | +0.47% | −1.55% to +2.65% | 1.0000 | 5/10 |
| 1–32 | Strictly sorted | 1 | 33.788 | 33.086 | −2.08% | −3.84% to −0.28% | 0.1094 | 8/10 |
| 1–32 | Strictly sorted | 16 | 31.921 | 31.854 | −0.21% | −2.30% to +2.27% | 1.0000 | 5/10 |

The two orders disagreed for the single sorted call at 6 bits. One slow
JVM in each version increased the uncertainty. All observations are included.
For one strictly sorted call with shuffled widths the individual interval
excludes zero, but the adjusted p-value is 0.1094. These results do not
establish an overall speedup when widths vary.

## Measurement and correctness

We used the [paired harness](../../../harness/README.md) with JMH 1.37 on
a Ryzen 9 9900X3D, Oracle HotSpot 25.0.1+8, `-XX:UseAVX=2`, G1 and 64-byte
object alignment. One worker ran on CPU 2. Input and output began at page
offsets 16 and 2,064. Each caller supplied the width and initial value.
Width detection, preparation and validation were outside the timed region.

Each independent observation is an ABBA or BAAB group of four fresh JVMs.
A is the original loop and B the new implementation. The fixed cases used
four 200 ms warmups and three 200 ms measurements per JVM. Shuffled cases
used four 1,400 ms warmups and three 300 ms measurements. Confirmation
used 12 groups per fixed case and ten per shuffled case. The three-group
screen is excluded. We averaged iterations within each JVM and took geometric
means across JVMs. Individual intervals invert a paired sign-flip test on
log time ratios. Holm correction covers 12 fixed tests and four shuffled
tests separately.

The public API and 16-stream bytes are unchanged. Seven 1,152-block files
matched across builds and vector widths, with six cross-decodes. An
independent reference checked every possible strict field in every position
at the three widths. All 112 library classes matched the measured build.
Only the three affected classes changed, adding 20,331 uncompressed bytes.
Retest compilation tiers, allocation and elapsed time after JVM changes.
