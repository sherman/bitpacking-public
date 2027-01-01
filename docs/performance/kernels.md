# Sorted packing and prefix sums

[Performance lessons](../performance-lessons.md)

For 256-value blocks on AVX2, count what the change adds on the entire
path. A split can lower register pressure yet repeat work. A different
arithmetic identity can save instructions but leave the longest
dependency chain unchanged.

## Count the work added by a split

At `1910ab3` two passes reduced register pressure in the 26-, 30- and
31-bit fallback packers. A follow-up against `9826561` split the 25- and
28-bit packers after seven words, at bit 224 of each stream.

| Sorted packing, 16 calls | 25 bits | 28 bits |
|---|---:|---:|
| Field-mask broadcasts | 30 → 1 | 28 → 1 |
| Vector input reads | 63 → 67 | 63 → 63 |
| Vector subtractions | 64 → 68 | 64 → 64 |
| Bounds branches | 15 → 25 | 13 → 23 |
| Change in time per block | +6.13% | −1.12% |
| Individual 95% interval | +4.34% to +7.70% | −3.03% to +0.66% |

Both splits removed a spill. At 25 bits the ninth field occupies bits
200–224. Both loops need its delta. At 28 bits eight fields exactly
fill 224 bits but the extra checks remain. One sorted call at 28 bits
took 2.10% longer. The study stopped before either strictly sorted case
at 28 bits. We kept one pass at both widths. Revisit a split when it
avoids duplicate work and C2 eliminates the extra checks.

## Adjust strict gaps once per packed word

In 32-bit arithmetic, `current - previous - 1` equals `~(previous - current)`.
The strictly sorted encoder packs reversed differences, then inverts
each complete word before storing it. Carry any remaining bits forward
uninverted. Every stored bit belongs to a field, including the final
half-word at odd widths.

At width `b` this replaces 32 vector subtractions of one with
`2 × ceil(b / 2)` vector XORs per block. At 31 and 32 bits the counts
are equal. At 24 bits changing only the formula in the split kernel
gave inconclusive results. Combining both groups in one compiled method
also removed a call and five range checks. Strictly sorted time fell
6.41% for one call and 7.87% for 16.

## Separate fixed-width gains from stream gains

At 6, 9 and 16 bits, combining inversion with unrolling cut strictly
sorted compression time by 4.7–7.5% for one call and 3.0–4.1% for
16 against `1bc3605`. Across both sorted modes 11 of 12 fixed-width
tests improved after Holm correction. A single sorted call at 6 bits
was inconclusive. With widths 1–32 shuffled, only three blocks in 32
used a changed kernel on average. None of the four shuffled comparisons
passed correction. Those three kernels landed in `556195e`.

At `2a06ecb` we unrolled the remaining 29 widths. Against `556195e`,
111 of 116 fixed-width comparisons improved after the planned Holm
corrections, including all 58 strictly sorted cases. Sorted compression
was inconclusive at 4, 5 and 13 bits for one call and at 5 and 28 bits
for 16. Adjusting across both versions of the fixed-width study together
left 107 improvements and no confirmed slowdowns.

| Shuffled width per block | 1 call | 16 calls |
|---|---:|---:|
| Sorted | −7.56% | −13.75% |
| Strictly sorted | −9.74% | −13.73% |

In the 16-call diagnostics C2 inlined the new dispatch into the caller
and left the old one out of line. Recheck the [caller](dispatch.md),
width distribution and working set when interpreting these gains.

## Isolate the carry in sorted decoding

The [eight-lane scan](../../src/main/java/io/github/sherman/bitpacking/PreferredVectorSupport.java)
computes prefix sums independently for four vectors, then adds each
vector's last lane to the running total. The tuned scan used precomputed
integer masks and a lane-7 carry. The hybrid also finished each four-lane
half independently and added lane 3 to the upper half.

| Change in ns per block from adding the half-vector step | 1 call | 16 calls |
|---|---:|---:|
| Sorted | −0.132 | −0.428 |
| Strictly sorted | +0.151 | −0.424 |

Across seven fixed widths, the hybrid beat the original `6ecdc84` in
all 28 cases. Compared with the tuned scan, eight improved, five slowed
and 15 were inconclusive after correction across the 56 comparisons.
All five slowdowns came from single strictly sorted calls. We kept the
masks and carry and removed the extra step (`699540e` → `9826561`).
Revisit it for long runs at one width.

## Check address dependencies

Some compiled sorted encoders at 1, 3, 5, 7 and 9 bits recovered an
input offset from a vector register before the second group. Advancing
the input index by eight avoided that dependency. We used the same
update in all nine looped encoders per sorted mode (`ceb32f6`).
The preferred-width loops retain that update. The eight-lane sorted
kernels now use constant offsets. Check address calculations as well
as vector operations if a loop returns to this path.
