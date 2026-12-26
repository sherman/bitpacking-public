# Decoding 256 integers on AVX2

[Explore the measurements by width](compare.html) · [Public decoder data](decode.csv) · [Plain compression](README.md)

The library keeps the **16-stream format**. AVX2 reads a row as two groups
of eight integers. AVX-512 reads the same row in one vector. The packed size
remains `32 * bits` bytes. No conversion or format marker is needed when
moving a block between the two machines. In a separate check, AVX-512 at
`086d21f` and the new AVX2 build produced identical bytes for 12,288 blocks
covering every width and mode. Each decoded the other’s output correctly.

## Public decoder

Times are **ns per block**, averaged equally over widths 1–32. Each test
calls the public method once or 16 times on adjacent blocks. The caller
supplies the runtime width. Time saved is `100 × (1 − new / previous)`.
A win means a lower mean at that width. The last column counts widths where
the new decoder was faster in each of the two process orders.

| Mode | Calls | 086d21f | New | Time saved | Wins | Wins in both orders |
|---|---:|---:|---:|---:|---:|---:|
| Plain | 1 | 9.026 | 6.947 | 23.0% | 32/32 | 32/32 |
| Plain | 16 | 10.661 | 7.522 | 29.4% | 32/32 | 32/32 |
| Sorted | 1 | 32.296 | 30.772 | 4.7% | 31/32 | 30/32 |
| Sorted | 16 | 36.419 | 33.862 | 7.0% | 31/32 | 31/32 |
| Strictly sorted | 1 | 32.290 | 30.630 | 5.1% | 32/32 | 31/32 |
| Strictly sorted | 16 | 37.103 | 34.808 | 6.2% | 30/32 | 29/32 |

The unpacker writes both halves of each row consecutively. At widths 1 and
2 it reloads the same packed words every four rows to limit the number of
live vectors. At odd widths it reads the final 16-bit words in two
16-byte halves.
All modes check both complete buffer ranges before decoding. Sorted modes
then restore prefix sums in the output array.

Separate mixed-width HotSpot runs found no vector stack accesses, hardware
fences or calls on the successful paths of the 32 unpack methods. Width
dispatch and range checks still have a cost. In each mode, a separate
131,072-call allocation check measured zero bytes after warmup.

### Follow-up checks

Every width with a slower initial mean ran again in four fresh JVMs per
version. Positive savings favor the new decoder. The original measurements
remain in the main table and CSV. These follow-ups were chosen after
inspecting the first run.

| Mode | Calls | Bits | Initial saving | 086d21f repeat | New repeat | Repeat saving | Repeat wins |
|---|---:|---:|---:|---:|---:|---:|---:|
| Sorted | 1 | 2 | -2.19% | 29.332 | 29.401 | -0.24% | 0/4 |
| Sorted | 16 | 6 | -0.35% | 34.031 | 32.734 | +3.81% | 4/4 |
| Strictly sorted | 16 | 5 | -0.12% | 35.322 | 33.721 | +4.53% | 4/4 |
| Strictly sorted | 16 | 8 | -3.03% | 34.307 | 35.298 | -2.89% | 0/4 |

Two cases stayed slower in all four follow-up pairs. Sorted decoding at
width 2 took 0.07 ns more for one call. Strictly sorted decoding at width
8 took 0.99 ns more per block with 16 calls. Both widths improved in the
other five comparisons. The library uses the same unpacker in all cases.

## Layout decision

In the earlier independent plain comparison, the eight-stream decoder took
1.22% less time for one call and 0.45% less in the loop. The largest gain
came from changing how Java unpacks the existing layout. Both layouts use
the same number of bytes, but widths 1–31 place the fields differently.

Open [compare.html](compare.html) locally to switch modes, operations and
caller counts. **Public decoder** shows the two actual library builds.
**Original trials** includes the other schedules and Rust `BitPacker8x`.
**Assembled codecs** compares the two experimental Java plain codecs in
four fresh JVMs per layout, with the original Rust and Java controls
labeled separately. **Revised encoders** shows the sorted compression
follow-ups. The eight-stream format, fitting-only encoders and alternative
ordered encoders remain experiments.

## Measurement conditions

- AMD Ryzen 9 9900X3D, one worker pinned to CPU 2, performance governor.
  JMH 1.37, HotSpot 25.0.1, G1, `-XX:UseAVX=2`, 64-byte object alignment
  and assertions disabled. The public decoder study used
  `-XX:G1NewSizePercent=50`.
- At every mode, width and call count, the two builds ran in a shuffled
  order and then in reverse. Each fresh JVM averaged three 200 ms intervals
  after four 200 ms warmups. The main comparison used 768 JVMs. The CSV
  includes both orders, all-width means and the seven README widths
  (1, 3, 8, 13, 16, 24 and 31).
- The benchmark calls the decoder directly or advances offsets by 256
  integers and `32 * bits` bytes per iteration. Each 16-call timing is
  divided by 16. The timed loop excludes data preparation, width detection
  and result checks. The integer and byte arrays started at offsets 16 and
  2064 modulo 4096 for their first elements. Both builds used identical
  input data and driver code.
- Rust controls used rustc 1.93.0 and `bitpacking` 0.9.3 with AVX-512
  disabled. The Rust and Java harnesses differ. These local hot-buffer
  comparisons describe steady, fixed widths. Small differences can vary
  between runs.
