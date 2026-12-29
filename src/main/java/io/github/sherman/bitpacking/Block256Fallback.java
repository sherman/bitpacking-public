package io.github.sherman.bitpacking;

import static io.github.sherman.bitpacking.KernelConfig.*;
import static io.github.sherman.bitpacking.PreferredVectorSupport.*;
import static jdk.incubator.vector.VectorOperators.*;

import jdk.incubator.vector.*;

/**
 * One stateless instance per bit width for the 256-value fallback.
 * Width selection and input validation remain with the caller.
 *
 * <p>Each switch arm uses the final class for its width as the receiver type.
 * This lets C2 emit a direct call. The instances are shared across blocks.
 *
 * <p>In fixed-width benchmarks on a Ryzen 9 9900X3D (HotSpot 25.0.1, AVX2),
 * switching to static methods changed register allocation in the caller. C2
 * reloaded the loop index and benchmark state more often. Scalar stack loads in
 * the loop rose from two to nine for plain compression and from one to nine for
 * plain decompression.
 *
 * <p>Across eight fixed widths, static plain compression took 6.8% longer for one
 * block and 10.7% longer for 16 consecutive calls. With widths changing per block,
 * plain performance was similar and static calls helped single-block sorted
 * compression. Recheck both workloads before changing dispatch.
 */
abstract sealed class Block256Fallback permits Block256FallbackWidth1, Block256FallbackWidth2, Block256FallbackWidth3,
    Block256FallbackWidth4, Block256FallbackWidth5, Block256FallbackWidth6, Block256FallbackWidth7, Block256FallbackWidth8,
    Block256FallbackWidth9, Block256FallbackWidth10, Block256FallbackWidth11, Block256FallbackWidth12, Block256FallbackWidth13,
    Block256FallbackWidth14, Block256FallbackWidth15, Block256FallbackWidth16, Block256FallbackWidth17, Block256FallbackWidth18,
    Block256FallbackWidth19, Block256FallbackWidth20, Block256FallbackWidth21, Block256FallbackWidth22, Block256FallbackWidth23,
    Block256FallbackWidth24, Block256FallbackWidth25, Block256FallbackWidth26, Block256FallbackWidth27, Block256FallbackWidth28,
    Block256FallbackWidth29, Block256FallbackWidth30, Block256FallbackWidth31, Block256FallbackWidth32 {
    // Keep the species local. With a shared S, HotSpot 25 spilled registers in pack20 with AVX disabled.
    static final VectorSpecies<Integer> S = IntVector.SPECIES_PREFERRED;
    static final VectorSpecies<Byte> B = ByteVector.SPECIES_PREFERRED;
    static final int LANES = S.length();
    // Use scalar words for 64-bit vectors and vector sizes that cannot tile all 16 streams.
    static final boolean USE_PREFERRED = LANES >= 4 && FULL_GROUPS;
    static final VectorShuffle<Integer> PREVIOUS = VectorShuffle.fromOp(S, i -> Math.max(i - 1, 0));
    // At odd widths, eight or sixteen streams end in one half-width vector of shorts.
    static final VectorSpecies<Short> SHORTS = LANES == 16 ? ShortVector.SPECIES_256 : ShortVector.SPECIES_128;
    // For four streams, compact the low bytes into a long to avoid allocating a 64-bit vector.
    static final VectorShuffle<Byte> COMPACT_SHORTS = VectorShuffle.fromOp(B, i -> (i / 2 % LANES) * 4 + i % 2);

    Block256Fallback() {}

    static int numBits(int[] in, int ip) {
        if (!USE_PREFERRED) {
            return scalarNumBits(in, ip, PLAIN, 0);
        }
        IntVector union = IntVector.fromArray(S, in, ip);
        for (int i = LANES; i < Block256Plain.BLOCK_LEN; i += LANES) {
            union = union.or(IntVector.fromArray(S, in, ip + i));
        }
        return 32 - Integer.numberOfLeadingZeros(union.reduceLanes(OR) | 1);
    }

    static int numBitsSorted(int[] in, int ip, int initial, int step) {
        if (!USE_PREFERRED) {
            return scalarNumBits(in, ip, step == 0 ? SORTED : STRICTLY_SORTED, initial);
        }
        // The first vector starts at the input boundary. All other vectors can load
        // their predecessors directly, including across rows and vector groups.
        IntVector first = IntVector.fromArray(S, in, ip);
        IntVector union = first.sub(first.rearrange(PREVIOUS).withLane(0, initial)).sub(step);
        for (int i = LANES; i < Block256Plain.BLOCK_LEN; i += LANES) {
            IntVector current = IntVector.fromArray(S, in, ip + i);
            union = union.or(current.sub(IntVector.fromArray(S, in, ip + i - 1)).sub(step));
        }
        return 32 - Integer.numberOfLeadingZeros(union.reduceLanes(OR) | 1);
    }

    private static int scalarNumBits(int[] in, int ip, int mode, int initial) {
        return Math.max(Block128Fallback.numBits(in, ip, mode, initial), Block128Fallback.numBits(in, ip + 128, mode, in[ip + 127]));
    }

    // Work on one stream at a time. At most 31 pending bits and one new field fit in a long.
    static void packStreams(int[] in, int ip, byte[] out, int op, int bits, int mode, int initial) {
        long mask = (1L << bits) - 1;
        for (int lane = 0; lane < 16; lane++) {
            long pending = 0;
            int ready = 0;
            int group = op;
            for (int i = lane; i < Block256Plain.BLOCK_LEN; i += 16) {
                int field = in[ip + i];
                if (mode != PLAIN) {
                    int previous = i == 0 ? initial : in[ip + i - 1];
                    field -= previous + (mode - 1);
                }
                pending |= (field & mask) << ready;
                ready += bits;
                if (ready >= 32) {
                    INT.set(out, group + 4 * lane, (int) pending);
                    group += 64;
                    pending >>>= 32;
                    ready -= 32;
                }
            }
            if (ready != 0) {
                SHORT.set(out, group + 2 * lane, (short) pending);
            }
        }
    }

    static void unpackStreams(byte[] in, int ip, int[] out, int op, int bits) {
        int mask = -1 >>> (32 - bits);
        int words = bits / 2;
        for (int lane = 0; lane < 16; lane++) {
            long pending = 0;
            int available = 0;
            int word = 0;
            for (int i = lane; i < Block256Plain.BLOCK_LEN; i += 16) {
                if (available < bits) {
                    int group = ip + 64 * word;
                    if (word < words) {
                        pending |= ((int) INT.get(in, group + 4 * lane) & 0xffff_ffffL) << available;
                        available += 32;
                    } else {
                        pending |= ((short) SHORT.get(in, group + 2 * lane) & 0xffffL) << available;
                        available += 16;
                    }
                    word++;
                }
                out[op + i] = (int) pending & mask;
                pending >>>= bits;
                available -= bits;
            }
        }
    }

    // Generated by tools/plain256/generate.py from here to the end of the class.
    private static final Block256FallbackWidth1 W1 = new Block256FallbackWidth1();
    private static final Block256FallbackWidth2 W2 = new Block256FallbackWidth2();
    private static final Block256FallbackWidth3 W3 = new Block256FallbackWidth3();
    private static final Block256FallbackWidth4 W4 = new Block256FallbackWidth4();
    private static final Block256FallbackWidth5 W5 = new Block256FallbackWidth5();
    private static final Block256FallbackWidth6 W6 = new Block256FallbackWidth6();
    private static final Block256FallbackWidth7 W7 = new Block256FallbackWidth7();
    private static final Block256FallbackWidth8 W8 = new Block256FallbackWidth8();
    private static final Block256FallbackWidth9 W9 = new Block256FallbackWidth9();
    private static final Block256FallbackWidth10 W10 = new Block256FallbackWidth10();
    private static final Block256FallbackWidth11 W11 = new Block256FallbackWidth11();
    private static final Block256FallbackWidth12 W12 = new Block256FallbackWidth12();
    private static final Block256FallbackWidth13 W13 = new Block256FallbackWidth13();
    private static final Block256FallbackWidth14 W14 = new Block256FallbackWidth14();
    private static final Block256FallbackWidth15 W15 = new Block256FallbackWidth15();
    private static final Block256FallbackWidth16 W16 = new Block256FallbackWidth16();
    private static final Block256FallbackWidth17 W17 = new Block256FallbackWidth17();
    private static final Block256FallbackWidth18 W18 = new Block256FallbackWidth18();
    private static final Block256FallbackWidth19 W19 = new Block256FallbackWidth19();
    private static final Block256FallbackWidth20 W20 = new Block256FallbackWidth20();
    private static final Block256FallbackWidth21 W21 = new Block256FallbackWidth21();
    private static final Block256FallbackWidth22 W22 = new Block256FallbackWidth22();
    private static final Block256FallbackWidth23 W23 = new Block256FallbackWidth23();
    private static final Block256FallbackWidth24 W24 = new Block256FallbackWidth24();
    private static final Block256FallbackWidth25 W25 = new Block256FallbackWidth25();
    private static final Block256FallbackWidth26 W26 = new Block256FallbackWidth26();
    private static final Block256FallbackWidth27 W27 = new Block256FallbackWidth27();
    private static final Block256FallbackWidth28 W28 = new Block256FallbackWidth28();
    private static final Block256FallbackWidth29 W29 = new Block256FallbackWidth29();
    private static final Block256FallbackWidth30 W30 = new Block256FallbackWidth30();
    private static final Block256FallbackWidth31 W31 = new Block256FallbackWidth31();
    private static final Block256FallbackWidth32 W32 = new Block256FallbackWidth32();
    abstract void compress(int[] in, int ip, byte[] out, int op);

    static void pack(int[] in, int ip, byte[] out, int op, int bits) {
        if (bits <= 16) {
            packLow(in, ip, out, op, bits);
        } else {
            packHigh(in, ip, out, op, bits);
        }
    }

    private static void packLow(int[] in, int ip, byte[] out, int op, int bits) {
        switch (bits) {
            case 1 -> {
                W1.compress(in, ip, out, op);
                return;
            }
            case 2 -> {
                W2.compress(in, ip, out, op);
                return;
            }
            case 3 -> {
                W3.compress(in, ip, out, op);
                return;
            }
            case 4 -> {
                W4.compress(in, ip, out, op);
                return;
            }
            case 5 -> {
                W5.compress(in, ip, out, op);
                return;
            }
            case 6 -> {
                W6.compress(in, ip, out, op);
                return;
            }
            case 7 -> {
                W7.compress(in, ip, out, op);
                return;
            }
            case 8 -> {
                W8.compress(in, ip, out, op);
                return;
            }
            case 9 -> {
                W9.compress(in, ip, out, op);
                return;
            }
            case 10 -> {
                W10.compress(in, ip, out, op);
                return;
            }
            case 11 -> {
                W11.compress(in, ip, out, op);
                return;
            }
            case 12 -> {
                W12.compress(in, ip, out, op);
                return;
            }
            case 13 -> {
                W13.compress(in, ip, out, op);
                return;
            }
            case 14 -> {
                W14.compress(in, ip, out, op);
                return;
            }
            case 15 -> {
                W15.compress(in, ip, out, op);
                return;
            }
            case 16 -> {
                W16.compress(in, ip, out, op);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void packHigh(int[] in, int ip, byte[] out, int op, int bits) {
        switch (bits) {
            case 17 -> {
                W17.compress(in, ip, out, op);
                return;
            }
            case 18 -> {
                W18.compress(in, ip, out, op);
                return;
            }
            case 19 -> {
                W19.compress(in, ip, out, op);
                return;
            }
            case 20 -> {
                W20.compress(in, ip, out, op);
                return;
            }
            case 21 -> {
                W21.compress(in, ip, out, op);
                return;
            }
            case 22 -> {
                W22.compress(in, ip, out, op);
                return;
            }
            case 23 -> {
                W23.compress(in, ip, out, op);
                return;
            }
            case 24 -> {
                W24.compress(in, ip, out, op);
                return;
            }
            case 25 -> {
                W25.compress(in, ip, out, op);
                return;
            }
            case 26 -> {
                W26.compress(in, ip, out, op);
                return;
            }
            case 27 -> {
                W27.compress(in, ip, out, op);
                return;
            }
            case 28 -> {
                W28.compress(in, ip, out, op);
                return;
            }
            case 29 -> {
                W29.compress(in, ip, out, op);
                return;
            }
            case 30 -> {
                W30.compress(in, ip, out, op);
                return;
            }
            case 31 -> {
                W31.compress(in, ip, out, op);
                return;
            }
            case 32 -> {
                W32.compress(in, ip, out, op);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    abstract void compressSorted(int[] in, int ip, byte[] out, int op, int initial);

    static void packSorted(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        if (bits <= 16) {
            packSortedLow(in, ip, out, op, bits, initial);
        } else {
            packSortedHigh(in, ip, out, op, bits, initial);
        }
    }

    private static void packSortedLow(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        switch (bits) {
            case 1 -> {
                W1.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 2 -> {
                W2.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 3 -> {
                W3.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 4 -> {
                W4.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 5 -> {
                W5.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 6 -> {
                W6.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 7 -> {
                W7.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 8 -> {
                W8.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 9 -> {
                W9.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 10 -> {
                W10.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 11 -> {
                W11.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 12 -> {
                W12.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 13 -> {
                W13.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 14 -> {
                W14.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 15 -> {
                W15.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 16 -> {
                W16.compressSorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void packSortedHigh(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        switch (bits) {
            case 17 -> {
                W17.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 18 -> {
                W18.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 19 -> {
                W19.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 20 -> {
                W20.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 21 -> {
                W21.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 22 -> {
                W22.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 23 -> {
                W23.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 24 -> {
                W24.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 25 -> {
                W25.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 26 -> {
                W26.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 27 -> {
                W27.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 28 -> {
                W28.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 29 -> {
                W29.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 30 -> {
                W30.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 31 -> {
                W31.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 32 -> {
                W32.compressSorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    abstract void compressStrictlySorted(int[] in, int ip, byte[] out, int op, int initial);

    static void packStrictlySorted(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        if (bits <= 16) {
            packStrictlySortedLow(in, ip, out, op, bits, initial);
        } else {
            packStrictlySortedHigh(in, ip, out, op, bits, initial);
        }
    }

    private static void packStrictlySortedLow(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        switch (bits) {
            case 1 -> {
                W1.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 2 -> {
                W2.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 3 -> {
                W3.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 4 -> {
                W4.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 5 -> {
                W5.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 6 -> {
                W6.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 7 -> {
                W7.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 8 -> {
                W8.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 9 -> {
                W9.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 10 -> {
                W10.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 11 -> {
                W11.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 12 -> {
                W12.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 13 -> {
                W13.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 14 -> {
                W14.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 15 -> {
                W15.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 16 -> {
                W16.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void packStrictlySortedHigh(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        switch (bits) {
            case 17 -> {
                W17.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 18 -> {
                W18.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 19 -> {
                W19.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 20 -> {
                W20.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 21 -> {
                W21.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 22 -> {
                W22.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 23 -> {
                W23.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 24 -> {
                W24.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 25 -> {
                W25.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 26 -> {
                W26.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 27 -> {
                W27.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 28 -> {
                W28.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 29 -> {
                W29.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 30 -> {
                W30.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 31 -> {
                W31.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 32 -> {
                W32.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    abstract void decompress(byte[] in, int ip, int[] out, int op);

    static void unpack(byte[] in, int ip, int[] out, int op, int bits) {
        if (bits <= 16) {
            unpackLow(in, ip, out, op, bits);
        } else {
            unpackHigh(in, ip, out, op, bits);
        }
    }

    private static void unpackLow(byte[] in, int ip, int[] out, int op, int bits) {
        switch (bits) {
            case 1 -> {
                W1.decompress(in, ip, out, op);
                return;
            }
            case 2 -> {
                W2.decompress(in, ip, out, op);
                return;
            }
            case 3 -> {
                W3.decompress(in, ip, out, op);
                return;
            }
            case 4 -> {
                W4.decompress(in, ip, out, op);
                return;
            }
            case 5 -> {
                W5.decompress(in, ip, out, op);
                return;
            }
            case 6 -> {
                W6.decompress(in, ip, out, op);
                return;
            }
            case 7 -> {
                W7.decompress(in, ip, out, op);
                return;
            }
            case 8 -> {
                W8.decompress(in, ip, out, op);
                return;
            }
            case 9 -> {
                W9.decompress(in, ip, out, op);
                return;
            }
            case 10 -> {
                W10.decompress(in, ip, out, op);
                return;
            }
            case 11 -> {
                W11.decompress(in, ip, out, op);
                return;
            }
            case 12 -> {
                W12.decompress(in, ip, out, op);
                return;
            }
            case 13 -> {
                W13.decompress(in, ip, out, op);
                return;
            }
            case 14 -> {
                W14.decompress(in, ip, out, op);
                return;
            }
            case 15 -> {
                W15.decompress(in, ip, out, op);
                return;
            }
            case 16 -> {
                W16.decompress(in, ip, out, op);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void unpackHigh(byte[] in, int ip, int[] out, int op, int bits) {
        switch (bits) {
            case 17 -> {
                W17.decompress(in, ip, out, op);
                return;
            }
            case 18 -> {
                W18.decompress(in, ip, out, op);
                return;
            }
            case 19 -> {
                W19.decompress(in, ip, out, op);
                return;
            }
            case 20 -> {
                W20.decompress(in, ip, out, op);
                return;
            }
            case 21 -> {
                W21.decompress(in, ip, out, op);
                return;
            }
            case 22 -> {
                W22.decompress(in, ip, out, op);
                return;
            }
            case 23 -> {
                W23.decompress(in, ip, out, op);
                return;
            }
            case 24 -> {
                W24.decompress(in, ip, out, op);
                return;
            }
            case 25 -> {
                W25.decompress(in, ip, out, op);
                return;
            }
            case 26 -> {
                W26.decompress(in, ip, out, op);
                return;
            }
            case 27 -> {
                W27.decompress(in, ip, out, op);
                return;
            }
            case 28 -> {
                W28.decompress(in, ip, out, op);
                return;
            }
            case 29 -> {
                W29.decompress(in, ip, out, op);
                return;
            }
            case 30 -> {
                W30.decompress(in, ip, out, op);
                return;
            }
            case 31 -> {
                W31.decompress(in, ip, out, op);
                return;
            }
            case 32 -> {
                W32.decompress(in, ip, out, op);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    abstract void decompressSorted(byte[] in, int ip, int[] out, int op, int initial);

    static void unpackSorted(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        if (bits <= 16) {
            unpackSortedLow(in, ip, out, op, bits, initial);
        } else {
            unpackSortedHigh(in, ip, out, op, bits, initial);
        }
    }

    private static void unpackSortedLow(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        switch (bits) {
            case 1 -> {
                W1.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 2 -> {
                W2.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 3 -> {
                W3.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 4 -> {
                W4.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 5 -> {
                W5.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 6 -> {
                W6.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 7 -> {
                W7.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 8 -> {
                W8.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 9 -> {
                W9.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 10 -> {
                W10.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 11 -> {
                W11.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 12 -> {
                W12.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 13 -> {
                W13.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 14 -> {
                W14.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 15 -> {
                W15.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 16 -> {
                W16.decompressSorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void unpackSortedHigh(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        switch (bits) {
            case 17 -> {
                W17.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 18 -> {
                W18.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 19 -> {
                W19.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 20 -> {
                W20.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 21 -> {
                W21.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 22 -> {
                W22.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 23 -> {
                W23.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 24 -> {
                W24.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 25 -> {
                W25.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 26 -> {
                W26.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 27 -> {
                W27.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 28 -> {
                W28.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 29 -> {
                W29.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 30 -> {
                W30.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 31 -> {
                W31.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 32 -> {
                W32.decompressSorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    abstract void decompressStrictlySorted(byte[] in, int ip, int[] out, int op, int initial);

    static void unpackStrictlySorted(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        if (bits <= 16) {
            unpackStrictlySortedLow(in, ip, out, op, bits, initial);
        } else {
            unpackStrictlySortedHigh(in, ip, out, op, bits, initial);
        }
    }

    private static void unpackStrictlySortedLow(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        switch (bits) {
            case 1 -> {
                W1.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 2 -> {
                W2.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 3 -> {
                W3.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 4 -> {
                W4.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 5 -> {
                W5.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 6 -> {
                W6.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 7 -> {
                W7.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 8 -> {
                W8.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 9 -> {
                W9.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 10 -> {
                W10.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 11 -> {
                W11.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 12 -> {
                W12.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 13 -> {
                W13.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 14 -> {
                W14.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 15 -> {
                W15.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 16 -> {
                W16.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void unpackStrictlySortedHigh(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        switch (bits) {
            case 17 -> {
                W17.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 18 -> {
                W18.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 19 -> {
                W19.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 20 -> {
                W20.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 21 -> {
                W21.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 22 -> {
                W22.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 23 -> {
                W23.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 24 -> {
                W24.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 25 -> {
                W25.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 26 -> {
                W26.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 27 -> {
                W27.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 28 -> {
                W28.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 29 -> {
                W29.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 30 -> {
                W30.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 31 -> {
                W31.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 32 -> {
                W32.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }
}
