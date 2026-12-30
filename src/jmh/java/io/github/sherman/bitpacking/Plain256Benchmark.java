package io.github.sherman.bitpacking;

import java.util.Arrays;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import jdk.incubator.vector.IntVector;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.Blackhole;

/** Each benchmark processes blocks * 256 integers at one fixed width. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(value = 1, jvmArgsAppend = {"--add-modules=jdk.incubator.vector", "-Xms512m", "-Xmx1g", "-XX:ObjectAlignmentInBytes=64"})
@Warmup(iterations = 4, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
public class Plain256Benchmark {
    @Param({"1", "3", "8", "13", "16", "24", "31"})
    public int bits;
    @Param({"16", "1"})
    public int blocks;

    private byte[] packed, expected;
    private int[] values, decoded, starts, widths;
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
        expected = new byte[blocks * 32 * bits];
        packed = new byte[expected.length];
        widths = new int[blocks];
        starts = new int[blocks];
        random = new SplittableRandom(0x1256c0decL + bits * 2L);
    }

    // Independent lane accumulators, outside the timed loops.
    static void reference(int[] src, int off, byte[] dst, int dest, int bits, boolean pair) {
        int length = pair ? 128 : 256;
        long mask = (1L << bits) - 1;
        for (int base = 0; base < 256; base += length) {
            for (int lane = 0; lane < 16; lane++) {
                int pos = dest + base * bits / 8;
                long buf = 0;
                int ready = 0;
                for (int i = lane; i < length; i += 16) {
                    buf |= (src[off + base + i] & mask) << ready;
                    ready += bits;
                    if (ready >= 32) {
                        for (int j = 0; j < 4; j++)
                            dst[pos + lane * 4 + j] = (byte) (buf >>> (8 * j));
                        pos += 64;
                        buf >>>= 32;
                        ready -= 32;
                    }
                }
                for (int j = 0; j < ready / 8; j++)
                    dst[pos + lane * (ready / 8) + j] = (byte) (buf >>> (8 * j));
            }
        }
    }

    static void encode128(int[] in, int ip, byte[] out, int op, int b) {
        int bytes = BitPacker256.compressedBlockSize(b);
        Objects.checkFromIndexSize(ip, 256, in.length);
        Objects.checkFromIndexSize(op, bytes, out.length);
        Block128Vector512Kernels.pack(in, ip, out, op, b, 0, 0);
        Block128Vector512Kernels.pack(in, ip + 128, out, op + 16 * b, b, 0, 0);
    }

    static void decode128(byte[] in, int ip, int[] out, int op, int b) {
        int bytes = BitPacker256.compressedBlockSize(b);
        Objects.checkFromIndexSize(ip, bytes, in.length);
        Objects.checkFromIndexSize(op, 256, out.length);
        Block128Vector512Kernels.unpack(in, ip, out, op, b, 0, 0);
        Block128Vector512Kernels.unpack(in, ip + 16 * b, out, op + 128, b, 0, 0);
    }

    @Setup(Level.Iteration)
    public void prepare() {
        int mask = (int) ((1L << bits) - 1);
        for (int i = 0; i < blocks; i++) {
            widths[i] = detect ? 0 : bits;
            int pos = starts[i] = 32 * i * bits;
            int off = i * 256;
            for (int j = 0; j < 256; j++) {
                int v = random.nextInt() & mask;
                if (j % 128 == 0)
                    v |= 1 << (bits - 1);
                values[off + j] = v;
            }
            reference(values, off, expected, pos, bits, pair);
            if (pair) {
                encode128(values, off, packed, pos, bits);
                decode128(packed, pos, decoded, off, bits);
            } else {
                BitPacker256.compress(values, off, packed, pos, bits);
                BitPacker256.decompress(packed, pos, decoded, off, bits);
            }
        }
        if (!Arrays.equals(expected, packed) || !Arrays.equals(decoded, values))
            throw new AssertionError("Setup mismatch");
        if (encode)
            Arrays.fill(packed, (byte) 0x55);
        else if (!detect)
            Arrays.fill(decoded, 0x55555555);
        hash = hash * 31 + Arrays.hashCode(values);
        iterations++;
    }

    @TearDown(Level.Iteration)
    public void checkResult() {
        for (int width : widths)
            if (width != bits)
                throw new AssertionError("Wrong width");
        if (!Arrays.equals(expected, packed) || !Arrays.equals(decoded, values))
            throw new AssertionError("Timed result mismatch");
    }

    @TearDown(Level.Trial)
    public void verify() {
        System.out.printf("%n# Plain256 %s %s %d %d %d %016x%n", pair ? "pair" : "native", detect ? "detect" : encode ? "encode" : "decode",
            bits, blocks, iterations, hash);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void detectPair(Blackhole bh) {
        for (int i = 0; i < blocks; i++) {
            int ip = i * 256;
            Objects.checkFromIndexSize(ip, 256, values.length);
            widths[i] = Math.max(Block128Vector512Kernels.numBits(values, ip, 0, 0),
                Block128Vector512Kernels.numBits(values, ip + 128, 0, 0));
        }
        bh.consume(widths);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void detectNative(Blackhole bh) {
        for (int i = 0; i < blocks; i++)
            widths[i] = BitPacker256.numBits(values, i * 256);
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
        for (int i = 0; i < blocks; i++)
            encode128(values, i * 256, packed, starts[i], widths[i]);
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
        for (int i = 0; i < blocks; i++)
            BitPacker256.compress(values, i * 256, packed, starts[i], widths[i]);
        bh.consume(packed);
    }

    // Keep the original field reads in both NativeFields controls to isolate caller-side JIT effects.
    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void encodeNativeFields(Blackhole bh) {
        for (int i = 0; i < blocks; i++)
            BitPacker256.compress(values, i * 256, packed, starts[i], widths[i]);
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
        for (int i = 0; i < blocks; i++)
            decode128(packed, starts[i], decoded, i * 256, widths[i]);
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
        for (int i = 0; i < blocks; i++)
            BitPacker256.decompress(packed, starts[i], decoded, i * 256, widths[i]);
        bh.consume(decoded);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void decodeNativeFields(Blackhole bh) {
        for (int i = 0; i < blocks; i++)
            BitPacker256.decompress(packed, starts[i], decoded, i * 256, widths[i]);
        bh.consume(decoded);
    }
}
