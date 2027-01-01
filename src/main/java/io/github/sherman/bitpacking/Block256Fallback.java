package io.github.sherman.bitpacking;

import static io.github.sherman.bitpacking.KernelConfig.*;
import static io.github.sherman.bitpacking.PreferredVectorSupport.*;
import static jdk.incubator.vector.VectorOperators.*;

import jdk.incubator.vector.*;

/**
 * Selects the kernel for the caller's bit width and provides the shared fallback operations.
 *
 * <p>AVX2 processes 16 rows of 16 streams in groups of eight lanes. On x86-64 with eight lanes,
 * {@link KernelConfig#FENCE_LOADS} enables {@link java.lang.invoke.VarHandle#acquireFence()}
 * at selected boundaries to limit how far C2 schedules loads ahead of their use. On HotSpot 25
 * this reduced register pressure without emitting a hardware fence. The codec is correct without
 * these fences.
 *
 * <p>Plain compression separates successive eight-lane loads. At 4–32 bits both sorted encoders
 * separate rows within each group of eight streams, giving 15 fences per group. This can also
 * help C2 reuse a mask. At 13 bits the sorted encoder broadcast the field mask once with fences
 * and 30 times without them. Neither version spilled a vector.
 *
 * <p>At 1–3 bits many deltas feed one packed word. A balanced OR tree with freely scheduled loads
 * avoided the spills that per-row fences introduced in both sorted encoders.
 *
 * <p>All three decoders share the same unpacker. It separates output rows, except at 1 and 2 bits
 * where every row uses the same packed word per stream. There it reloads the input every four rows
 * and places a fence only between those groups to keep fewer vectors live at once.
 */
final class Block256Fallback {
    // Keep S local. Sharing it caused spills in 20-bit compression on HotSpot 25 with AVX disabled.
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

    private Block256Fallback() {}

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
    static void compress(int[] in, int ip, byte[] out, int op, int bits) {
        if (bits <= 16) {
            compressLow(in, ip, out, op, bits);
        } else {
            compressHigh(in, ip, out, op, bits);
        }
    }

    private static void compressLow(int[] in, int ip, byte[] out, int op, int bits) {
        switch (bits) {
            case 1 -> {
                Block256FallbackWidth1.compress(in, ip, out, op);
                return;
            }
            case 2 -> {
                Block256FallbackWidth2.compress(in, ip, out, op);
                return;
            }
            case 3 -> {
                Block256FallbackWidth3.compress(in, ip, out, op);
                return;
            }
            case 4 -> {
                Block256FallbackWidth4.compress(in, ip, out, op);
                return;
            }
            case 5 -> {
                Block256FallbackWidth5.compress(in, ip, out, op);
                return;
            }
            case 6 -> {
                Block256FallbackWidth6.compress(in, ip, out, op);
                return;
            }
            case 7 -> {
                Block256FallbackWidth7.compress(in, ip, out, op);
                return;
            }
            case 8 -> {
                Block256FallbackWidth8.compress(in, ip, out, op);
                return;
            }
            case 9 -> {
                Block256FallbackWidth9.compress(in, ip, out, op);
                return;
            }
            case 10 -> {
                Block256FallbackWidth10.compress(in, ip, out, op);
                return;
            }
            case 11 -> {
                Block256FallbackWidth11.compress(in, ip, out, op);
                return;
            }
            case 12 -> {
                Block256FallbackWidth12.compress(in, ip, out, op);
                return;
            }
            case 13 -> {
                Block256FallbackWidth13.compress(in, ip, out, op);
                return;
            }
            case 14 -> {
                Block256FallbackWidth14.compress(in, ip, out, op);
                return;
            }
            case 15 -> {
                Block256FallbackWidth15.compress(in, ip, out, op);
                return;
            }
            case 16 -> {
                Block256FallbackWidth16.compress(in, ip, out, op);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void compressHigh(int[] in, int ip, byte[] out, int op, int bits) {
        switch (bits) {
            case 17 -> {
                Block256FallbackWidth17.compress(in, ip, out, op);
                return;
            }
            case 18 -> {
                Block256FallbackWidth18.compress(in, ip, out, op);
                return;
            }
            case 19 -> {
                Block256FallbackWidth19.compress(in, ip, out, op);
                return;
            }
            case 20 -> {
                Block256FallbackWidth20.compress(in, ip, out, op);
                return;
            }
            case 21 -> {
                Block256FallbackWidth21.compress(in, ip, out, op);
                return;
            }
            case 22 -> {
                Block256FallbackWidth22.compress(in, ip, out, op);
                return;
            }
            case 23 -> {
                Block256FallbackWidth23.compress(in, ip, out, op);
                return;
            }
            case 24 -> {
                Block256FallbackWidth24.compress(in, ip, out, op);
                return;
            }
            case 25 -> {
                Block256FallbackWidth25.compress(in, ip, out, op);
                return;
            }
            case 26 -> {
                Block256FallbackWidth26.compress(in, ip, out, op);
                return;
            }
            case 27 -> {
                Block256FallbackWidth27.compress(in, ip, out, op);
                return;
            }
            case 28 -> {
                Block256FallbackWidth28.compress(in, ip, out, op);
                return;
            }
            case 29 -> {
                Block256FallbackWidth29.compress(in, ip, out, op);
                return;
            }
            case 30 -> {
                Block256FallbackWidth30.compress(in, ip, out, op);
                return;
            }
            case 31 -> {
                Block256FallbackWidth31.compress(in, ip, out, op);
                return;
            }
            case 32 -> {
                Block256FallbackWidth32.compress(in, ip, out, op);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    static void compressSorted(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        if (bits <= 16) {
            compressSortedLow(in, ip, out, op, bits, initial);
        } else {
            compressSortedHigh(in, ip, out, op, bits, initial);
        }
    }

    private static void compressSortedLow(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        switch (bits) {
            case 1 -> {
                Block256FallbackWidth1.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 2 -> {
                Block256FallbackWidth2.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 3 -> {
                Block256FallbackWidth3.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 4 -> {
                Block256FallbackWidth4.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 5 -> {
                Block256FallbackWidth5.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 6 -> {
                Block256FallbackWidth6.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 7 -> {
                Block256FallbackWidth7.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 8 -> {
                Block256FallbackWidth8.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 9 -> {
                Block256FallbackWidth9.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 10 -> {
                Block256FallbackWidth10.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 11 -> {
                Block256FallbackWidth11.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 12 -> {
                Block256FallbackWidth12.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 13 -> {
                Block256FallbackWidth13.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 14 -> {
                Block256FallbackWidth14.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 15 -> {
                Block256FallbackWidth15.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 16 -> {
                Block256FallbackWidth16.compressSorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void compressSortedHigh(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        switch (bits) {
            case 17 -> {
                Block256FallbackWidth17.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 18 -> {
                Block256FallbackWidth18.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 19 -> {
                Block256FallbackWidth19.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 20 -> {
                Block256FallbackWidth20.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 21 -> {
                Block256FallbackWidth21.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 22 -> {
                Block256FallbackWidth22.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 23 -> {
                Block256FallbackWidth23.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 24 -> {
                Block256FallbackWidth24.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 25 -> {
                Block256FallbackWidth25.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 26 -> {
                Block256FallbackWidth26.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 27 -> {
                Block256FallbackWidth27.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 28 -> {
                Block256FallbackWidth28.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 29 -> {
                Block256FallbackWidth29.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 30 -> {
                Block256FallbackWidth30.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 31 -> {
                Block256FallbackWidth31.compressSorted(in, ip, out, op, initial);
                return;
            }
            case 32 -> {
                Block256FallbackWidth32.compressSorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    static void compressStrictlySorted(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        if (bits <= 16) {
            compressStrictlySortedLow(in, ip, out, op, bits, initial);
        } else {
            compressStrictlySortedHigh(in, ip, out, op, bits, initial);
        }
    }

    private static void compressStrictlySortedLow(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        switch (bits) {
            case 1 -> {
                Block256FallbackWidth1.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 2 -> {
                Block256FallbackWidth2.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 3 -> {
                Block256FallbackWidth3.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 4 -> {
                Block256FallbackWidth4.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 5 -> {
                Block256FallbackWidth5.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 6 -> {
                Block256FallbackWidth6.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 7 -> {
                Block256FallbackWidth7.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 8 -> {
                Block256FallbackWidth8.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 9 -> {
                Block256FallbackWidth9.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 10 -> {
                Block256FallbackWidth10.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 11 -> {
                Block256FallbackWidth11.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 12 -> {
                Block256FallbackWidth12.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 13 -> {
                Block256FallbackWidth13.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 14 -> {
                Block256FallbackWidth14.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 15 -> {
                Block256FallbackWidth15.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 16 -> {
                Block256FallbackWidth16.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void compressStrictlySortedHigh(int[] in, int ip, byte[] out, int op, int bits, int initial) {
        switch (bits) {
            case 17 -> {
                Block256FallbackWidth17.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 18 -> {
                Block256FallbackWidth18.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 19 -> {
                Block256FallbackWidth19.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 20 -> {
                Block256FallbackWidth20.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 21 -> {
                Block256FallbackWidth21.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 22 -> {
                Block256FallbackWidth22.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 23 -> {
                Block256FallbackWidth23.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 24 -> {
                Block256FallbackWidth24.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 25 -> {
                Block256FallbackWidth25.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 26 -> {
                Block256FallbackWidth26.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 27 -> {
                Block256FallbackWidth27.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 28 -> {
                Block256FallbackWidth28.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 29 -> {
                Block256FallbackWidth29.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 30 -> {
                Block256FallbackWidth30.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 31 -> {
                Block256FallbackWidth31.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 32 -> {
                Block256FallbackWidth32.compressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    static void decompress(byte[] in, int ip, int[] out, int op, int bits) {
        if (bits <= 16) {
            decompressLow(in, ip, out, op, bits);
        } else {
            decompressHigh(in, ip, out, op, bits);
        }
    }

    private static void decompressLow(byte[] in, int ip, int[] out, int op, int bits) {
        switch (bits) {
            case 1 -> {
                Block256FallbackWidth1.decompress(in, ip, out, op);
                return;
            }
            case 2 -> {
                Block256FallbackWidth2.decompress(in, ip, out, op);
                return;
            }
            case 3 -> {
                Block256FallbackWidth3.decompress(in, ip, out, op);
                return;
            }
            case 4 -> {
                Block256FallbackWidth4.decompress(in, ip, out, op);
                return;
            }
            case 5 -> {
                Block256FallbackWidth5.decompress(in, ip, out, op);
                return;
            }
            case 6 -> {
                Block256FallbackWidth6.decompress(in, ip, out, op);
                return;
            }
            case 7 -> {
                Block256FallbackWidth7.decompress(in, ip, out, op);
                return;
            }
            case 8 -> {
                Block256FallbackWidth8.decompress(in, ip, out, op);
                return;
            }
            case 9 -> {
                Block256FallbackWidth9.decompress(in, ip, out, op);
                return;
            }
            case 10 -> {
                Block256FallbackWidth10.decompress(in, ip, out, op);
                return;
            }
            case 11 -> {
                Block256FallbackWidth11.decompress(in, ip, out, op);
                return;
            }
            case 12 -> {
                Block256FallbackWidth12.decompress(in, ip, out, op);
                return;
            }
            case 13 -> {
                Block256FallbackWidth13.decompress(in, ip, out, op);
                return;
            }
            case 14 -> {
                Block256FallbackWidth14.decompress(in, ip, out, op);
                return;
            }
            case 15 -> {
                Block256FallbackWidth15.decompress(in, ip, out, op);
                return;
            }
            case 16 -> {
                Block256FallbackWidth16.decompress(in, ip, out, op);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void decompressHigh(byte[] in, int ip, int[] out, int op, int bits) {
        switch (bits) {
            case 17 -> {
                Block256FallbackWidth17.decompress(in, ip, out, op);
                return;
            }
            case 18 -> {
                Block256FallbackWidth18.decompress(in, ip, out, op);
                return;
            }
            case 19 -> {
                Block256FallbackWidth19.decompress(in, ip, out, op);
                return;
            }
            case 20 -> {
                Block256FallbackWidth20.decompress(in, ip, out, op);
                return;
            }
            case 21 -> {
                Block256FallbackWidth21.decompress(in, ip, out, op);
                return;
            }
            case 22 -> {
                Block256FallbackWidth22.decompress(in, ip, out, op);
                return;
            }
            case 23 -> {
                Block256FallbackWidth23.decompress(in, ip, out, op);
                return;
            }
            case 24 -> {
                Block256FallbackWidth24.decompress(in, ip, out, op);
                return;
            }
            case 25 -> {
                Block256FallbackWidth25.decompress(in, ip, out, op);
                return;
            }
            case 26 -> {
                Block256FallbackWidth26.decompress(in, ip, out, op);
                return;
            }
            case 27 -> {
                Block256FallbackWidth27.decompress(in, ip, out, op);
                return;
            }
            case 28 -> {
                Block256FallbackWidth28.decompress(in, ip, out, op);
                return;
            }
            case 29 -> {
                Block256FallbackWidth29.decompress(in, ip, out, op);
                return;
            }
            case 30 -> {
                Block256FallbackWidth30.decompress(in, ip, out, op);
                return;
            }
            case 31 -> {
                Block256FallbackWidth31.decompress(in, ip, out, op);
                return;
            }
            case 32 -> {
                Block256FallbackWidth32.decompress(in, ip, out, op);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    static void decompressSorted(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        if (bits <= 16) {
            decompressSortedLow(in, ip, out, op, bits, initial);
        } else {
            decompressSortedHigh(in, ip, out, op, bits, initial);
        }
    }

    private static void decompressSortedLow(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        switch (bits) {
            case 1 -> {
                Block256FallbackWidth1.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 2 -> {
                Block256FallbackWidth2.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 3 -> {
                Block256FallbackWidth3.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 4 -> {
                Block256FallbackWidth4.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 5 -> {
                Block256FallbackWidth5.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 6 -> {
                Block256FallbackWidth6.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 7 -> {
                Block256FallbackWidth7.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 8 -> {
                Block256FallbackWidth8.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 9 -> {
                Block256FallbackWidth9.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 10 -> {
                Block256FallbackWidth10.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 11 -> {
                Block256FallbackWidth11.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 12 -> {
                Block256FallbackWidth12.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 13 -> {
                Block256FallbackWidth13.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 14 -> {
                Block256FallbackWidth14.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 15 -> {
                Block256FallbackWidth15.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 16 -> {
                Block256FallbackWidth16.decompressSorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void decompressSortedHigh(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        switch (bits) {
            case 17 -> {
                Block256FallbackWidth17.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 18 -> {
                Block256FallbackWidth18.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 19 -> {
                Block256FallbackWidth19.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 20 -> {
                Block256FallbackWidth20.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 21 -> {
                Block256FallbackWidth21.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 22 -> {
                Block256FallbackWidth22.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 23 -> {
                Block256FallbackWidth23.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 24 -> {
                Block256FallbackWidth24.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 25 -> {
                Block256FallbackWidth25.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 26 -> {
                Block256FallbackWidth26.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 27 -> {
                Block256FallbackWidth27.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 28 -> {
                Block256FallbackWidth28.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 29 -> {
                Block256FallbackWidth29.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 30 -> {
                Block256FallbackWidth30.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 31 -> {
                Block256FallbackWidth31.decompressSorted(in, ip, out, op, initial);
                return;
            }
            case 32 -> {
                Block256FallbackWidth32.decompressSorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    static void decompressStrictlySorted(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        if (bits <= 16) {
            decompressStrictlySortedLow(in, ip, out, op, bits, initial);
        } else {
            decompressStrictlySortedHigh(in, ip, out, op, bits, initial);
        }
    }

    private static void decompressStrictlySortedLow(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        switch (bits) {
            case 1 -> {
                Block256FallbackWidth1.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 2 -> {
                Block256FallbackWidth2.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 3 -> {
                Block256FallbackWidth3.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 4 -> {
                Block256FallbackWidth4.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 5 -> {
                Block256FallbackWidth5.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 6 -> {
                Block256FallbackWidth6.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 7 -> {
                Block256FallbackWidth7.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 8 -> {
                Block256FallbackWidth8.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 9 -> {
                Block256FallbackWidth9.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 10 -> {
                Block256FallbackWidth10.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 11 -> {
                Block256FallbackWidth11.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 12 -> {
                Block256FallbackWidth12.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 13 -> {
                Block256FallbackWidth13.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 14 -> {
                Block256FallbackWidth14.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 15 -> {
                Block256FallbackWidth15.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 16 -> {
                Block256FallbackWidth16.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void decompressStrictlySortedHigh(byte[] in, int ip, int[] out, int op, int bits, int initial) {
        switch (bits) {
            case 17 -> {
                Block256FallbackWidth17.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 18 -> {
                Block256FallbackWidth18.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 19 -> {
                Block256FallbackWidth19.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 20 -> {
                Block256FallbackWidth20.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 21 -> {
                Block256FallbackWidth21.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 22 -> {
                Block256FallbackWidth22.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 23 -> {
                Block256FallbackWidth23.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 24 -> {
                Block256FallbackWidth24.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 25 -> {
                Block256FallbackWidth25.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 26 -> {
                Block256FallbackWidth26.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 27 -> {
                Block256FallbackWidth27.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 28 -> {
                Block256FallbackWidth28.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 29 -> {
                Block256FallbackWidth29.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 30 -> {
                Block256FallbackWidth30.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 31 -> {
                Block256FallbackWidth31.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            case 32 -> {
                Block256FallbackWidth32.decompressStrictlySorted(in, ip, out, op, initial);
                return;
            }
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }
}
