# BitPacking Java

`BitPacker128` and `BitPacker256` compress blocks of 128 and 256 unsigned
32-bit integers. Both classes expose the same methods for
[plain](#plain-blocks-of-256-integers), [sorted](#sorted-blocks-of-256-integers)
and [strictly sorted](#strictly-sorted-blocks-of-256-integers) values.
Each uses 16 streams and a bit width from 1 to 32. A block takes
`16 * bits` bytes for 128 integers or `32 * bits` for 256.

Use JDK 25 and launch your application with `--add-modules=jdk.incubator.vector`.

```java
int bits = BitPacker128.numBits(values, 0);
byte[] packed = new byte[BitPacker128.compressedBlockSize(bits)];
BitPacker128.compress(values, 0, packed, 0, bits);

int[] decoded = new int[BitPacker128.BLOCK_LEN];
BitPacker128.decompress(packed, 0, decoded, 0, bits);
```

Import `io.github.sherman.bitpacking.BitPacker128` to use the example above.
For 256 integers, use `io.github.sherman.bitpacking.BitPacker256` in the same way.
Offsets count elements in the corresponding array. Compression returns the
number of bytes written, and decompression returns the number of bytes read.
Store the block size, bit width and any initial value separately.

## Operation families

| Methods | Input | Encoded value | Convenience initial value |
|---|---|---|---|
| `numBits`, `compress`, `decompress` | Arbitrary unsigned integers | Value itself | None |
| `*Sorted` | Unsigned nondecreasing values | `value - previous` | `0` |
| `*StrictlySorted` | Unsigned strictly increasing values | `value - previous - 1` | `-1` (no preceding value) |

When chaining sorted blocks, pass the last value of the previous block as the
initial value for width detection, compression, and decompression. Arithmetic
wraps modulo 2^32. The API checks the supplied bit width. The caller must
provide valid offsets and buffers for a complete block, ensure the values or
deltas fit the width and supply the input in the required order.

`numBits*` always returns at least `1`. A block of zeros takes 16 bytes for
128 integers or 32 bytes for 256. The same minimum applies to constant sorted
values when the initial value equals the first value, and to consecutive
strictly sorted values when the initial value immediately precedes the first.
Passing width `0` throws `IllegalArgumentException`.

When processing consecutive blocks, keep the block count and stable array
references in method parameters or locals. This can help HotSpot avoid
reloading fields and repeating index checks. Read each block's width, byte
offset and any initial value inside the loop.

## Backend selection

Both block sizes use the specialized 512-bit kernels when the JVM's preferred
integer vector size is at least 512 bits. Otherwise they use the fallback.
The selection is shared across modes. For a given block size, both backends
read and write the same bytes.

The fallback uses `IntVector.SPECIES_PREFERRED` to process several of the 16
streams at a time. A 256-bit vector covers eight streams. At that vector
width, `BitPacker256.compress` unrolls both groups of eight streams.
On little-endian machines with eight integer lanes, sorted and strictly
sorted compression also unroll both groups in one kernel at every bit
width. The strictly sorted encoder packs reversed differences and inverts
each output word before storing it.

On x86-64, plain compression and both sorted encoders at 4–32 bits use
acquire fences to limit load reordering. At 1–3 bits the sorted encoders
combine fields with a balanced tree of ORs and omit the fences. Other
architectures with eight integer lanes run without these fences.
All three modes share the unpacker for each width. With eight lanes,
it writes each row as two adjacent groups of eight integers. Blocks written
with AVX-512 can be read directly with AVX2 and vice versa.

| Block size | Width detection and compression | Decompression |
|---|---|---|
| 128 integers | Scalar | Preferred-width vectors |
| 256 integers | Preferred-width vectors | Preferred-width vectors |

If the preferred lane count does not divide 16, the fallback uses scalar
operations. The 256-value codec also uses scalar operations for 64-bit vectors.
Sorted decoding restores prefix sums in the output array. Neither block size
requires padding or a scratch buffer.

Set `-Dbitpacking.fallback=true` to force the fallback for both block sizes.
The fallback still uses the JVM's preferred vector width, including 512 bits
on supported machines.

## Plain blocks of 256 integers

Use the plain methods on `BitPacker256` for arbitrary unsigned values.

```java
int bits = BitPacker256.numBits(values, 0);
byte[] packed = new byte[BitPacker256.compressedBlockSize(bits)];
BitPacker256.compress(values, 0, packed, 0, bits);

int[] decoded = new int[BitPacker256.BLOCK_LEN];
BitPacker256.decompress(packed, 0, decoded, 0, bits);
```

Encoding writes exactly `32 * bits` bytes. Decoding reads the same number.
Both methods return the byte count. A zero block uses one bit per value.
Compression keeps the low `bits` of each input.

On the eight-lane path, `BitPacker256.compress` checks both full ranges only
when Java assertions are enabled. Each vector access still checks its bounds.
If compression throws, discard the output block because it may have been
partially written.

Stream `s` holds values `s, s + 16, …, s + 240`, packed least significant
bit first. Each group contains one little-endian 32-bit word per stream.
Odd widths end with one 16-bit word per stream. The layout matches two
consecutive `BitPacker128` plain blocks at the same width **only when the
width is divisible by four**. Open the [interactive 7-bit example](docs/plain256-7bit.html)
locally to follow the bits through both layouts and inspect the assembly.

## Sorted blocks of 256 integers

`BitPacker256.compressSorted` encodes 256 unsigned nondecreasing integers.
Repeats are allowed. Each difference is relative to the preceding integer
in input order, including across rows.
The first difference uses `initial`. Omit that argument to start from zero.

```java
int initial = 0;
int bits = BitPacker256.numBitsSorted(initial, values, 0);
byte[] packed = new byte[BitPacker256.compressedBlockSize(bits)];
BitPacker256.compressSorted(initial, values, 0, packed, 0, bits);

int[] decoded = new int[BitPacker256.BLOCK_LEN];
BitPacker256.decompressSorted(initial, packed, 0, decoded, 0, bits);
```

For the next block, use the last value of this block as `initial` for all
three calls. Store the width and any starting value needed to decode the
block independently. The caller is responsible for input order.

The payload is exactly the plain encoding of the 256 differences.
Widths range from 1 to 32, with one bit for all-zero differences. Compression
keeps the low `bits` of each difference. Both codec calls return the exact
byte count, `32 * bits`. Two chained 128-value sorted blocks at the same
width share this layout only when the width is divisible by four.

## Strictly sorted blocks of 256 integers

`BitPacker256.compressStrictlySorted` encodes 256 strictly increasing
unsigned integers. Each field stores `value - previous - 1`.
For example, with a predecessor of 10, the values
11, 12, 15, 16 store 0, 0, 2, 0. The default predecessor is `-1`, so a block
containing 0 through 255 fits in 32 bytes at width 1.

```java
int bits = BitPacker256.numBitsStrictlySorted(values, 0);
byte[] packed = new byte[BitPacker256.compressedBlockSize(bits)];
BitPacker256.compressStrictlySorted(values, 0, packed, 0, bits);

int[] decoded = new int[BitPacker256.BLOCK_LEN];
BitPacker256.decompressStrictlySorted(packed, 0, decoded, 0, bits);
```

For subsequent blocks, pass the preceding block's last value as the first
argument to all three operations. The caller supplies strictly increasing
input and stores the block size, width and any initial value separately.

The payload is the plain encoding of the 256 adjusted gaps at widths
1–32. Both codec calls return `32 * bits` bytes. Two chained 128-value strictly
sorted blocks at the same width share this layout only when the width is
divisible by four.

## Build and test

```sh
mvn verify
mvn -Dbitpacking.fallback=true test
JDK_JAVA_OPTIONS=-XX:UseAVX=2 mvn -DenableAssertions=false test
mvn -Pbenchmarks verify
```

The build uses checked-in Java sources. Both 256-value backends group the
six compression and decompression methods for each width in one class.

| 256-value operation | 512-bit width dispatcher |
|---|---|
| `Block256Plain` | `Block256Vector512PlainDispatch` |
| `Block256Sorted` | `Block256Vector512SortedDispatch` |
| `Block256StrictlySorted` | `Block256Vector512StrictlySortedDispatch` |

Each dispatcher calls static methods in `Block256Vector512Width1` through
`Block256Vector512Width32`. Separate switches for widths 1–16 and 17–32
keep each switch small enough for HotSpot to inline.

`Block256Fallback` uses the same split by width. Its switches call static
methods in `Block256FallbackWidth1` through `Block256FallbackWidth32`.
Each sorted decoder first unpacks the gaps with the plain decoder for its
width and then restores the prefix sums.

To regenerate both sets of 256-value kernels and their dispatchers,
run `python3 tools/plain256/generate.py` followed by
`mvn spotless:apply`.

`Block128Fallback` uses one switch to call the static `decompress` method
in `Block128FallbackWidth1` through `Block128FallbackWidth32`. Keeping the
switch separate from the caller leaves HotSpot room to inline the prefix
sums for sorted blocks. Run `python3 tools/fallback128/generate.py` to
regenerate the switch and all 32 unpackers.

With eight lanes, each 128-value unpacker writes the two halves of each
row consecutively. It loads any partial word that follows full words
[before unpacking](docs/performance/compilation.md#put-helper-calls-before-the-vector-work).
On x86-64, [three acquire fences](docs/performance/scheduling.md#decoding-128-values)
limit load reordering after 32, 64 and 96 values. Other supported vector
widths use the original loop.

Both fallback decoders use `PreferredVectorSupport.java` for prefix sums.
The eight-lane 256-value unpacker loads its 16-bit tails directly.

See [Performance lessons](docs/performance-lessons.md) for the evidence
behind these choices and when to revisit them.

## Benchmarks

The 128-value benchmarks ran on the same AMD Ryzen 9 9900X3D (12 cores,
24 threads, 128 MiB L3 cache, 64 GB RAM) with JDK 25.0.1 and JMH 1.37.
The fallback used 256-bit vectors with AVX2 and 128-bit vectors with AVX
disabled. Both fallback configurations use the same scalar encoder.

Each operation processes one block of 128 integers at a known bit width.
The benchmarks reuse heap buffers and regenerate inputs outside the timed
operation. Plain inputs are positive random integers. For sorted inputs,
the first gap sets the width and subsequent gaps are at most 1,023.

The tables give equal weight to widths 1, 3, 8, 13, 16, 24 and 31 and
include all 10 JVM forks per width. Throughput in billions of integers
per second is `128 / mean ns per block`, calculated before rounding.

### Plain mode

| Backend | Compress (ns/block) | Decompress (ns/block) | Compress (10⁹ ints/s) | Decompress (10⁹ ints/s) |
|---|---:|---:|---:|---:|
| AVX-512 | 4.66 | 4.08 | 27.45 | 31.38 |
| Fallback with AVX2 | 1,866.45 | 8.43 | 0.0686 | 15.18 |
| Fallback with AVX disabled | 1,883.61 | 9.80 | 0.0680 | 13.05 |

### Sorted mode (deltas)

| Backend | Compress (ns/block) | Decompress (ns/block) | Compress (10⁹ ints/s) | Decompress (10⁹ ints/s) |
|---|---:|---:|---:|---:|
| AVX-512 | 5.52 | 9.51 | 23.19 | 13.46 |
| Fallback with AVX2 | 1,896.10 | 20.83 | 0.0675 | 6.14 |
| Fallback with AVX disabled | 1,906.18 | 30.83 | 0.0672 | 4.15 |

### Running the 128-value benchmarks

The two 128-value suites call kernels directly with range checks and support
`detect`, `compress`, `decompress`, and `detectAndCompress`.

| Suite | Backend |
|---|---|
| `FallbackCodecBenchmark` | Always `Block128Fallback`, including preferred-width decoding |
| `VectorCodecBenchmark` | Always `Block128Vector512Kernels` (requires preferred vector size ≥512 bits) |

| Parameter | Meaning |
|---|---|
| `bits` | Width 1 to 31; `-1` cycles through 1, 3, 8, 13, 16, 24, 31 across blocks |
| `mode` | `0`: plain; `1`: sorted; `2`: strictly sorted |
| `blocks` | Number of 128-integer blocks processed by one benchmark operation |

The measurements used G1, 64-byte object alignment and one JMH worker
[pinned to logical CPU 2](benchmarks/harness/README.md#worker-affinity-and-garbage-collection)
with the performance governor. Each fork ran four 200 ms warmup iterations
and three 200 ms measurement iterations.

Build with `mvn -Pbenchmarks verify`. This example runs the AVX2 fallback
with the same timing settings and leaves CPU affinity to the OS.

```sh
JAR=target/bitpacking-java-0.1.0-SNAPSHOT-benchmarks.jar
java --add-modules=jdk.incubator.vector -XX:+UseG1GC -XX:UseAVX=2 \
  -XX:ObjectAlignmentInBytes=64 -jar "$JAR" \
  'FallbackCodecBenchmark\.(compress|decompress)$' \
  -p bits=1,3,8,13,16,24,31 -p mode=0,1 -p blocks=1 \
  -t 1 -f 10 -wi 4 -w 200ms -i 3 -r 200ms
```

Use `-XX:UseAVX=0` to disable AVX. To run the specialized AVX-512 kernels
on supported hardware, use `-XX:UseAVX=3` and replace `FallbackCodecBenchmark`
with `VectorCodecBenchmark`.

### 256-value fallback

The `Native` benchmarks call `BitPacker256` and follow the same
backend selection as your application. The `Pair` benchmarks call two 128-value
AVX-512 kernels directly and require 512-bit vectors. To measure all three
256-value modes with the JVM limited to AVX2, run

```sh
java --add-modules=jdk.incubator.vector -XX:UseAVX=2 -jar "$JAR" \
  '256Benchmark\.(detect|encode|decode)Native$' -p bits=13 -p blocks=1
```

The `Native` and `Pair` encoding and decoding loops save stable state in
locals. To compare the same public calls with the original field reads,
include the `NativeFields` controls.

```sh
java --add-modules=jdk.incubator.vector -XX:UseAVX=2 -jar "$JAR" \
  '256Benchmark\.(encode|decode)Native(Fields)?$' -p bits=8,16,24,32 -p blocks=1,16
```

### Plain 256-value blocks

`Plain256Benchmark` compares one plain `BitPacker256` call with two 128-value
AVX-512 kernel calls. For width detection, the pair takes the maximum of the two
widths. For encoding and decoding, both halves use the same fixed width.
Divide JMH's ns/op by `blocks` to get ns per 256 integers.

```sh
java --add-modules=jdk.incubator.vector -jar "$JAR" \
  'Plain256Benchmark\.(detect|encode|decode)(Pair|Native)$' -p bits=7 -p blocks=1,16
```

The [AVX2 format comparison](docs/performance/format.md) summarizes
plain Java and Rust `BitPacker8x` timings across all 32 widths for one
and 16 calls. It explains why we kept 16 streams and how the shared
unpacker affected decoding in all three modes.

### Sorted 256-value blocks

`Sorted256Benchmark` and `StrictlySorted256Benchmark` compare width detection,
encoding and decoding with two chained 128-value AVX-512 kernels in the
corresponding mode. Both sides use one width per 256 integers and check the
ranges once. The pair takes the maximum of the two detected widths. Divide
ns/op by `blocks` to get ns per 256 integers.

```sh
java --add-modules=jdk.incubator.vector -jar "$JAR" \
  '\.Sorted256Benchmark\.(detect|encode|decode)(Pair|Native)$' -p bits=13 -p blocks=1,16
java --add-modules=jdk.incubator.vector -jar "$JAR" \
  '\.StrictlySorted256Benchmark\.(detect|encode|decode)(Pair|Native)$' -p bits=13 -p blocks=1,16
```

The benchmark harness supports [worker-only CPU affinity and configurable GC](benchmarks/harness/README.md#worker-affinity-and-garbage-collection).
See the paired comparison examples for [one method across two revisions](benchmarks/harness/README.md#select-block-counts-from-aa) and [two methods in one JAR](benchmarks/harness/README.md#compare-two-methods-in-one-jar).
