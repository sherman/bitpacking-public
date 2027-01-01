package io.github.sherman.bitpacking;

import static io.github.sherman.bitpacking.PreferredVectorSupport.*;

import java.util.Arrays;
import jdk.incubator.vector.*;

/**
 * Fallback for 128 integers. Detection and packing are scalar.
 * The generated kernels decode eight rows of 16 interleaved streams using the JVM's preferred vector width.
 * Modes are 0 (plain), 1 (sorted), and 2 (strictly sorted).
 *
 * <p>AVX2 decodes two groups of eight streams. When C2 unrolls the loop, it can load the second group
 * before storing the first. The bit width determines how many rows can be extracted before unpacking
 * the tail. Keeping both groups live can exceed the 16 YMM registers and spill vectors to the stack.
 * At selected widths, {@link KernelConfig#FENCE_LOADS} enables {@link java.lang.invoke.VarHandle#acquireFence()}
 * after the eight stores. On x86-64 HotSpot 25 this constrained scheduling without emitting a hardware
 * fence. Decoding is correct with either schedule.
 *
 * <p>We leave widths 1–3, 6, 7, 11 and 32 unfenced because C2 already avoided spills. At 19 and 20 bits,
 * removing one spill helped mainly when it crossed a page and slightly increased median time when it fit
 * in a cache line. At 14 and 15 bits the median improved in both cases. At 10 bits we favor consecutive
 * blocks despite a slower single call in the benchmark loop. Recheck both call counts and stack placement
 * when changing the generator or JDK.
 */
final class Block128Fallback {
    private Block128Fallback() {}

    static int numBits(int[] input, int offset, int mode, int initial) {
        int union = 0;
        int previous = initial;
        for (int i = 0; i < 128; i++) {
            int value = input[offset + i];
            union |= mode == 0 ? value : value - previous - (mode == 2 ? 1 : 0);
            previous = value;
        }
        return 32 - Integer.numberOfLeadingZeros(union | 1);
    }

    private static int byteIndex(int bits, int lane, int position) {
        int word = position >>> 5;
        int bytes = word < bits / 4 ? 4 : bits % 4;
        return word * 64 + lane * bytes + ((position & 31) >>> 3);
    }

    static void pack(int[] in, int ip, byte[] out, int op, int bits, int mode, int initial) {
        Arrays.fill(out, op, op + bits * 16, (byte) 0);
        int previous = initial;
        for (int i = 0; i < 128; i++) {
            int current = in[ip + i];
            int value = mode == 0 ? current : current - previous - (mode == 2 ? 1 : 0);
            previous = current;
            for (int b = 0; b < bits; b++) {
                int position = (i >>> 4) * bits + b;
                out[op + byteIndex(bits, i & 15, position)] |= (byte) (((value >>> b) & 1) << (position & 7));
            }
        }
    }

    static void unpack(byte[] in, int ip, int[] out, int op, int bits, int mode, int initial) {
        if (FULL_GROUPS) {
            unpackPreferred(in, ip, out, op, bits);
        } else {
            unpackStreams(in, ip, out, op, bits);
        }
        if (mode != 0) {
            restore(out, op, initial, mode == 2 ? 1 : 0, BitPacker128.BLOCK_LEN);
        }
    }

    // A scalable vector can have, for example, 12 lanes. In that case decode
    // each stream separately, keeping at most 31 pending bits plus one byte.
    static void unpackStreams(byte[] in, int ip, int[] out, int op, int bits) {
        int mask = -1 >>> (32 - bits);
        for (int lane = 0; lane < 16; lane++) {
            long pending = 0;
            int available = 0;
            int dest = op + lane;
            for (int b = 0; b < bits; b++) {
                int index = ip + byteIndex(bits, lane, b * 8);
                pending |= (in[index] & 255L) << available;
                available += 8;
                while (available >= bits) {
                    out[dest] = (int) pending & mask;
                    dest += 16;
                    pending >>>= bits;
                    available -= bits;
                }
            }
        }
    }

    // Keep decoder shuffles out of scalar width detection and packing.
    private static final class Shuffles {
        private static final VectorShuffle<Byte> HEAD1 = expand(1, 0);
        private static final VectorShuffle<Byte> HEAD3 = expand(3, 0);
        private static final VectorShuffle<Byte> TAIL1 = expand(1, LANES * 3);
        private static final VectorShuffle<Byte> TAIL3 = expand(3, LANES);
    }

    static IntVector tail1(byte[] in, int end) {
        return ByteVector.fromArray(B, in, end - B.length()).rearrange(Shuffles.TAIL1).reinterpretAsInts().and(0xff);
    }

    static IntVector tail3(byte[] in, int end) {
        return ByteVector.fromArray(B, in, end - B.length()).rearrange(Shuffles.TAIL3).reinterpretAsInts().and(0xffffff);
    }

    // Widths 1–3 have no preceding full word. Never read before the input offset
    // or beyond the last byte, even if the whole block is shorter than a vector.
    static IntVector shortBlock1(byte[] in, int ip, int i) {
        ByteVector bytes = switch (LANES) {
            case 2 -> ShortVector.broadcast(ShortVector.SPECIES_PREFERRED, (short) SHORT.get(in, ip + i)).reinterpretAsBytes();
            case 4 -> IntVector.broadcast(S, (int) INT.get(in, ip + i)).reinterpretAsBytes();
            case 8 -> LongVector.broadcast(LongVector.SPECIES_PREFERRED, (long) LONG.get(in, ip + i)).reinterpretAsBytes();
            default -> ByteVector.fromArray(B, in, ip, B.indexInRange(0, 16));
        };
        return bytes.rearrange(Shuffles.HEAD1).reinterpretAsInts().and(0xff);
    }

    static IntVector shortBlock2(byte[] in, int ip, int i) {
        return i == 0 ? head2(in, ip) : tail2(in, ip + (i + LANES) * 2);
    }

    static IntVector shortBlock3(byte[] in, int ip, int i) {
        if (i != 0) {
            return tail3(in, ip + (i + LANES) * 3);
        }
        ByteVector bytes = B.length() <= 48 ? ByteVector.fromArray(B, in, ip) : ByteVector.fromArray(B, in, ip, B.indexInRange(0, 48));
        return bytes.rearrange(Shuffles.HEAD3).reinterpretAsInts().and(0xffffff);
    }

    // Generated by tools/fallback128/generate.py from here to the end of the class.
    // Keep one switch. Splitting it let C2 inline both dispatch and unpacking into the caller,
    // leaving too little room for the prefix sums and causing vector allocations in sorted modes.
    private static void unpackPreferred(byte[] in, int ip, int[] out, int op, int bits) {
        switch (bits) {
            case 1 -> Block128FallbackWidth1.decompress(in, ip, out, op);
            case 2 -> Block128FallbackWidth2.decompress(in, ip, out, op);
            case 3 -> Block128FallbackWidth3.decompress(in, ip, out, op);
            case 4 -> Block128FallbackWidth4.decompress(in, ip, out, op);
            case 5 -> Block128FallbackWidth5.decompress(in, ip, out, op);
            case 6 -> Block128FallbackWidth6.decompress(in, ip, out, op);
            case 7 -> Block128FallbackWidth7.decompress(in, ip, out, op);
            case 8 -> Block128FallbackWidth8.decompress(in, ip, out, op);
            case 9 -> Block128FallbackWidth9.decompress(in, ip, out, op);
            case 10 -> Block128FallbackWidth10.decompress(in, ip, out, op);
            case 11 -> Block128FallbackWidth11.decompress(in, ip, out, op);
            case 12 -> Block128FallbackWidth12.decompress(in, ip, out, op);
            case 13 -> Block128FallbackWidth13.decompress(in, ip, out, op);
            case 14 -> Block128FallbackWidth14.decompress(in, ip, out, op);
            case 15 -> Block128FallbackWidth15.decompress(in, ip, out, op);
            case 16 -> Block128FallbackWidth16.decompress(in, ip, out, op);
            case 17 -> Block128FallbackWidth17.decompress(in, ip, out, op);
            case 18 -> Block128FallbackWidth18.decompress(in, ip, out, op);
            case 19 -> Block128FallbackWidth19.decompress(in, ip, out, op);
            case 20 -> Block128FallbackWidth20.decompress(in, ip, out, op);
            case 21 -> Block128FallbackWidth21.decompress(in, ip, out, op);
            case 22 -> Block128FallbackWidth22.decompress(in, ip, out, op);
            case 23 -> Block128FallbackWidth23.decompress(in, ip, out, op);
            case 24 -> Block128FallbackWidth24.decompress(in, ip, out, op);
            case 25 -> Block128FallbackWidth25.decompress(in, ip, out, op);
            case 26 -> Block128FallbackWidth26.decompress(in, ip, out, op);
            case 27 -> Block128FallbackWidth27.decompress(in, ip, out, op);
            case 28 -> Block128FallbackWidth28.decompress(in, ip, out, op);
            case 29 -> Block128FallbackWidth29.decompress(in, ip, out, op);
            case 30 -> Block128FallbackWidth30.decompress(in, ip, out, op);
            case 31 -> Block128FallbackWidth31.decompress(in, ip, out, op);
            case 32 -> Block128FallbackWidth32.decompress(in, ip, out, op);
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }
}
