package io.github.sherman.bitpacking;

import java.util.Arrays;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import jdk.incubator.vector.IntVector;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.Blackhole;

/** Compares strictly sorted 256-value blocks with two chained 128-value vector kernels at one common width. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(value = 1, jvmArgsAppend = {"--add-modules=jdk.incubator.vector", "-Xms512m", "-Xmx1g", "-XX:ObjectAlignmentInBytes=64"})
@Warmup(iterations = 4, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
public class StrictlySorted256Benchmark {
    @Param({"1", "3", "8", "13", "16", "24", "31"})
    public int bits;
    @Param({"16", "1"})
    public int blocks;

    private byte[] packed, expected;
    private int[] values, decoded, initial, starts, widths;
    private SplittableRandom random;
    private boolean pair, encode, detect;
    private int iterations;
    private long hash = 1;

    @Setup(Level.Trial)
    public void setup(BenchmarkParams params) {
        String benchmark = params.getBenchmark();
        pair = benchmark.endsWith("Pair");
        encode = benchmark.contains(".encode");
        detect = benchmark.contains(".detect");
        if ((blocks != 16 && blocks != 1) || bits < 1 || bits > 32)
            throw new IllegalArgumentException();
        if (pair && IntVector.SPECIES_PREFERRED.vectorBitSize() < 512)
            throw new IllegalStateException("The 128-value pair benchmarks require 512-bit vectors");
        values = new int[blocks * 256];
        decoded = new int[values.length];
        expected = new byte[blocks * BitPacker256.compressedBlockSize(bits)];
        packed = new byte[expected.length];
        initial = new int[blocks];
        starts = new int[blocks];
        widths = new int[blocks];
        random = new SplittableRandom(0x1256c0decL + bits * 2L + 2);
    }

    @Setup(Level.Iteration)
    public void prepare() {
        int[] fields = new int[256];
        // Force the requested width in both halves unless two such jumps would exceed the unsigned range.
        int peaks = bits == 32 ? 1 : 2;
        long high = 1L << (bits - 1);
        for (int i = 0; i < blocks; i++) {
            widths[i] = detect ? 0 : bits;
            starts[i] = 32 * bits * i;
            int previous = initial[i] = random.nextInt(65536);
            // Reserve one increment for every value in addition to the stored fields.
            int cap = (int) Math.min((1L << bits) - 1, (0xffff_ffffL - previous - 256 - peaks * high) / (256 - peaks));
            for (int j = 0; j < 256; j++) {
                fields[j] = j == 128 || (j == 0 && peaks == 2) ? (int) high : random.nextInt(cap + 1);
                int next = previous + fields[j] + 1;
                if (Integer.compareUnsigned(next, previous) <= 0)
                    throw new AssertionError("Strict input wrap");
                previous = next;
                values[i * 256 + j] = previous;
            }
            Plain256Benchmark.reference(fields, 0, expected, starts[i], bits, pair);
        }
        if (encode)
            Arrays.fill(packed, (byte) 0x55);
        else
            System.arraycopy(expected, 0, packed, 0, packed.length);
        Arrays.fill(decoded, 0x55555555);
        hash = hash * 31 + Arrays.hashCode(values);
        hash = hash * 31 + Arrays.hashCode(initial);
        iterations++;
    }

    @TearDown(Level.Iteration)
    public void checkResult() {
        for (int width : widths)
            if (width != bits)
                throw new AssertionError("Wrong width");
        if (!Arrays.equals(expected, packed) || (!encode && !detect && !Arrays.equals(decoded, values)))
            throw new AssertionError("Timed result mismatch");
    }

    @TearDown(Level.Trial)
    public void verify() {
        System.out.printf("%n# StrictlySorted256 %s %s %d %d %d %016x%n", pair ? "pair" : "native",
            detect ? "detect" : encode ? "encode" : "decode", bits, blocks, iterations, hash);
    }

    // Both sides check ranges once per 256 integers. The second half starts at the last value of the first.
    private static int detect128(int initial, int[] in, int ip) {
        Objects.checkFromIndexSize(ip, 256, in.length);
        return Math.max(Block128Vector512Kernels.numBits(in, ip, 2, initial),
            Block128Vector512Kernels.numBits(in, ip + 128, 2, in[ip + 127]));
    }

    private static void encode128(int initial, int[] in, int ip, byte[] out, int op, int b) {
        int bytes = BitPacker256.compressedBlockSize(b);
        Objects.checkFromIndexSize(ip, 256, in.length);
        Objects.checkFromIndexSize(op, bytes, out.length);
        Block128Vector512Kernels.pack(in, ip, out, op, b, 2, initial);
        Block128Vector512Kernels.pack(in, ip + 128, out, op + 16 * b, b, 2, in[ip + 127]);
    }

    private static void decode128(int initial, byte[] in, int ip, int[] out, int op, int b) {
        int bytes = BitPacker256.compressedBlockSize(b);
        Objects.checkFromIndexSize(ip, bytes, in.length);
        Objects.checkFromIndexSize(op, 256, out.length);
        Block128Vector512Kernels.unpack(in, ip, out, op, b, 2, initial);
        Block128Vector512Kernels.unpack(in, ip + 16 * b, out, op + 128, b, 2, out[op + 127]);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void detectPair(Blackhole bh) {
        for (int i = 0; i < blocks; i++)
            widths[i] = detect128(initial[i], values, i * 256);
        bh.consume(widths);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void detectNative(Blackhole bh) {
        for (int i = 0; i < blocks; i++)
            widths[i] = BitPacker256.numBitsStrictlySorted(initial[i], values, i * 256);
        bh.consume(widths);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void encodePair(Blackhole bh) {
        final int blocks = this.blocks;
        final int[] values = this.values;
        final byte[] packed = this.packed;
        final int[] starts = this.starts;
        final int[] widths = this.widths;
        final int[] initial = this.initial;
        for (int i = 0; i < blocks; i++)
            encode128(initial[i], values, i * 256, packed, starts[i], widths[i]);
        bh.consume(packed);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void encodeNative(Blackhole bh) {
        final int blocks = this.blocks;
        final int[] values = this.values;
        final byte[] packed = this.packed;
        final int[] starts = this.starts;
        final int[] widths = this.widths;
        final int[] initial = this.initial;
        for (int i = 0; i < blocks; i++)
            BitPacker256.compressStrictlySorted(initial[i], values, i * 256, packed, starts[i], widths[i]);
        bh.consume(packed);
    }

    // Keep the original field reads in both NativeFields controls to isolate caller-side JIT effects.
    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void encodeNativeFields(Blackhole bh) {
        for (int i = 0; i < blocks; i++)
            BitPacker256.compressStrictlySorted(initial[i], values, i * 256, packed, starts[i], widths[i]);
        bh.consume(packed);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void decodePair(Blackhole bh) {
        final int blocks = this.blocks;
        final int[] decoded = this.decoded;
        final byte[] packed = this.packed;
        final int[] starts = this.starts;
        final int[] widths = this.widths;
        final int[] initial = this.initial;
        for (int i = 0; i < blocks; i++)
            decode128(initial[i], packed, starts[i], decoded, i * 256, widths[i]);
        bh.consume(decoded);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void decodeNative(Blackhole bh) {
        final int blocks = this.blocks;
        final int[] decoded = this.decoded;
        final byte[] packed = this.packed;
        final int[] starts = this.starts;
        final int[] widths = this.widths;
        final int[] initial = this.initial;
        for (int i = 0; i < blocks; i++)
            BitPacker256.decompressStrictlySorted(initial[i], packed, starts[i], decoded, i * 256, widths[i]);
        bh.consume(decoded);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void decodeNativeFields(Blackhole bh) {
        for (int i = 0; i < blocks; i++)
            BitPacker256.decompressStrictlySorted(initial[i], packed, starts[i], decoded, i * 256, widths[i]);
        bh.consume(decoded);
    }
}
