# Inlining, compilation tiers and allocation

[Performance lessons](../performance-lessons.md)

Check three things separately. Did the method fit the bytecode budget?
Did HotSpot compile the intended path? Did the running caller allocate?
Each has failed independently in this codec.

## An untouched method can grow

In the 128-value AVX-512 encoder at `f61c04c`, an unrelated edit moved
a mask to a higher constant pool index. Eight `ldc` instructions became
`ldc_w`. The 16-bit packer grew from 325 to 333 bytes, exceeding that
JVM's `FreqInlineSize` of 325. Forcing and forbidding inlining in the
same build isolated an extra call costing 13 instructions per block.

The fix at `1d58372` removed four redundant masks. A left shift by 16
already discards the upper bits of each high-half input. Folding masked
loads into their declarations brought the method down to 275 bytes.
Time fell 10.45% in the 16-block loop (individual 95% interval −13.53%
to −7.25%). Separate profiling measured 9.35% fewer instructions.

A follow-up against `fd16b42` removed a last-row mask where a narrow
store already discarded those bits. The 6- and 7-bit kernels dropped
below the same inlining limit. Time fell 12.41% and 9.62%. The 5-bit
control already fit and its +0.42% change was inconclusive.

Run [KernelInliningTest](../../src/test/java/io/github/sherman/bitpacking/KernelInliningTest.java)
after regeneration. Check actual inlining in the caller's compilation
log too. A method can pass the size check and still exceed the caller's
remaining inlining budget.

## Check the path through C1

An early AVX2 unroll against `1bc3605` allocated zero bytes after a
shuffle of widths 1–32. Training a separate writer on 6, 9 and 16 bits
exposed a failure in the 6-bit strictly sorted encoder and both 9-bit
encoders. C1 ran out of virtual registers at tier 3. Some JVMs reached
C2 and allocated nothing. Others kept tier 2 code that allocated
14,912–16,064 bytes per affected 256-value block.

At 6 and 9 bits we moved the first three rows of the first group into
a helper. C1 compiled the shorter methods and C2 inlined the early
call. Adding a matching helper at the start of the second group cost
64 bytes per block in the same writer.

## Put helper calls before the vector work

When we extended the unroll beyond `556195e`, some four-row helpers
exceeded `FreqInlineSize`. At 15 and 17–31 bits, three consecutive
three-row calls let C1 compile the method. C2 sometimes reached
`NodeCountInliningCutoff` at the third call, leaving 128 bytes of
allocation per block.

The [generator](../../tools/plain256/generate.py) nests the calls
`firstRows` → `first6Rows` → `first3Rows`. C2 can consider all three
before expanding the vector operations. It inlined all expected helpers
in both the fixed and shuffled diagnostics.

The 128-value decoder exposed a similar failure at `b1decb9`. A reader
trained on 6, 9 and 16 bits let C2 inline the 310-byte 9-bit decoder
into the switch. C2 then rejected the 33-byte `tail1` helper at
`NodeCountInliningCutoff`. Each 9-bit block allocated 128 bytes on
AVX2. Fixed 9-bit input and a uniform 1–32 shuffle both missed it.

Keeping the width method separate eliminated the allocation. The
unrolled decoder loads both halves of a partial tail before the first
full word. Forbidding `tail1` inlining in this version reproduced the
128 bytes per 9-bit block.

The 14 previously guarded entry points grew from 211–315 to 411–587
bytes of bytecode, above HotSpot 25's 325-byte hot inlining limit.
At 8 bits C2 emitted a direct call to the unrolled decoder. Even with
that call, the 16-call plain worker retired 45 fewer instructions per
block. Check that C2 inlines the vector helpers inside the decoder
even when the decoder itself stays separate.

`KernelInliningTest` checks the two early tail loads at all 21 widths
that have both full and partial words. It keeps the size check on the
14 small loops in `preferred`. In a four-lane shuffled reader, 18 loops
still required a separate call. We did not time that path. Recheck
actual inlining and allocation with fixed, shuffled and small mixed
width sets after compiler or generator changes.

## Check the stores after successful inlining

A writer trained on 30, 9 and 16 bits exposed an occasional `byte[32]`
at `reinterpretAsBytes()`. C2 stored the same vector to a temporary and
the output. At `2a06ecb`, encoders whose helpers store complete words use
`reinterpretShape(ByteVector.SPECIES_256, 0)` for every full-word store.
Using the explicit shape only in helpers still left one 27-bit run
allocating 192 bytes per block.

The table counts JVMs allocating on the first width listed after 3.2 s
of warmup in sorted mode. Delayed runs used `Tier3DelayOn=1` and
`Tier3DelayOff=1`.

| Training widths | Tier 3 | `556195e` | Initial unroll | Explicit shape |
|---|---|---:|---:|---:|
| 30, 9, 16 | Default | 1/32 | 5/32 | 0/32 |
| 27, 9, 16 | Delayed | 3/32 | 9/32 | 0/32 |

Even the unchanged 6- and 16-bit kernels sometimes allocated when
trained with 9 bits. After a generator or JDK change, measure worker
allocation in small odd/even mixes alongside the [fixed and shuffled
tests](measurement.md). A single successful C2 listing can miss this.
