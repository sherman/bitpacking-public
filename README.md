# BitPacking Java

`BitPacker16x` compresses blocks of 128 unsigned 32-bit integers. It uses a
sixteen-stream format with bit widths from 1 to 32. Each block takes
`16 * bits` bytes. For blocks of 256 integers, use
[`Plain256`](#plain-blocks-of-256-integers),
[`Sorted256`](#sorted-blocks-of-256-integers) or
[`StrictlySorted256`](#strictly-sorted-blocks-of-256-integers).

Use JDK 25 and launch your application with `--add-modules=jdk.incubator.vector`.

```java
int bits = BitPacker16x.numBits(values, 0);
byte[] packed = new byte[BitPacker16x.compressedBlockSize(bits)];
BitPacker16x.compress(values, 0, packed, 0, bits);

int[] decoded = new int[BitPacker16x.BLOCK_LEN];
BitPacker16x.decompress(packed, 0, decoded, 0, bits);
```

Import `io.github.sherman.bitpacking.BitPacker16x` to use the example above.
Offsets count elements in the corresponding array. Compression returns the
number of bytes written, and decompression returns the number of bytes read.
Store the bit width and any initial value separately.

## Operation families

| Methods | Input | Encoded value | Convenience initial value |
|---|---|---|---|
| `numBits`, `compress`, `decompress` | Arbitrary unsigned integers | Value itself | None |
| `*Sorted` | Unsigned nondecreasing values | `value - previous` | `0` |
| `*StrictlySorted` | Unsigned strictly increasing values | `value - previous - 1` | `-1` (no preceding value) |

When chaining sorted blocks, pass the last value of the previous block as the
initial value for width detection, compression, and decompression. Arithmetic
wraps modulo 2^32. The API checks the width and buffer ranges before writing.
The caller must ensure the values or deltas fit that width and the input is in
the required order.

`numBits*` always returns at least `1`, so a block of zeros takes 16 bytes.
Constant sorted values also take 16 bytes when the initial value equals the
first value. Consecutive strictly sorted values take 16 bytes when the initial
value immediately precedes the first. Passing width `0` throws
`IllegalArgumentException`.

## Backend selection

`BitPacker16x` selects its backend at class initialization. It uses 512-bit
vector kernels when the JVM's preferred integer vector size is at least 512
bits and scalar kernels otherwise. Set `-Dbitpacking.scalar=true` at startup
to force the scalar backend. Both backends produce identical bytes.

## Plain blocks of 256 integers

`io.github.sherman.bitpacking.Plain256` provides plain encoding and decoding
for 256 integers at widths 1–32. It targets AVX-512 with 16 parallel streams.
The `bitpacking.scalar` switch applies only to `BitPacker16x`.

```java
int bits = Plain256.numBits(values, 0);
byte[] packed = new byte[Plain256.compressedBlockSize(bits)];
Plain256.compress(values, 0, packed, 0, bits);

int[] decoded = new int[Plain256.BLOCK_LEN];
Plain256.decompress(packed, 0, decoded, 0, bits);
```

Encoding writes exactly `32 * bits` bytes. Decoding reads the same number.
Both methods return the byte count. A zero block uses one bit per value.
Compression keeps the low
`bits` of each input. Store both the block size and width with the payload.

Stream `s` holds values `s, s + 16, …, s + 240`, packed least significant
bit first. Each group contains one little-endian 32-bit word per stream.
Odd widths end with one 16-bit word per stream. The layout matches two
consecutive `BitPacker16x` plain blocks at the same width **only when the
width is divisible by four**. Open the [interactive 7-bit example](docs/plain256-7bit.html)
locally to follow the bits through both layouts and inspect the assembly.

## Sorted blocks of 256 integers

`io.github.sherman.bitpacking.Sorted256` encodes 256 unsigned nondecreasing
integers using 16 AVX-512 streams. Repeats are allowed. Each difference is
relative to the preceding integer in input order, including across rows.
The first difference uses `initial`. Omit that argument to start from zero.

```java
int initial = 0;
int bits = Sorted256.numBits(initial, values, 0);
byte[] packed = new byte[Sorted256.compressedBlockSize(bits)];
Sorted256.compress(initial, values, 0, packed, 0, bits);

int[] decoded = new int[Sorted256.BLOCK_LEN];
Sorted256.decompress(initial, packed, 0, decoded, 0, bits);
```

For the next block, use the last value of this block as `initial` for all
three calls. Store the width and any starting value needed to decode the
block independently. The caller is responsible for input order.

The payload is exactly the `Plain256` encoding of the 256 differences.
Widths range from 1 to 32, with one bit for all-zero differences. Compression
keeps the low `bits` of each difference. Both codec calls return the exact
byte count, `32 * bits`. Two chained 128-value sorted blocks at the same
width share this layout only when the width is divisible by four.

## Strictly sorted blocks of 256 integers

`io.github.sherman.bitpacking.StrictlySorted256` encodes 256 strictly increasing
unsigned integers using 16 AVX-512 streams. Each field stores
`value - previous - 1`. For example, with a predecessor of 10, the values
11, 12, 15, 16 store 0, 0, 2, 0. The default predecessor is `-1`, so a block
containing 0 through 255 fits in 32 bytes at width 1.

```java
int bits = StrictlySorted256.numBits(values, 0);
byte[] packed = new byte[StrictlySorted256.compressedBlockSize(bits)];
StrictlySorted256.compress(values, 0, packed, 0, bits);

int[] decoded = new int[StrictlySorted256.BLOCK_LEN];
StrictlySorted256.decompress(packed, 0, decoded, 0, bits);
```

For subsequent blocks, pass the preceding block's last value as the first
argument to all three operations. The caller supplies strictly increasing
input and stores the block size, width and any initial value separately.

The payload is the `Plain256` encoding of the 256 adjusted gaps at widths
1–32. Both codec calls return `32 * bits` bytes. Two chained 128-value strictly
sorted blocks at the same width share this layout only when the width is
divisible by four.

## Build and test

```sh
mvn verify
mvn -Dbitpacking.scalar=true test
mvn -Pbenchmarks verify
```

The build uses the checked-in `Plain256Kernels.java`, `Sorted256Kernels.java`
and `StrictlySorted256Kernels.java`. To regenerate all three, run
`python3 tools/plain256/generate.py` followed by `mvn spotless:apply`.

## Benchmarks

Hardware: AMD Ryzen 9 9900X3D (12 cores / 24 threads, AVX-512,
128 MiB L3 cache), 64 GB RAM.

Results below measure the vector kernels with one 128-integer block,
averaged equally across widths 1, 3, 8, 13, 16, 24, and 31.
Positive random inputs are regenerated before each iteration, outside timing;
buffers are reused. Each configuration runs in 10 forks; forks more than 10%
slower than that configuration's median fork are dropped before averaging,
because single-block results vary by up to 2× between forks.
Throughput is `128 × 10⁹ / average ns/op`.

### Plain mode

| Operation | Average ns/op | Billion integers/s |
|---|---:|---:|
| Compress | 5.128298 | 24.959549 |
| Decompress | 4.115790 | 31.099739 |

### Sorted mode (deltas)

| Operation | Average ns/op | Billion integers/s |
|---|---:|---:|
| Compress | 5.559481 | 23.023732 |
| Decompress | 9.379898 | 13.646203 |

The two 128-value suites call kernels directly with range checks and support
`detect`, `compress`, `decompress`, and `detectAndCompress`.

| Suite | Backend |
|---|---|
| `ScalarCodecBenchmark` | Always `ScalarKernels` |
| `VectorCodecBenchmark` | Always `Vector512Kernels`; requires preferred vector size ≥512 bits |

| Parameter | Meaning |
|---|---|
| `bits` | Width 1 to 31; `-1` cycles through 1, 3, 8, 13, 16, 24, 31 across blocks |
| `mode` | `0`: plain; `1`: sorted; `2`: strictly sorted |
| `blocks` | Number of 128-integer blocks processed by one benchmark operation |

Build with `mvn -Pbenchmarks verify`, then run:

```sh
JAR=target/bitpacking-java-0.1.0-SNAPSHOT-benchmarks.jar
java --add-modules=jdk.incubator.vector -jar "$JAR" \
  'VectorCodecBenchmark.(compress|decompress)$' \
  -p bits=1,3,8,13,16,24,31 -p mode=0,1 -p blocks=1 -f 10
```

### Plain256 comparison

`Plain256Benchmark` compares one `Plain256` call with two existing AVX-512
kernel calls at the same fixed width. Both sides check the input and output
ranges once per 256 integers. One operation processes either 1 or 16 such
blocks. Divide JMH's ns/op by `blocks` to get ns per 256 integers.

```sh
java --add-modules=jdk.incubator.vector -jar "$JAR" \
  'Plain256Benchmark.(encode|decode)(Pair|Native)$' -p bits=7 -p blocks=1,16
```

### Sorted256 comparison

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
