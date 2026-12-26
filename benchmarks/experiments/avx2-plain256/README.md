# Plain compression of 256 integers on AVX2

The library keeps the 16-stream format. See the [decoder results](decoding.md)
for the comparison with the previous implementation and the [interactive
chart](compare.html) for both layouts across all three modes.

The experimental alternative packs 256 integers into eight interleaved streams. Lane
`s` holds values `s, s + 8, …, s + 248`. Each group stores eight little-endian
32-bit words. Its bytes match Rust `bitpacking` 0.9.3 `BitPacker8x` for widths
1–32 when every input fits. The library uses 16 streams. Only width 32 has
the same layout for every possible input.

**The default generator omits masks.** A value wider than the supplied width
can corrupt the next field in its stream. For example, at 13 bits, encoding
8192 followed by zeros can turn index 8 into 1. Use `--mask` for truncation.
Both versions have the eight-stream layout. Keep their output separate from
the library's data.

## Final results

The [per-width comparison](final.csv) covers the compatible 16-stream
encoder, the experimental eight-stream encoder and Rust. Each cell below
is ns per block of 256 integers, averaged over the indicated widths. The
caller passes the width into one call or each of 16 consecutive calls.
Width detection is separate. All inputs fit. Both regular Java versions
retain low bits when fields are too wide. The fitting versions omit masks.

| Widths | Calls | Java 1910ab3 | Java 16 streams | Java 8 streams | 16 fitting | 8 fitting | Rust 8x |
|---|---:|---:|---:|---:|---:|---:|---:|
| 1–32 | 1 | 7.824 | 7.025 | 6.892 | 6.991 | 6.799 | 5.348 |
| 1–32 | 16 | 7.501 | 6.304 | 6.017 | 6.074 | 5.835 | 5.368 |
| README | 1 | 7.463 | 6.836 | 6.661 | 6.677 | 6.671 | 5.125 |
| README | 16 | 7.041 | 6.113 | 5.798 | 5.902 | 5.693 | 5.118 |

Against 1910ab3 the compatible version took 10.2% less time for one call
and 16.0% less for the loop. It was quicker at 30 of 32 widths in each
case. The masked eight-stream version took another 1.9% and 4.6% less,
respectively. The small one-call gap changed sign in one process order.
The seven README widths are 1, 3, 8, 13, 16, 24 and 31.

The final sweep used the same placement and protocol as the initial
unroll below. It includes the consecutive width-32 copy. Each measured
compatible JAR contained the same 15 library classes as the clean Maven
build. The public method signatures and packed layout stay unchanged. Callers must
discard output after a failed compression when assertions are off.

## Reuse the original eight-stream encoder

Run from the repository root with JDK 25. The generated class lives in
`io.github.sherman.bitpacking` and uses the project's size check. It has no
public API and is excluded from Maven's source directories.

```sh
mvn compile
study=benchmarks/experiments/avx2-plain256
mkdir -p target/pack8
python3 "$study/generate.py" > target/pack8/Pack8.java
javac -g -proc:none --add-modules=jdk.incubator.vector -cp target/classes \
  -d target/pack8 target/pack8/Pack8.java
```

Call `Pack8.compress(input, src, output, dst, bits)` from the same package.
The caller supplies the width. To regenerate the original batch variant,
pass `--batch bounded` to the generator. That adds
`Pack8.blocks(input, src, output, dst, bits, count)` for 1–16 blocks.
Its specialized loop requires 16 blocks and zero offsets. The generated
sources and class files were checked against both original measured builds.

## Initial unroll with one call and a caller loop over 16 blocks

The [controlled comparison](encode.csv) gives ns per 256 integers. Each
direct call receives the bit width as an argument. For 16 calls the caller
advances both array offsets and passes the same runtime width to every call.
It divides the total time by 16. The timed code skips width detection.
All inputs fit. Both regular Java implementations keep the low bits of
oversized fields. The fitting versions omit those masks.

| Widths | Calls | Java 1910ab3 | Java 16 streams | Java 8 streams | 16 fitting | 8 fitting | Rust 8x |
|---|---:|---:|---:|---:|---:|---:|---:|
| 1–32 | 1 | 7.841 | 6.998 | 6.887 | 6.983 | 6.835 | 5.360 |
| 1–32 | 16 | 7.556 | 6.346 | 6.019 | 6.158 | 5.845 | 5.386 |
| README | 1 | 7.508 | 6.949 | 6.775 | 7.110 | 6.827 | 5.133 |
| README | 16 | 7.023 | 6.108 | 5.819 | 5.891 | 5.656 | 5.141 |

The 16-stream unroll took 10.7% less time for a single call and 16.0% less
for the caller loop than 1910ab3, averaging widths 1–32. Both comparisons
improved at 30 of 32 widths. The masked eight-stream version took 1.6%
less time than the unroll for one call and 5.2% less for 16 calls.
The small one-call differences varied between JVMs.

The 16-stream method calls the public compressor. Assertions are off for
these timings. Both new Java encoders rely on the caller for complete
ranges. All four warmups and three measurement iterations used the same
input frames as stock Rust. During measurement both programs placed input
element zero at byte 16 and output byte zero at byte 2064 modulo 4096.
Two fresh processes per implementation, width and call count gave 768
processes in total. The README subset uses 1, 3, 8, 13, 16, 24 and 31 bits.
Each reported mean gives equal weight to each width in its set.

### Load order

The [independent repeat](order.csv) used the same inputs. The paired
16-stream candidate alternates the two eight-lane halves. The grouped
eight-stream candidate lets the compiler schedule four consecutive loads
between acquire fences. Both retain the original schedule for widths 1–3.
Both keep truncation. These are averages over all 32 widths.

| Calls | 16 streams | Paired 16 | 8 streams | Grouped 8 |
|---|---:|---:|---:|---:|
| 1 | 7.039 | 7.260 | 6.923 | 7.180 |
| 16 | 6.334 | 6.308 | 6.007 | 6.089 |

The original schedule was faster overall for each layout, giving each call
count equal weight. In the repeated comparison, switching from 16 to 8
streams saved 1.65% on one call and 5.16% on the 16-call loop. The gains
are specific to this machine and benchmark.

### Width 32

A full-width block already holds little-endian words in output order. At
this width the two layouts coincide. The unroll originally traversed the
first eight lanes of all 16 rows, then the second eight lanes. A
[width-32 comparison](raw32.csv) tested copying consecutive vectors and
using the typed array overload of `MemorySegment.copy`. The table averages
six fresh processes per method and caller shape.

| Calls | Original order | Paired | Consecutive vectors | Bulk copy | Rust 8x |
|---|---:|---:|---:|---:|---:|
| 1 | 7.828 | 8.261 | 7.721 | 7.816 | 5.700 |
| 16 | 8.538 | 7.173 | 6.912 | 7.685 | 6.166 |

The final 16-stream path copies consecutive vectors at width 32. The
16-call time fell by 19%. The difference on one call was small compared
with the spread across JVMs. Both the consecutive and typed bulk copies
allocated zero bytes in a mixed-width probe after warmup. A separate
two-segment copy allocated 128 bytes per width-32 block and was dropped
before timing.

## Earlier batch experiment

All times are ns per block of 256 integers. The [original runs](previous.csv)
used 16 equal-width blocks per call. Giving equal weight to widths
1, 3, 8, 13, 16, 24 and 31 reproduces the following numbers.

| Run | Processes per width and implementation | Java 8x unmasked | Modified Rust |
|---|---:|---:|---:|
| Original | 2 | 4.818 | 4.698 |
| Repeat | 4 | 4.835 | 4.718 |

The [all-width results](widths.csv) contain separate columns for each caller.

- `one` passes the width directly to one call without a surrounding block loop.
- `loop` calls the compressor 16 times. Java reads widths and offsets from
  arrays. Rust uses a shared width and consecutive slices.
- `batch` selects a kernel once and compresses 16 blocks in its inner loop.
  The Rust batch variant moves the crate's packing expressions into a custom
  loop. The other Rust columns call the stock crate.

Java columns are unmasked unless labeled `masked`. Inputs fit in all runs.
The one-block and 16-block studies used separate processes and ordinary
buffer allocations. Allocation placement can change timings considerably.

## Environment

The machine was a Ryzen 9 9900X3D. Java used HotSpot 25.0.1, JMH 1.37, G1,
64-byte object alignment and `-XX:UseAVX=2`. Rust used rustc 1.93.0 with
`-C target-cpu=native -C target-feature=-avx512f`. The all-width runs
averaged two fresh processes per implementation, with four 200 ms warmups
and three 200 ms measurements each. The order was shuffled and then reversed.
One JVM worker or Rust process ran on logical CPU 2. Java and Rust checked
the same input frames. These are local comparisons with different harness
loops, and no scores were excluded.
