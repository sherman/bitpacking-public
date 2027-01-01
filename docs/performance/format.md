# Packed format and block calls

[Performance lessons](../performance-lessons.md)

Keep 16 interleaved streams on both backends. At width `b`, 128 values
occupy `16 × b` bytes and 256 values occupy `32 × b` bytes. Each row has
16 values. AVX2 handles a row in two groups of eight lanes. AVX-512
handles the same row in one vector. The block size still determines
which decoder to use.

When a kernel changes, compare its bytes with an independent packer,
then cross-decode between backends at the **same block size**. Test
every width and mode. A round trip in one implementation can hide a
matching encoder and decoder error.

## How much does an eight-stream layout save?

An AVX2 prototype placed values `s, s + 8, …, s + 248` in stream `s`.
For inputs that fit, it matched Rust `bitpacking` 0.9.3 `BitPacker8x`.
At widths 1–31 it needs a different decoder from the 16-stream library.
Both formats occupy the same number of bytes.

The table gives plain compression time in ns per 256 integers. It
weights fixed widths 1–32 equally. Java `086d21f` and the eight-stream
Java prototype both masked the fields. All inputs fit. The caller
supplied the width on every call and the loop advanced through 16
adjacent blocks.

| Calls | Java at `1910ab3` | Java 16 streams | Java 8 streams | Rust 8x |
|---|---:|---:|---:|---:|
| 1 | 7.824 | 7.025 | 6.892 | 5.348 |
| 16 | 7.501 | 6.304 | 6.017 | 5.368 |

Unrolling the existing format saved 10.2% for one call and 16.0% for
16 calls. Changing to eight streams saved another 1.9% and 4.6%.
The small single-call gap reversed in one process order. On plain
decoding, the earlier layout comparison found 1.22% and 0.45% savings.
We kept 16 streams.

## Keep the input contract and dispatch frequency visible

Without masks a field can corrupt the next field in its stream. For
example, encoding 8192 at index 0 with width 13 in an eight-stream
encoder can set the low bit at index 8. Check oversized inputs
separately. Timings on fitting inputs cannot prove truncation.

An earlier experiment selected a width-specific loop once for 16
equal-width blocks. Over widths 1, 3, 8, 13, 16, 24 and 31 it measured
4.818 ns/block in unmasked eight-stream Java and 4.698 in a custom
Rust loop. A repeat gave 4.835 and 4.718. This assumes one shared width
and amortizes dispatch. The public codec accepts one block and one
width per call. For streams with changing widths, measure the
[actual caller](dispatch.md).

## Change the unpacker before changing the layout

The shared AVX2 unpacker writes both halves of a row consecutively. At
odd widths it loads the last 16-bit fields in two 16-byte halves. At
1 and 2 bits it [reloads every four rows](scheduling.md#decoding-256-values)
to reduce register pressure. Cross-decoding with the AVX-512 backend
verified 12,288 blocks across all widths and modes.

| Mode | Time saved at `6ecdc84` vs `086d21f`, 1 call | 16 calls |
|---|---:|---:|
| Plain | 23.0% | 29.4% |
| Sorted | 4.7% | 7.0% |
| Strictly sorted | 5.1% | 6.2% |

These are averages across fixed widths 1–32. Two slowdowns persisted
in follow-ups, 0.07 ns/block for one sorted call at 2 bits and 0.99
ns/block for 16 strictly sorted calls at 8 bits.

The comparisons ran on a Ryzen 9 9900X3D, HotSpot 25.0.1 with
`-XX:UseAVX=2` and rustc 1.93.0 with AVX-512 disabled. The Java
and Rust loops differed. Treat these historical hot-buffer means
as context for the layout decision. Retest the target workload
before taking on a second format.
