# Width dispatch and callers

[Performance lessons](../performance-lessons.md)

Compare the public API with both fixed widths and a new supplied width
on each block. Test one call and a loop of 16 adjacent calls. A change
that helps one caller can cost time in another, even when both call
the same vector kernel.

## Give each switch arm a concrete target

At `8d5baee` we compared two AVX2 dispatchers for the **same 32
per-width classes**. With widths 1–32 shuffled, `KERNELS[bits]` left
a virtual call in the plain encoder. The table took 22.23% longer
than a switch for one call and 22.08% longer for 16, weighting the
six encode and decode operations equally. Each case used three groups
in a screen. The table was slower in all 36 groups.

The [256-value generator](../../tools/plain256/generate.py) splits
dispatch at 16 and specializes modes even where this duplicates Java
(`ceb32f6`, `da6ffe5`). Returning directly from each case shortened
the sorted switch halves from 331 to 298 bytecode bytes in the prototype.
Recheck both halves when extracting helpers or changing signatures.

## Keep the 128-value fallback decoder's single switch

At `27f129b`, splitting the 476-byte `unpackPreferred` at width 16 let
C2 inline both dispatch and unpacking into the caller at fixed widths
1–12, 16 and 32. In both sorted modes this left calls to `prefix` in
the restore loop. At 8 bits C2 reported `NodeCountInliningCutoff` for
two of four calls. A separate reader with default object alignment
allocated 1,024 bytes per block with the split and zero with the
original. Forcing the original dispatch to inline reproduced the
allocation in JMH.

The shuffled workload missed the allocation. In fresh checks, the split
took 2.27% longer for a single plain call, 2.59% longer for sorted and
1.51% longer for strictly sorted. It saved 3.99% for 16 strictly sorted
calls. These four comparisons each used 14 groups and passed Holm
correction together.

At `fda62f4` we kept one switch and moved the 32 unpackers to
[per-width classes](../../tools/fallback128/generate.py). C2 inlined
the hot unpacker into the switch for widths 1–12, 16 and 32 and kept
the switch separate from the caller. None of four suspected fixed-width
slowdowns repeated. The shuffled 16-call plain repeat still allowed
a slowdown of up to 3.75% at the upper end of its individual 95%
interval. Retest both patterns after changes to C2 or the restore loop.

The [eight-lane unroll](scheduling.md#decoding-128-values) keeps the
same switch. The larger width methods now compile separately. Check
[tail helper inlining](compilation.md#put-helper-calls-before-the-vector-work)
inside those methods, especially on pages with a small mix of widths.

## Snapshot stable state before a hot loop

The [256-value AVX2 fallback](../../src/main/java/io/github/sherman/bitpacking/Block256Fallback.java)
uses static per-width methods. In the original field-reading loop at
`3dc0407`, switching from shared instances to static methods increased
plain compression time across eight fixed widths. With local references
the same comparison changed.

| Static vs instance, plain compression | 1 call | 16 calls |
|---|---:|---:|
| Original caller reading fields | +6.76% | +10.70% |
| Both callers using locals at `52cbf3c` | −0.03% | −0.03% |

These rows came from separate studies. Widths 1, 3, 8, 13, 16, 24,
31 and 32 had equal weight. In an independent sequential writer the
16-call difference was +0.88% (individual 95% interval −0.35% to +2.16%).

To isolate the caller, we changed **only** the locals in a 16-call loop
at 8, 16, 24 and 32 bits. Saving `blocks`, `starts` and `widths` moved
both index checks ahead of the hot loop. Time fell 3.20% with instances
and 14.38% with static methods. Saving all five fields, including the two
payload references, changed time by −5.64% and −16.44% respectively.
Only the static result for all five passed the correction across 28
contrasts. With instances at 32 bits, all five were 5.38% slower in
the three-group screen.

Use parameters or locals when the bound and references stay stable.
Read the width, offsets and initial value **for each block**. Compare
the `Native` and `NativeFields` benchmark loops when changing a caller.

## Check where the call went

With locals and shuffled widths 1–32, static methods cut single-block
sorted compression time by 5.14% and strictly sorted by 5.74% in
fresh checks against `52cbf3c`. In both modes 23 wrappers shrank from
38 to 35 bytes, meeting HotSpot's `MaxInlineSize`. C2 inlined them
in the static caller. At 16 calls the public encoder stayed out of
line and the timing differences were inconclusive. We used static
methods at `27f129b`.

Individual widths can still differ. Fresh one-call checks gave +0.53%
for 3-bit sorted decoding and +1.72% for 16-bit sorted compression.
Neither passed Holm correction across 11 fixed-width checks.

AVX-512 also keeps static methods. At `c8a9a98` adding `this` shifted
the argument registers for width 9. Two plain decode callers showed
opposite changes in scalar stack loads per iteration.

| Caller | Static | Instance | Time per block with instances |
|---|---:|---:|---|
| JMH, one call at a fixed width | 9 | 1 | −15.85% |
| Page reader advancing by the returned byte count | 7 | 8 | Assembly only |

The all-width prototype also added explicit returns to keep the switches
small. With changing widths, all 12 individual 95% intervals for the
combined change included zero. Check a second realistic caller before
changing a signature or class hierarchy to influence register allocation.
