package io.github.sherman.bitpacking;

import static io.github.sherman.bitpacking.KernelConfig.*;
import static io.github.sherman.bitpacking.PreferredVectorSupport.*;
import static jdk.incubator.vector.VectorOperators.*;

import jdk.incubator.vector.*;

/**
 * Shared fallback for 256 integers. The generated kernels process 16 rows of 16 streams at the JVM's preferred
 * vector width. The eight-lane encoders call individual packers here for widths without a dedicated kernel.
 * Sorted scans and reconstruction use step 0 for ordinary gaps and step 1 for strictly sorted values.
 */
final class Fallback256 {
    // Keep the species local. With a shared S, HotSpot 25 spilled registers in pack20 with AVX disabled.
    private static final VectorSpecies<Integer> S = IntVector.SPECIES_PREFERRED;
    private static final VectorSpecies<Byte> B = ByteVector.SPECIES_PREFERRED;
    private static final int LANES = S.length();
    // Use scalar words for 64-bit vectors and vector sizes that cannot tile all 16 streams.
    private static final boolean USE_PREFERRED = LANES >= 4 && FULL_GROUPS;
    private static final VectorShuffle<Integer> PREVIOUS = VectorShuffle.fromOp(S, i -> Math.max(i - 1, 0));
    // At odd widths, eight or sixteen streams end in one half-width vector of shorts.
    private static final VectorSpecies<Short> SHORTS = LANES == 16 ? ShortVector.SPECIES_256 : ShortVector.SPECIES_128;
    // For four streams, compact the low bytes into a long to avoid allocating a 64-bit vector.
    private static final VectorShuffle<Byte> COMPACT_SHORTS = VectorShuffle.fromOp(B, i -> (i / 2 % LANES) * 4 + i % 2);

    private Fallback256() {}

    static int numBits(int[] in, int ip) {
        if (!USE_PREFERRED) {
            return scalarNumBits(in, ip, PLAIN, 0);
        }
        IntVector union = IntVector.fromArray(S, in, ip);
        for (int i = LANES; i < Plain256.BLOCK_LEN; i += LANES) {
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
        for (int i = LANES; i < Plain256.BLOCK_LEN; i += LANES) {
            IntVector current = IntVector.fromArray(S, in, ip + i);
            union = union.or(current.sub(IntVector.fromArray(S, in, ip + i - 1)).sub(step));
        }
        return 32 - Integer.numberOfLeadingZeros(union.reduceLanes(OR) | 1);
    }

    private static int scalarNumBits(int[] in, int ip, int mode, int initial) {
        return Math.max(Fallback128.numBits(in, ip, mode, initial), Fallback128.numBits(in, ip + 128, mode, in[ip + 127]));
    }

    static void pack(int[] in, int ip, byte[] out, int op, int bits, int mode, int initial) {
        if (USE_PREFERRED) {
            packPreferred(in, ip, out, op, bits, mode, initial);
        } else {
            packStreams(in, ip, out, op, bits, mode, initial);
        }
    }

    static void unpack(byte[] in, int ip, int[] out, int op, int bits) {
        if (EIGHT_LANES) {
            EightLane256Unpacker.unpack(in, ip, out, op, bits);
        } else if (USE_PREFERRED) {
            unpackPreferred(in, ip, out, op, bits);
        } else {
            unpackStreams(in, ip, out, op, bits);
        }
    }

    static void unpackSorted(byte[] in, int ip, int[] out, int op, int bits, int initial, int step) {
        unpack(in, ip, out, op, bits);
        restore256(out, op, initial, step);
    }

    // Work on one stream at a time. At most 31 pending bits and one new field fit in a long.
    static void packStreams(int[] in, int ip, byte[] out, int op, int bits, int mode, int initial) {
        long mask = (1L << bits) - 1;
        for (int lane = 0; lane < 16; lane++) {
            long pending = 0;
            int ready = 0;
            int group = op;
            for (int i = lane; i < Plain256.BLOCK_LEN; i += 16) {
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
            for (int i = lane; i < Plain256.BLOCK_LEN; i += 16) {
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
    private static void packPreferred(int[] in, int src, byte[] out, int dst, int bits, int mode, int initial) {
        if (bits <= 16) {
            packLow(in, src, out, dst, bits, mode, initial);
        } else {
            packHigh(in, src, out, dst, bits, mode, initial);
        }
    }

    private static void packLow(int[] in, int src, byte[] out, int dst, int bits, int mode, int initial) {
        switch (bits) {
            case 1 -> pack1(in, src, out, dst, mode, initial);
            case 2 -> pack2(in, src, out, dst, mode, initial);
            case 3 -> pack3(in, src, out, dst, mode, initial);
            case 4 -> pack4(in, src, out, dst, mode, initial);
            case 5 -> pack5(in, src, out, dst, mode, initial);
            case 6 -> pack6(in, src, out, dst, mode, initial);
            case 7 -> pack7(in, src, out, dst, mode, initial);
            case 8 -> pack8(in, src, out, dst, mode, initial);
            case 9 -> pack9(in, src, out, dst, mode, initial);
            case 10 -> pack10(in, src, out, dst, mode, initial);
            case 11 -> pack11(in, src, out, dst, mode, initial);
            case 12 -> pack12(in, src, out, dst, mode, initial);
            case 13 -> pack13(in, src, out, dst, mode, initial);
            case 14 -> pack14(in, src, out, dst, mode, initial);
            case 15 -> pack15(in, src, out, dst, mode, initial);
            case 16 -> pack16(in, src, out, dst, mode, initial);
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void packHigh(int[] in, int src, byte[] out, int dst, int bits, int mode, int initial) {
        switch (bits) {
            case 17 -> pack17(in, src, out, dst, mode, initial);
            case 18 -> pack18(in, src, out, dst, mode, initial);
            case 19 -> pack19(in, src, out, dst, mode, initial);
            case 20 -> pack20(in, src, out, dst, mode, initial);
            case 21 -> pack21(in, src, out, dst, mode, initial);
            case 22 -> pack22(in, src, out, dst, mode, initial);
            case 23 -> pack23(in, src, out, dst, mode, initial);
            case 24 -> pack24(in, src, out, dst, mode, initial);
            case 25 -> pack25(in, src, out, dst, mode, initial);
            case 26 -> pack26(in, src, out, dst, mode, initial);
            case 27 -> pack27(in, src, out, dst, mode, initial);
            case 28 -> pack28(in, src, out, dst, mode, initial);
            case 29 -> pack29(in, src, out, dst, mode, initial);
            case 30 -> pack30(in, src, out, dst, mode, initial);
            case 31 -> pack31(in, src, out, dst, mode, initial);
            case 32 -> pack32(in, src, out, dst, mode, initial);
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    static void pack1(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(1);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(1);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(1);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(1);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(1);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(1);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(1);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(1);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(1);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(1);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(1);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(1);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(1);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(1);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(1);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w0 = v0.or(v1.lanewise(LSHL, 1)).or(v2.lanewise(LSHL, 2).or(v3.lanewise(LSHL, 3)))
                .or(v4.lanewise(LSHL, 4).or(v5.lanewise(LSHL, 5)).or(v6.lanewise(LSHL, 6).or(v7.lanewise(LSHL, 7))))
                .or(v8.lanewise(LSHL, 8).or(v9.lanewise(LSHL, 9)).or(v10.lanewise(LSHL, 10).or(v11.lanewise(LSHL, 11)))
                    .or(v12.lanewise(LSHL, 12).or(v13.lanewise(LSHL, 13)).or(v14.lanewise(LSHL, 14).or(v15.lanewise(LSHL, 15)))));
            int tail = dst + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w0.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w0.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    static void pack2(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(3);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(3);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(3);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(3);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(3);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(3);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(3);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(3);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(3);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(3);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(3);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(3);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(3);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(3);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(3);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w0 = v0.or(v1.lanewise(LSHL, 2)).or(v2.lanewise(LSHL, 4).or(v3.lanewise(LSHL, 6)))
                .or(v4.lanewise(LSHL, 8).or(v5.lanewise(LSHL, 10)).or(v6.lanewise(LSHL, 12).or(v7.lanewise(LSHL, 14))))
                .or(v8.lanewise(LSHL, 16).or(v9.lanewise(LSHL, 18)).or(v10.lanewise(LSHL, 20).or(v11.lanewise(LSHL, 22)))
                    .or(v12.lanewise(LSHL, 24).or(v13.lanewise(LSHL, 26)).or(v14.lanewise(LSHL, 28).or(v15.lanewise(LSHL, 30)))));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
        }
    }

    static void pack3(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(7);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(7);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(7);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(7);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(7);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(7);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(7);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(7);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(7);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(7);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(7);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 3)).or(v2.lanewise(LSHL, 6).or(v3.lanewise(LSHL, 9).or(v4.lanewise(LSHL, 12))))
                .or(v5.lanewise(LSHL, 15).or(v6.lanewise(LSHL, 18).or(v7.lanewise(LSHL, 21)))
                    .or(v8.lanewise(LSHL, 24).or(v9.lanewise(LSHL, 27).or(v10.lanewise(LSHL, 30)))));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(7);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(7);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(7);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(7);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w1 = v10.lanewise(LSHR, 2).or(v11.lanewise(LSHL, 1).or(v12.lanewise(LSHL, 4)))
                .or(v13.lanewise(LSHL, 7).or(v14.lanewise(LSHL, 10).or(v15.lanewise(LSHL, 13))));
            int tail = dst + 64 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w1.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w1.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack4(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(15);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(15);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(15);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(15);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(15);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(15);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(15);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1));
            IntVector w0 = v0.or(v1.lanewise(LSHL, 4)).or(v2.lanewise(LSHL, 8).or(v3.lanewise(LSHL, 12)))
                .or(v4.lanewise(LSHL, 16).or(v5.lanewise(LSHL, 20)).or(v6.lanewise(LSHL, 24).or(v7.lanewise(LSHL, 28))));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(15);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(15);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(15);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(15);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(15);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(15);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(15);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w1 = v8.or(v9.lanewise(LSHL, 4)).or(v10.lanewise(LSHL, 8).or(v11.lanewise(LSHL, 12)))
                .or(v12.lanewise(LSHL, 16).or(v13.lanewise(LSHL, 20)).or(v14.lanewise(LSHL, 24).or(v15.lanewise(LSHL, 28))));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
        }
    }

    static void pack5(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(31);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(31);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(31);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(31);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(31);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(31);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(31);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 5).or(v2.lanewise(LSHL, 10)))
                .or(v3.lanewise(LSHL, 15).or(v4.lanewise(LSHL, 20)).or(v5.lanewise(LSHL, 25).or(v6.lanewise(LSHL, 30))));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(31);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(31);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(31);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(31);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(31);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(31);
            IntVector w1 = v6.lanewise(LSHR, 2).or(v7.lanewise(LSHL, 3).or(v8.lanewise(LSHL, 8)))
                .or(v9.lanewise(LSHL, 13).or(v10.lanewise(LSHL, 18)).or(v11.lanewise(LSHL, 23).or(v12.lanewise(LSHL, 28))));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(31);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(31);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w2 = v12.lanewise(LSHR, 4).or(v13.lanewise(LSHL, 1)).or(v14.lanewise(LSHL, 6).or(v15.lanewise(LSHL, 11)));
            int tail = dst + 128 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w2.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w2.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    static void pack6(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(63);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(63);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(63);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(63);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(63);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(63);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 6).or(v2.lanewise(LSHL, 12)))
                .or(v3.lanewise(LSHL, 18).or(v4.lanewise(LSHL, 24).or(v5.lanewise(LSHL, 30))));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(63);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(63);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(63);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(63);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(63);
            IntVector w1 = v5.lanewise(LSHR, 2).or(v6.lanewise(LSHL, 4).or(v7.lanewise(LSHL, 10)))
                .or(v8.lanewise(LSHL, 16).or(v9.lanewise(LSHL, 22).or(v10.lanewise(LSHL, 28))));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(63);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(63);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(63);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(63);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w2 = v10.lanewise(LSHR, 4).or(v11.lanewise(LSHL, 2).or(v12.lanewise(LSHL, 8)))
                .or(v13.lanewise(LSHL, 14).or(v14.lanewise(LSHL, 20).or(v15.lanewise(LSHL, 26))));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
        }
    }

    static void pack7(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(127);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(127);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(127);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(127);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(127);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 7)).or(v2.lanewise(LSHL, 14).or(v3.lanewise(LSHL, 21).or(v4.lanewise(LSHL, 28))));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(127);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(127);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(127);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(127);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(127);
            IntVector w1 = v4.lanewise(LSHR, 4).or(v5.lanewise(LSHL, 3).or(v6.lanewise(LSHL, 10)))
                .or(v7.lanewise(LSHL, 17).or(v8.lanewise(LSHL, 24).or(v9.lanewise(LSHL, 31))));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(127);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(127);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(127);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(127);
            IntVector w2 = v9.lanewise(LSHR, 1).or(v10.lanewise(LSHL, 6))
                .or(v11.lanewise(LSHL, 13).or(v12.lanewise(LSHL, 20).or(v13.lanewise(LSHL, 27))));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(127);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w3 = v13.lanewise(LSHR, 5).or(v14.lanewise(LSHL, 2).or(v15.lanewise(LSHL, 9)));
            int tail = dst + 192 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w3.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w3.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack8(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(255);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(255);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(255);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1));
            IntVector w0 = v0.or(v1.lanewise(LSHL, 8)).or(v2.lanewise(LSHL, 16).or(v3.lanewise(LSHL, 24)));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(255);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(255);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(255);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1));
            IntVector w1 = v4.or(v5.lanewise(LSHL, 8)).or(v6.lanewise(LSHL, 16).or(v7.lanewise(LSHL, 24)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(255);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(255);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(255);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1));
            IntVector w2 = v8.or(v9.lanewise(LSHL, 8)).or(v10.lanewise(LSHL, 16).or(v11.lanewise(LSHL, 24)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(255);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(255);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(255);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w3 = v12.or(v13.lanewise(LSHL, 8)).or(v14.lanewise(LSHL, 16).or(v15.lanewise(LSHL, 24)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
        }
    }

    static void pack9(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(511);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(511);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(511);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(511);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 9)).or(v2.lanewise(LSHL, 18).or(v3.lanewise(LSHL, 27)));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(511);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(511);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(511);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(511);
            IntVector w1 = v3.lanewise(LSHR, 5).or(v4.lanewise(LSHL, 4))
                .or(v5.lanewise(LSHL, 13).or(v6.lanewise(LSHL, 22).or(v7.lanewise(LSHL, 31))));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(511);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(511);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(511);
            IntVector w2 = v7.lanewise(LSHR, 1).or(v8.lanewise(LSHL, 8)).or(v9.lanewise(LSHL, 17).or(v10.lanewise(LSHL, 26)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(511);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(511);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(511);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(511);
            IntVector w3 = v10.lanewise(LSHR, 6).or(v11.lanewise(LSHL, 3))
                .or(v12.lanewise(LSHL, 12).or(v13.lanewise(LSHL, 21).or(v14.lanewise(LSHL, 30))));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w4 = v14.lanewise(LSHR, 2).or(v15.lanewise(LSHL, 7));
            int tail = dst + 256 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w4.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w4.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    static void pack10(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(1023);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(1023);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(1023);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(1023);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 10)).or(v2.lanewise(LSHL, 20).or(v3.lanewise(LSHL, 30)));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(1023);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(1023);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(1023);
            IntVector w1 = v3.lanewise(LSHR, 2).or(v4.lanewise(LSHL, 8)).or(v5.lanewise(LSHL, 18).or(v6.lanewise(LSHL, 28)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(1023);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(1023);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(1023);
            IntVector w2 = v6.lanewise(LSHR, 4).or(v7.lanewise(LSHL, 6)).or(v8.lanewise(LSHL, 16).or(v9.lanewise(LSHL, 26)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(1023);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(1023);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(1023);
            IntVector w3 = v9.lanewise(LSHR, 6).or(v10.lanewise(LSHL, 4)).or(v11.lanewise(LSHL, 14).or(v12.lanewise(LSHL, 24)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(1023);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(1023);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w4 = v12.lanewise(LSHR, 8).or(v13.lanewise(LSHL, 2)).or(v14.lanewise(LSHL, 12).or(v15.lanewise(LSHL, 22)));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
        }
    }

    private static void pack11(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(2047);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(2047);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(2047);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 11).or(v2.lanewise(LSHL, 22)));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(2047);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(2047);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(2047);
            IntVector w1 = v2.lanewise(LSHR, 10).or(v3.lanewise(LSHL, 1)).or(v4.lanewise(LSHL, 12).or(v5.lanewise(LSHL, 23)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(2047);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(2047);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(2047);
            IntVector w2 = v5.lanewise(LSHR, 9).or(v6.lanewise(LSHL, 2)).or(v7.lanewise(LSHL, 13).or(v8.lanewise(LSHL, 24)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(2047);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(2047);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(2047);
            IntVector w3 = v8.lanewise(LSHR, 8).or(v9.lanewise(LSHL, 3)).or(v10.lanewise(LSHL, 14).or(v11.lanewise(LSHL, 25)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(2047);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(2047);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(2047);
            IntVector w4 = v11.lanewise(LSHR, 7).or(v12.lanewise(LSHL, 4)).or(v13.lanewise(LSHL, 15).or(v14.lanewise(LSHL, 26)));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w5 = v14.lanewise(LSHR, 6).or(v15.lanewise(LSHL, 5));
            int tail = dst + 320 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w5.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w5.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack12(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(4095);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(4095);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(4095);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 12).or(v2.lanewise(LSHL, 24)));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(4095);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(4095);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(4095);
            IntVector w1 = v2.lanewise(LSHR, 8).or(v3.lanewise(LSHL, 4)).or(v4.lanewise(LSHL, 16).or(v5.lanewise(LSHL, 28)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(4095);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1));
            IntVector w2 = v5.lanewise(LSHR, 4).or(v6.lanewise(LSHL, 8).or(v7.lanewise(LSHL, 20)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(4095);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(4095);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(4095);
            IntVector w3 = v8.or(v9.lanewise(LSHL, 12).or(v10.lanewise(LSHL, 24)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(4095);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(4095);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(4095);
            IntVector w4 = v10.lanewise(LSHR, 8).or(v11.lanewise(LSHL, 4)).or(v12.lanewise(LSHL, 16).or(v13.lanewise(LSHL, 28)));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(4095);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w5 = v13.lanewise(LSHR, 4).or(v14.lanewise(LSHL, 8).or(v15.lanewise(LSHL, 20)));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
        }
    }

    private static void pack13(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(8191);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(8191);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(8191);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 13).or(v2.lanewise(LSHL, 26)));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(8191);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(8191);
            IntVector w1 = v2.lanewise(LSHR, 6).or(v3.lanewise(LSHL, 7).or(v4.lanewise(LSHL, 20)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(8191);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(8191);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(8191);
            IntVector w2 = v4.lanewise(LSHR, 12).or(v5.lanewise(LSHL, 1)).or(v6.lanewise(LSHL, 14).or(v7.lanewise(LSHL, 27)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(8191);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(8191);
            IntVector w3 = v7.lanewise(LSHR, 5).or(v8.lanewise(LSHL, 8).or(v9.lanewise(LSHL, 21)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(8191);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(8191);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(8191);
            IntVector w4 = v9.lanewise(LSHR, 11).or(v10.lanewise(LSHL, 2)).or(v11.lanewise(LSHL, 15).or(v12.lanewise(LSHL, 28)));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(8191);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(8191);
            IntVector w5 = v12.lanewise(LSHR, 4).or(v13.lanewise(LSHL, 9).or(v14.lanewise(LSHL, 22)));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w6 = v14.lanewise(LSHR, 10).or(v15.lanewise(LSHL, 3));
            int tail = dst + 384 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w6.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w6.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack14(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(16383);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(16383);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(16383);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 14).or(v2.lanewise(LSHL, 28)));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(16383);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(16383);
            IntVector w1 = v2.lanewise(LSHR, 4).or(v3.lanewise(LSHL, 10).or(v4.lanewise(LSHL, 24)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(16383);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(16383);
            IntVector w2 = v4.lanewise(LSHR, 8).or(v5.lanewise(LSHL, 6).or(v6.lanewise(LSHL, 20)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(16383);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(16383);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(16383);
            IntVector w3 = v6.lanewise(LSHR, 12).or(v7.lanewise(LSHL, 2)).or(v8.lanewise(LSHL, 16).or(v9.lanewise(LSHL, 30)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(16383);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(16383);
            IntVector w4 = v9.lanewise(LSHR, 2).or(v10.lanewise(LSHL, 12).or(v11.lanewise(LSHL, 26)));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(16383);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(16383);
            IntVector w5 = v11.lanewise(LSHR, 6).or(v12.lanewise(LSHL, 8).or(v13.lanewise(LSHL, 22)));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(16383);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w6 = v13.lanewise(LSHR, 10).or(v14.lanewise(LSHL, 4).or(v15.lanewise(LSHL, 18)));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
        }
    }

    private static void pack15(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(32767);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(32767);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(32767);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 15).or(v2.lanewise(LSHL, 30)));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(32767);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(32767);
            IntVector w1 = v2.lanewise(LSHR, 2).or(v3.lanewise(LSHL, 13).or(v4.lanewise(LSHL, 28)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(32767);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(32767);
            IntVector w2 = v4.lanewise(LSHR, 4).or(v5.lanewise(LSHL, 11).or(v6.lanewise(LSHL, 26)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(32767);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(32767);
            IntVector w3 = v6.lanewise(LSHR, 6).or(v7.lanewise(LSHL, 9).or(v8.lanewise(LSHL, 24)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(32767);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(32767);
            IntVector w4 = v8.lanewise(LSHR, 8).or(v9.lanewise(LSHL, 7).or(v10.lanewise(LSHL, 22)));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(32767);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(32767);
            IntVector w5 = v10.lanewise(LSHR, 10).or(v11.lanewise(LSHL, 5).or(v12.lanewise(LSHL, 20)));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(32767);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(32767);
            IntVector w6 = v12.lanewise(LSHR, 12).or(v13.lanewise(LSHL, 3).or(v14.lanewise(LSHL, 18)));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w7 = v14.lanewise(LSHR, 14).or(v15.lanewise(LSHL, 1));
            int tail = dst + 448 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w7.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w7.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    static void pack16(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(65535);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1));
            IntVector w0 = v0.or(v1.lanewise(LSHL, 16));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(65535);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1));
            IntVector w1 = v2.or(v3.lanewise(LSHL, 16));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(65535);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1));
            IntVector w2 = v4.or(v5.lanewise(LSHL, 16));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(65535);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1));
            IntVector w3 = v6.or(v7.lanewise(LSHL, 16));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(65535);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1));
            IntVector w4 = v8.or(v9.lanewise(LSHL, 16));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(65535);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1));
            IntVector w5 = v10.or(v11.lanewise(LSHL, 16));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(65535);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1));
            IntVector w6 = v12.or(v13.lanewise(LSHL, 16));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(65535);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w7 = v14.or(v15.lanewise(LSHL, 16));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
        }
    }

    private static void pack17(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(131071);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(131071);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 17));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(131071);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(131071);
            IntVector w1 = v1.lanewise(LSHR, 15).or(v2.lanewise(LSHL, 2).or(v3.lanewise(LSHL, 19)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(131071);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(131071);
            IntVector w2 = v3.lanewise(LSHR, 13).or(v4.lanewise(LSHL, 4).or(v5.lanewise(LSHL, 21)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(131071);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(131071);
            IntVector w3 = v5.lanewise(LSHR, 11).or(v6.lanewise(LSHL, 6).or(v7.lanewise(LSHL, 23)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(131071);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(131071);
            IntVector w4 = v7.lanewise(LSHR, 9).or(v8.lanewise(LSHL, 8).or(v9.lanewise(LSHL, 25)));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(131071);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(131071);
            IntVector w5 = v9.lanewise(LSHR, 7).or(v10.lanewise(LSHL, 10).or(v11.lanewise(LSHL, 27)));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(131071);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(131071);
            IntVector w6 = v11.lanewise(LSHR, 5).or(v12.lanewise(LSHL, 12).or(v13.lanewise(LSHL, 29)));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(131071);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w7 = v13.lanewise(LSHR, 3).or(v14.lanewise(LSHL, 14).or(v15.lanewise(LSHL, 31)));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector w8 = v15.lanewise(LSHR, 1);
            int tail = dst + 512 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w8.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w8.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack18(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(262143);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(262143);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 18));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(262143);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(262143);
            IntVector w1 = v1.lanewise(LSHR, 14).or(v2.lanewise(LSHL, 4).or(v3.lanewise(LSHL, 22)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(262143);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(262143);
            IntVector w2 = v3.lanewise(LSHR, 10).or(v4.lanewise(LSHL, 8).or(v5.lanewise(LSHL, 26)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(262143);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(262143);
            IntVector w3 = v5.lanewise(LSHR, 6).or(v6.lanewise(LSHL, 12).or(v7.lanewise(LSHL, 30)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(262143);
            IntVector w4 = v7.lanewise(LSHR, 2).or(v8.lanewise(LSHL, 16));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(262143);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(262143);
            IntVector w5 = v8.lanewise(LSHR, 16).or(v9.lanewise(LSHL, 2).or(v10.lanewise(LSHL, 20)));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(262143);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(262143);
            IntVector w6 = v10.lanewise(LSHR, 12).or(v11.lanewise(LSHL, 6).or(v12.lanewise(LSHL, 24)));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(262143);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(262143);
            IntVector w7 = v12.lanewise(LSHR, 8).or(v13.lanewise(LSHL, 10).or(v14.lanewise(LSHL, 28)));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w8 = v14.lanewise(LSHR, 4).or(v15.lanewise(LSHL, 14));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
        }
    }

    private static void pack19(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(524287);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(524287);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 19));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(524287);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(524287);
            IntVector w1 = v1.lanewise(LSHR, 13).or(v2.lanewise(LSHL, 6).or(v3.lanewise(LSHL, 25)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(524287);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(524287);
            IntVector w2 = v3.lanewise(LSHR, 7).or(v4.lanewise(LSHL, 12).or(v5.lanewise(LSHL, 31)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(524287);
            IntVector w3 = v5.lanewise(LSHR, 1).or(v6.lanewise(LSHL, 18));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(524287);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(524287);
            IntVector w4 = v6.lanewise(LSHR, 14).or(v7.lanewise(LSHL, 5).or(v8.lanewise(LSHL, 24)));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(524287);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(524287);
            IntVector w5 = v8.lanewise(LSHR, 8).or(v9.lanewise(LSHL, 11).or(v10.lanewise(LSHL, 30)));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(524287);
            IntVector w6 = v10.lanewise(LSHR, 2).or(v11.lanewise(LSHL, 17));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(524287);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(524287);
            IntVector w7 = v11.lanewise(LSHR, 15).or(v12.lanewise(LSHL, 4).or(v13.lanewise(LSHL, 23)));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(524287);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w8 = v13.lanewise(LSHR, 9).or(v14.lanewise(LSHL, 10).or(v15.lanewise(LSHL, 29)));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector w9 = v15.lanewise(LSHR, 3);
            int tail = dst + 576 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w9.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w9.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack20(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(1048575);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(1048575);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 20));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(1048575);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(1048575);
            IntVector w1 = v1.lanewise(LSHR, 12).or(v2.lanewise(LSHL, 8).or(v3.lanewise(LSHL, 28)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(1048575);
            IntVector w2 = v3.lanewise(LSHR, 4).or(v4.lanewise(LSHL, 16));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(1048575);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(1048575);
            IntVector w3 = v4.lanewise(LSHR, 16).or(v5.lanewise(LSHL, 4).or(v6.lanewise(LSHL, 24)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1));
            IntVector w4 = v6.lanewise(LSHR, 8).or(v7.lanewise(LSHL, 12));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(1048575);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(1048575);
            IntVector w5 = v8.or(v9.lanewise(LSHL, 20));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(1048575);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(1048575);
            IntVector w6 = v9.lanewise(LSHR, 12).or(v10.lanewise(LSHL, 8).or(v11.lanewise(LSHL, 28)));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(1048575);
            IntVector w7 = v11.lanewise(LSHR, 4).or(v12.lanewise(LSHL, 16));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(1048575);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(1048575);
            IntVector w8 = v12.lanewise(LSHR, 16).or(v13.lanewise(LSHL, 4).or(v14.lanewise(LSHL, 24)));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w9 = v14.lanewise(LSHR, 8).or(v15.lanewise(LSHL, 12));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
        }
    }

    private static void pack21(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(2097151);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(2097151);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 21));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(2097151);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(2097151);
            IntVector w1 = v1.lanewise(LSHR, 11).or(v2.lanewise(LSHL, 10).or(v3.lanewise(LSHL, 31)));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(2097151);
            IntVector w2 = v3.lanewise(LSHR, 1).or(v4.lanewise(LSHL, 20));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(2097151);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(2097151);
            IntVector w3 = v4.lanewise(LSHR, 12).or(v5.lanewise(LSHL, 9).or(v6.lanewise(LSHL, 30)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(2097151);
            IntVector w4 = v6.lanewise(LSHR, 2).or(v7.lanewise(LSHL, 19));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(2097151);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(2097151);
            IntVector w5 = v7.lanewise(LSHR, 13).or(v8.lanewise(LSHL, 8).or(v9.lanewise(LSHL, 29)));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(2097151);
            IntVector w6 = v9.lanewise(LSHR, 3).or(v10.lanewise(LSHL, 18));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(2097151);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(2097151);
            IntVector w7 = v10.lanewise(LSHR, 14).or(v11.lanewise(LSHL, 7).or(v12.lanewise(LSHL, 28)));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(2097151);
            IntVector w8 = v12.lanewise(LSHR, 4).or(v13.lanewise(LSHL, 17));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(2097151);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w9 = v13.lanewise(LSHR, 15).or(v14.lanewise(LSHL, 6).or(v15.lanewise(LSHL, 27)));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector w10 = v15.lanewise(LSHR, 5);
            int tail = dst + 640 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w10.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w10.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack22(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(4194303);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(4194303);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 22));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(4194303);
            IntVector w1 = v1.lanewise(LSHR, 10).or(v2.lanewise(LSHL, 12));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(4194303);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(4194303);
            IntVector w2 = v2.lanewise(LSHR, 20).or(v3.lanewise(LSHL, 2).or(v4.lanewise(LSHL, 24)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(4194303);
            IntVector w3 = v4.lanewise(LSHR, 8).or(v5.lanewise(LSHL, 14));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(4194303);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(4194303);
            IntVector w4 = v5.lanewise(LSHR, 18).or(v6.lanewise(LSHL, 4).or(v7.lanewise(LSHL, 26)));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(4194303);
            IntVector w5 = v7.lanewise(LSHR, 6).or(v8.lanewise(LSHL, 16));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(4194303);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(4194303);
            IntVector w6 = v8.lanewise(LSHR, 16).or(v9.lanewise(LSHL, 6).or(v10.lanewise(LSHL, 28)));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(4194303);
            IntVector w7 = v10.lanewise(LSHR, 4).or(v11.lanewise(LSHL, 18));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(4194303);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(4194303);
            IntVector w8 = v11.lanewise(LSHR, 14).or(v12.lanewise(LSHL, 8).or(v13.lanewise(LSHL, 30)));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(4194303);
            IntVector w9 = v13.lanewise(LSHR, 2).or(v14.lanewise(LSHL, 20));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w10 = v14.lanewise(LSHR, 12).or(v15.lanewise(LSHL, 10));
            w10.reinterpretAsBytes().intoArray(out, op + 640);
        }
    }

    private static void pack23(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(8388607);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(8388607);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 23));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(8388607);
            IntVector w1 = v1.lanewise(LSHR, 9).or(v2.lanewise(LSHL, 14));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(8388607);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(8388607);
            IntVector w2 = v2.lanewise(LSHR, 18).or(v3.lanewise(LSHL, 5).or(v4.lanewise(LSHL, 28)));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(8388607);
            IntVector w3 = v4.lanewise(LSHR, 4).or(v5.lanewise(LSHL, 19));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(8388607);
            IntVector w4 = v5.lanewise(LSHR, 13).or(v6.lanewise(LSHL, 10));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(8388607);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(8388607);
            IntVector w5 = v6.lanewise(LSHR, 22).or(v7.lanewise(LSHL, 1).or(v8.lanewise(LSHL, 24)));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(8388607);
            IntVector w6 = v8.lanewise(LSHR, 8).or(v9.lanewise(LSHL, 15));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(8388607);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(8388607);
            IntVector w7 = v9.lanewise(LSHR, 17).or(v10.lanewise(LSHL, 6).or(v11.lanewise(LSHL, 29)));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(8388607);
            IntVector w8 = v11.lanewise(LSHR, 3).or(v12.lanewise(LSHL, 20));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(8388607);
            IntVector w9 = v12.lanewise(LSHR, 12).or(v13.lanewise(LSHL, 11));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(8388607);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w10 = v13.lanewise(LSHR, 21).or(v14.lanewise(LSHL, 2).or(v15.lanewise(LSHL, 25)));
            w10.reinterpretAsBytes().intoArray(out, op + 640);
            IntVector w11 = v15.lanewise(LSHR, 7);
            int tail = dst + 704 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w11.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w11.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack24(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(16777215);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(16777215);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 24));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(16777215);
            IntVector w1 = v1.lanewise(LSHR, 8).or(v2.lanewise(LSHL, 16));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1));
            IntVector w2 = v2.lanewise(LSHR, 16).or(v3.lanewise(LSHL, 8));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(16777215);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(16777215);
            IntVector w3 = v4.or(v5.lanewise(LSHL, 24));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(16777215);
            IntVector w4 = v5.lanewise(LSHR, 8).or(v6.lanewise(LSHL, 16));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1));
            IntVector w5 = v6.lanewise(LSHR, 16).or(v7.lanewise(LSHL, 8));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(16777215);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(16777215);
            IntVector w6 = v8.or(v9.lanewise(LSHL, 24));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(16777215);
            IntVector w7 = v9.lanewise(LSHR, 8).or(v10.lanewise(LSHL, 16));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1));
            IntVector w8 = v10.lanewise(LSHR, 16).or(v11.lanewise(LSHL, 8));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(16777215);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(16777215);
            IntVector w9 = v12.or(v13.lanewise(LSHL, 24));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(16777215);
            IntVector w10 = v13.lanewise(LSHR, 8).or(v14.lanewise(LSHL, 16));
            w10.reinterpretAsBytes().intoArray(out, op + 640);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w11 = v14.lanewise(LSHR, 16).or(v15.lanewise(LSHL, 8));
            w11.reinterpretAsBytes().intoArray(out, op + 704);
        }
    }

    private static void pack25(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(33554431);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(33554431);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 25));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(33554431);
            IntVector w1 = v1.lanewise(LSHR, 7).or(v2.lanewise(LSHL, 18));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(33554431);
            IntVector w2 = v2.lanewise(LSHR, 14).or(v3.lanewise(LSHL, 11));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(33554431);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(33554431);
            IntVector w3 = v3.lanewise(LSHR, 21).or(v4.lanewise(LSHL, 4).or(v5.lanewise(LSHL, 29)));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(33554431);
            IntVector w4 = v5.lanewise(LSHR, 3).or(v6.lanewise(LSHL, 22));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(33554431);
            IntVector w5 = v6.lanewise(LSHR, 10).or(v7.lanewise(LSHL, 15));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(33554431);
            IntVector w6 = v7.lanewise(LSHR, 17).or(v8.lanewise(LSHL, 8));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(33554431);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(33554431);
            IntVector w7 = v8.lanewise(LSHR, 24).or(v9.lanewise(LSHL, 1).or(v10.lanewise(LSHL, 26)));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(33554431);
            IntVector w8 = v10.lanewise(LSHR, 6).or(v11.lanewise(LSHL, 19));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(33554431);
            IntVector w9 = v11.lanewise(LSHR, 13).or(v12.lanewise(LSHL, 12));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(33554431);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(33554431);
            IntVector w10 = v12.lanewise(LSHR, 20).or(v13.lanewise(LSHL, 5).or(v14.lanewise(LSHL, 30)));
            w10.reinterpretAsBytes().intoArray(out, op + 640);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w11 = v14.lanewise(LSHR, 2).or(v15.lanewise(LSHL, 23));
            w11.reinterpretAsBytes().intoArray(out, op + 704);
            IntVector w12 = v15.lanewise(LSHR, 9);
            int tail = dst + 768 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w12.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w12.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack26(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(67108863);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(67108863);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 26));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(67108863);
            IntVector w1 = v1.lanewise(LSHR, 6).or(v2.lanewise(LSHL, 20));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(67108863);
            IntVector w2 = v2.lanewise(LSHR, 12).or(v3.lanewise(LSHL, 14));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(67108863);
            IntVector w3 = v3.lanewise(LSHR, 18).or(v4.lanewise(LSHL, 8));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(67108863);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(67108863);
            IntVector w4 = v4.lanewise(LSHR, 24).or(v5.lanewise(LSHL, 2).or(v6.lanewise(LSHL, 28)));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(67108863);
            IntVector w5 = v6.lanewise(LSHR, 4).or(v7.lanewise(LSHL, 22));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(67108863);
            IntVector w6 = v7.lanewise(LSHR, 10).or(v8.lanewise(LSHL, 16));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
        }
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(67108863);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(67108863);
            IntVector w7 = v8.lanewise(LSHR, 16).or(v9.lanewise(LSHL, 10));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(67108863);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(67108863);
            IntVector w8 = v9.lanewise(LSHR, 22).or(v10.lanewise(LSHL, 4).or(v11.lanewise(LSHL, 30)));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(67108863);
            IntVector w9 = v11.lanewise(LSHR, 2).or(v12.lanewise(LSHL, 24));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(67108863);
            IntVector w10 = v12.lanewise(LSHR, 8).or(v13.lanewise(LSHL, 18));
            w10.reinterpretAsBytes().intoArray(out, op + 640);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(67108863);
            IntVector w11 = v13.lanewise(LSHR, 14).or(v14.lanewise(LSHL, 12));
            w11.reinterpretAsBytes().intoArray(out, op + 704);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w12 = v14.lanewise(LSHR, 20).or(v15.lanewise(LSHL, 6));
            w12.reinterpretAsBytes().intoArray(out, op + 768);
        }
    }

    private static void pack27(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(134217727);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(134217727);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 27));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(134217727);
            IntVector w1 = v1.lanewise(LSHR, 5).or(v2.lanewise(LSHL, 22));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(134217727);
            IntVector w2 = v2.lanewise(LSHR, 10).or(v3.lanewise(LSHL, 17));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(134217727);
            IntVector w3 = v3.lanewise(LSHR, 15).or(v4.lanewise(LSHL, 12));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(134217727);
            IntVector w4 = v4.lanewise(LSHR, 20).or(v5.lanewise(LSHL, 7));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(134217727);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(134217727);
            IntVector w5 = v5.lanewise(LSHR, 25).or(v6.lanewise(LSHL, 2).or(v7.lanewise(LSHL, 29)));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(134217727);
            IntVector w6 = v7.lanewise(LSHR, 3).or(v8.lanewise(LSHL, 24));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(134217727);
            IntVector w7 = v8.lanewise(LSHR, 8).or(v9.lanewise(LSHL, 19));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(134217727);
            IntVector w8 = v9.lanewise(LSHR, 13).or(v10.lanewise(LSHL, 14));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(134217727);
            IntVector w9 = v10.lanewise(LSHR, 18).or(v11.lanewise(LSHL, 9));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(134217727);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(134217727);
            IntVector w10 = v11.lanewise(LSHR, 23).or(v12.lanewise(LSHL, 4).or(v13.lanewise(LSHL, 31)));
            w10.reinterpretAsBytes().intoArray(out, op + 640);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(134217727);
            IntVector w11 = v13.lanewise(LSHR, 1).or(v14.lanewise(LSHL, 26));
            w11.reinterpretAsBytes().intoArray(out, op + 704);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w12 = v14.lanewise(LSHR, 6).or(v15.lanewise(LSHL, 21));
            w12.reinterpretAsBytes().intoArray(out, op + 768);
            IntVector w13 = v15.lanewise(LSHR, 11);
            int tail = dst + 832 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w13.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w13.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack28(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(268435455);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(268435455);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 28));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(268435455);
            IntVector w1 = v1.lanewise(LSHR, 4).or(v2.lanewise(LSHL, 24));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(268435455);
            IntVector w2 = v2.lanewise(LSHR, 8).or(v3.lanewise(LSHL, 20));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(268435455);
            IntVector w3 = v3.lanewise(LSHR, 12).or(v4.lanewise(LSHL, 16));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(268435455);
            IntVector w4 = v4.lanewise(LSHR, 16).or(v5.lanewise(LSHL, 12));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(268435455);
            IntVector w5 = v5.lanewise(LSHR, 20).or(v6.lanewise(LSHL, 8));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1));
            IntVector w6 = v6.lanewise(LSHR, 24).or(v7.lanewise(LSHL, 4));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(268435455);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(268435455);
            IntVector w7 = v8.or(v9.lanewise(LSHL, 28));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(268435455);
            IntVector w8 = v9.lanewise(LSHR, 4).or(v10.lanewise(LSHL, 24));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(268435455);
            IntVector w9 = v10.lanewise(LSHR, 8).or(v11.lanewise(LSHL, 20));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(268435455);
            IntVector w10 = v11.lanewise(LSHR, 12).or(v12.lanewise(LSHL, 16));
            w10.reinterpretAsBytes().intoArray(out, op + 640);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(268435455);
            IntVector w11 = v12.lanewise(LSHR, 16).or(v13.lanewise(LSHL, 12));
            w11.reinterpretAsBytes().intoArray(out, op + 704);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(268435455);
            IntVector w12 = v13.lanewise(LSHR, 20).or(v14.lanewise(LSHL, 8));
            w12.reinterpretAsBytes().intoArray(out, op + 768);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w13 = v14.lanewise(LSHR, 24).or(v15.lanewise(LSHL, 4));
            w13.reinterpretAsBytes().intoArray(out, op + 832);
        }
    }

    private static void pack29(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(536870911);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(536870911);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 29));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(536870911);
            IntVector w1 = v1.lanewise(LSHR, 3).or(v2.lanewise(LSHL, 26));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(536870911);
            IntVector w2 = v2.lanewise(LSHR, 6).or(v3.lanewise(LSHL, 23));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(536870911);
            IntVector w3 = v3.lanewise(LSHR, 9).or(v4.lanewise(LSHL, 20));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(536870911);
            IntVector w4 = v4.lanewise(LSHR, 12).or(v5.lanewise(LSHL, 17));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(536870911);
            IntVector w5 = v5.lanewise(LSHR, 15).or(v6.lanewise(LSHL, 14));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(536870911);
            IntVector w6 = v6.lanewise(LSHR, 18).or(v7.lanewise(LSHL, 11));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(536870911);
            IntVector w7 = v7.lanewise(LSHR, 21).or(v8.lanewise(LSHL, 8));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(536870911);
            IntVector w8 = v8.lanewise(LSHR, 24).or(v9.lanewise(LSHL, 5));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(536870911);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(536870911);
            IntVector w9 = v9.lanewise(LSHR, 27).or(v10.lanewise(LSHL, 2).or(v11.lanewise(LSHL, 31)));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(536870911);
            IntVector w10 = v11.lanewise(LSHR, 1).or(v12.lanewise(LSHL, 28));
            w10.reinterpretAsBytes().intoArray(out, op + 640);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(536870911);
            IntVector w11 = v12.lanewise(LSHR, 4).or(v13.lanewise(LSHL, 25));
            w11.reinterpretAsBytes().intoArray(out, op + 704);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(536870911);
            IntVector w12 = v13.lanewise(LSHR, 7).or(v14.lanewise(LSHL, 22));
            w12.reinterpretAsBytes().intoArray(out, op + 768);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w13 = v14.lanewise(LSHR, 10).or(v15.lanewise(LSHL, 19));
            w13.reinterpretAsBytes().intoArray(out, op + 832);
            IntVector w14 = v15.lanewise(LSHR, 13);
            int tail = dst + 896 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w14.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w14.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack30(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(1073741823);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(1073741823);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 30));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(1073741823);
            IntVector w1 = v1.lanewise(LSHR, 2).or(v2.lanewise(LSHL, 28));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(1073741823);
            IntVector w2 = v2.lanewise(LSHR, 4).or(v3.lanewise(LSHL, 26));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(1073741823);
            IntVector w3 = v3.lanewise(LSHR, 6).or(v4.lanewise(LSHL, 24));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(1073741823);
            IntVector w4 = v4.lanewise(LSHR, 8).or(v5.lanewise(LSHL, 22));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(1073741823);
            IntVector w5 = v5.lanewise(LSHR, 10).or(v6.lanewise(LSHL, 20));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(1073741823);
            IntVector w6 = v6.lanewise(LSHR, 12).or(v7.lanewise(LSHL, 18));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(1073741823);
            IntVector w7 = v7.lanewise(LSHR, 14).or(v8.lanewise(LSHL, 16));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
        }
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(1073741823);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(1073741823);
            IntVector w8 = v8.lanewise(LSHR, 16).or(v9.lanewise(LSHL, 14));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(1073741823);
            IntVector w9 = v9.lanewise(LSHR, 18).or(v10.lanewise(LSHL, 12));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(1073741823);
            IntVector w10 = v10.lanewise(LSHR, 20).or(v11.lanewise(LSHL, 10));
            w10.reinterpretAsBytes().intoArray(out, op + 640);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(1073741823);
            IntVector w11 = v11.lanewise(LSHR, 22).or(v12.lanewise(LSHL, 8));
            w11.reinterpretAsBytes().intoArray(out, op + 704);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(1073741823);
            IntVector w12 = v12.lanewise(LSHR, 24).or(v13.lanewise(LSHL, 6));
            w12.reinterpretAsBytes().intoArray(out, op + 768);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(1073741823);
            IntVector w13 = v13.lanewise(LSHR, 26).or(v14.lanewise(LSHL, 4));
            w13.reinterpretAsBytes().intoArray(out, op + 832);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w14 = v14.lanewise(LSHR, 28).or(v15.lanewise(LSHL, 2));
            w14.reinterpretAsBytes().intoArray(out, op + 896);
        }
    }

    private static void pack31(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1))
                .and(2147483647);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1)).and(2147483647);
            IntVector w0 = v0.or(v1.lanewise(LSHL, 31));
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1)).and(2147483647);
            IntVector w1 = v1.lanewise(LSHR, 1).or(v2.lanewise(LSHL, 30));
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1)).and(2147483647);
            IntVector w2 = v2.lanewise(LSHR, 2).or(v3.lanewise(LSHL, 29));
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1)).and(2147483647);
            IntVector w3 = v3.lanewise(LSHR, 3).or(v4.lanewise(LSHL, 28));
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1)).and(2147483647);
            IntVector w4 = v4.lanewise(LSHR, 4).or(v5.lanewise(LSHL, 27));
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1)).and(2147483647);
            IntVector w5 = v5.lanewise(LSHR, 5).or(v6.lanewise(LSHL, 26));
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1)).and(2147483647);
            IntVector w6 = v6.lanewise(LSHR, 6).or(v7.lanewise(LSHL, 25));
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(2147483647);
            IntVector w7 = v7.lanewise(LSHR, 7).or(v8.lanewise(LSHL, 24));
            w7.reinterpretAsBytes().intoArray(out, op + 448);
        }
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1)).and(2147483647);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1)).and(2147483647);
            IntVector w8 = v8.lanewise(LSHR, 8).or(v9.lanewise(LSHL, 23));
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1)).and(2147483647);
            IntVector w9 = v9.lanewise(LSHR, 9).or(v10.lanewise(LSHL, 22));
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1)).and(2147483647);
            IntVector w10 = v10.lanewise(LSHR, 10).or(v11.lanewise(LSHL, 21));
            w10.reinterpretAsBytes().intoArray(out, op + 640);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1)).and(2147483647);
            IntVector w11 = v11.lanewise(LSHR, 11).or(v12.lanewise(LSHL, 20));
            w11.reinterpretAsBytes().intoArray(out, op + 704);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1)).and(2147483647);
            IntVector w12 = v12.lanewise(LSHR, 12).or(v13.lanewise(LSHL, 19));
            w12.reinterpretAsBytes().intoArray(out, op + 768);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1)).and(2147483647);
            IntVector w13 = v13.lanewise(LSHR, 13).or(v14.lanewise(LSHL, 18));
            w13.reinterpretAsBytes().intoArray(out, op + 832);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w14 = v14.lanewise(LSHR, 14).or(v15.lanewise(LSHL, 17));
            w14.reinterpretAsBytes().intoArray(out, op + 896);
            IntVector w15 = v15.lanewise(LSHR, 15);
            int tail = dst + 960 + 2 * lane;
            if (LANES == 4) {
                ByteVector bytes = w15.reinterpretAsBytes().rearrange(COMPACT_SHORTS);
                LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));
            } else {
                ((ShortVector) w15.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);
            }
        }
    }

    private static void pack32(int[] in, int src, byte[] out, int dst, int mode, int initial) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + lane;
            int op = dst + 4 * lane;
            IntVector x0 = IntVector.fromArray(S, in, ip + 0);
            IntVector v0 = (mode == PLAIN
                ? x0
                : x0.sub(lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial) : IntVector.fromArray(S, in, ip - 1)).sub(mode - 1));
            IntVector w0 = v0;
            w0.reinterpretAsBytes().intoArray(out, op + 0);
            IntVector x1 = IntVector.fromArray(S, in, ip + 16);
            IntVector v1 = (mode == PLAIN ? x1 : x1.sub(IntVector.fromArray(S, in, ip + 15)).sub(mode - 1));
            IntVector w1 = v1;
            w1.reinterpretAsBytes().intoArray(out, op + 64);
            IntVector x2 = IntVector.fromArray(S, in, ip + 32);
            IntVector v2 = (mode == PLAIN ? x2 : x2.sub(IntVector.fromArray(S, in, ip + 31)).sub(mode - 1));
            IntVector w2 = v2;
            w2.reinterpretAsBytes().intoArray(out, op + 128);
            IntVector x3 = IntVector.fromArray(S, in, ip + 48);
            IntVector v3 = (mode == PLAIN ? x3 : x3.sub(IntVector.fromArray(S, in, ip + 47)).sub(mode - 1));
            IntVector w3 = v3;
            w3.reinterpretAsBytes().intoArray(out, op + 192);
            IntVector x4 = IntVector.fromArray(S, in, ip + 64);
            IntVector v4 = (mode == PLAIN ? x4 : x4.sub(IntVector.fromArray(S, in, ip + 63)).sub(mode - 1));
            IntVector w4 = v4;
            w4.reinterpretAsBytes().intoArray(out, op + 256);
            IntVector x5 = IntVector.fromArray(S, in, ip + 80);
            IntVector v5 = (mode == PLAIN ? x5 : x5.sub(IntVector.fromArray(S, in, ip + 79)).sub(mode - 1));
            IntVector w5 = v5;
            w5.reinterpretAsBytes().intoArray(out, op + 320);
            IntVector x6 = IntVector.fromArray(S, in, ip + 96);
            IntVector v6 = (mode == PLAIN ? x6 : x6.sub(IntVector.fromArray(S, in, ip + 95)).sub(mode - 1));
            IntVector w6 = v6;
            w6.reinterpretAsBytes().intoArray(out, op + 384);
            IntVector x7 = IntVector.fromArray(S, in, ip + 112);
            IntVector v7 = (mode == PLAIN ? x7 : x7.sub(IntVector.fromArray(S, in, ip + 111)).sub(mode - 1));
            IntVector w7 = v7;
            w7.reinterpretAsBytes().intoArray(out, op + 448);
            IntVector x8 = IntVector.fromArray(S, in, ip + 128);
            IntVector v8 = (mode == PLAIN ? x8 : x8.sub(IntVector.fromArray(S, in, ip + 127)).sub(mode - 1));
            IntVector w8 = v8;
            w8.reinterpretAsBytes().intoArray(out, op + 512);
            IntVector x9 = IntVector.fromArray(S, in, ip + 144);
            IntVector v9 = (mode == PLAIN ? x9 : x9.sub(IntVector.fromArray(S, in, ip + 143)).sub(mode - 1));
            IntVector w9 = v9;
            w9.reinterpretAsBytes().intoArray(out, op + 576);
            IntVector x10 = IntVector.fromArray(S, in, ip + 160);
            IntVector v10 = (mode == PLAIN ? x10 : x10.sub(IntVector.fromArray(S, in, ip + 159)).sub(mode - 1));
            IntVector w10 = v10;
            w10.reinterpretAsBytes().intoArray(out, op + 640);
            IntVector x11 = IntVector.fromArray(S, in, ip + 176);
            IntVector v11 = (mode == PLAIN ? x11 : x11.sub(IntVector.fromArray(S, in, ip + 175)).sub(mode - 1));
            IntVector w11 = v11;
            w11.reinterpretAsBytes().intoArray(out, op + 704);
            IntVector x12 = IntVector.fromArray(S, in, ip + 192);
            IntVector v12 = (mode == PLAIN ? x12 : x12.sub(IntVector.fromArray(S, in, ip + 191)).sub(mode - 1));
            IntVector w12 = v12;
            w12.reinterpretAsBytes().intoArray(out, op + 768);
            IntVector x13 = IntVector.fromArray(S, in, ip + 208);
            IntVector v13 = (mode == PLAIN ? x13 : x13.sub(IntVector.fromArray(S, in, ip + 207)).sub(mode - 1));
            IntVector w13 = v13;
            w13.reinterpretAsBytes().intoArray(out, op + 832);
            IntVector x14 = IntVector.fromArray(S, in, ip + 224);
            IntVector v14 = (mode == PLAIN ? x14 : x14.sub(IntVector.fromArray(S, in, ip + 223)).sub(mode - 1));
            IntVector w14 = v14;
            w14.reinterpretAsBytes().intoArray(out, op + 896);
            IntVector x15 = IntVector.fromArray(S, in, ip + 240);
            IntVector v15 = (mode == PLAIN ? x15 : x15.sub(IntVector.fromArray(S, in, ip + 239)).sub(mode - 1));
            IntVector w15 = v15;
            w15.reinterpretAsBytes().intoArray(out, op + 960);
        }
    }

    private static void unpackPreferred(byte[] in, int src, int[] out, int dst, int bits) {
        switch (bits) {
            case 1 -> unpack1(in, src, out, dst);
            case 2 -> unpack2(in, src, out, dst);
            case 3 -> unpack3(in, src, out, dst);
            case 4 -> unpack4(in, src, out, dst);
            case 5 -> unpack5(in, src, out, dst);
            case 6 -> unpack6(in, src, out, dst);
            case 7 -> unpack7(in, src, out, dst);
            case 8 -> unpack8(in, src, out, dst);
            case 9 -> unpack9(in, src, out, dst);
            case 10 -> unpack10(in, src, out, dst);
            case 11 -> unpack11(in, src, out, dst);
            case 12 -> unpack12(in, src, out, dst);
            case 13 -> unpack13(in, src, out, dst);
            case 14 -> unpack14(in, src, out, dst);
            case 15 -> unpack15(in, src, out, dst);
            case 16 -> unpack16(in, src, out, dst);
            case 17 -> unpack17(in, src, out, dst);
            case 18 -> unpack18(in, src, out, dst);
            case 19 -> unpack19(in, src, out, dst);
            case 20 -> unpack20(in, src, out, dst);
            case 21 -> unpack21(in, src, out, dst);
            case 22 -> unpack22(in, src, out, dst);
            case 23 -> unpack23(in, src, out, dst);
            case 24 -> unpack24(in, src, out, dst);
            case 25 -> unpack25(in, src, out, dst);
            case 26 -> unpack26(in, src, out, dst);
            case 27 -> unpack27(in, src, out, dst);
            case 28 -> unpack28(in, src, out, dst);
            case 29 -> unpack29(in, src, out, dst);
            case 30 -> unpack30(in, src, out, dst);
            case 31 -> unpack31(in, src, out, dst);
            case 32 -> unpack32(in, src, out, dst);
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void unpack1(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int op = dst + lane;
            IntVector w0 = lane == 0 ? head2(in, src) : tail2(in, src + 2 * (lane + LANES));
            w0.and(1).intoArray(out, op + 0);
            w0.lanewise(LSHR, 1).and(1).intoArray(out, op + 16);
            w0.lanewise(LSHR, 2).and(1).intoArray(out, op + 32);
            w0.lanewise(LSHR, 3).and(1).intoArray(out, op + 48);
            w0.lanewise(LSHR, 4).and(1).intoArray(out, op + 64);
            w0.lanewise(LSHR, 5).and(1).intoArray(out, op + 80);
            w0.lanewise(LSHR, 6).and(1).intoArray(out, op + 96);
            w0.lanewise(LSHR, 7).and(1).intoArray(out, op + 112);
            w0.lanewise(LSHR, 8).and(1).intoArray(out, op + 128);
            w0.lanewise(LSHR, 9).and(1).intoArray(out, op + 144);
            w0.lanewise(LSHR, 10).and(1).intoArray(out, op + 160);
            w0.lanewise(LSHR, 11).and(1).intoArray(out, op + 176);
            w0.lanewise(LSHR, 12).and(1).intoArray(out, op + 192);
            w0.lanewise(LSHR, 13).and(1).intoArray(out, op + 208);
            w0.lanewise(LSHR, 14).and(1).intoArray(out, op + 224);
            w0.lanewise(LSHR, 15).intoArray(out, op + 240);
        }
    }

    private static void unpack2(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(3).intoArray(out, op + 0);
            w0.lanewise(LSHR, 2).and(3).intoArray(out, op + 16);
            w0.lanewise(LSHR, 4).and(3).intoArray(out, op + 32);
            w0.lanewise(LSHR, 6).and(3).intoArray(out, op + 48);
            w0.lanewise(LSHR, 8).and(3).intoArray(out, op + 64);
            w0.lanewise(LSHR, 10).and(3).intoArray(out, op + 80);
            w0.lanewise(LSHR, 12).and(3).intoArray(out, op + 96);
            w0.lanewise(LSHR, 14).and(3).intoArray(out, op + 112);
            w0.lanewise(LSHR, 16).and(3).intoArray(out, op + 128);
            w0.lanewise(LSHR, 18).and(3).intoArray(out, op + 144);
            w0.lanewise(LSHR, 20).and(3).intoArray(out, op + 160);
            w0.lanewise(LSHR, 22).and(3).intoArray(out, op + 176);
            w0.lanewise(LSHR, 24).and(3).intoArray(out, op + 192);
            w0.lanewise(LSHR, 26).and(3).intoArray(out, op + 208);
            w0.lanewise(LSHR, 28).and(3).intoArray(out, op + 224);
            w0.lanewise(LSHR, 30).intoArray(out, op + 240);
        }
    }

    private static void unpack3(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w1 = tail2(in, src + 64 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(7).intoArray(out, op + 0);
            w0.lanewise(LSHR, 3).and(7).intoArray(out, op + 16);
            w0.lanewise(LSHR, 6).and(7).intoArray(out, op + 32);
            w0.lanewise(LSHR, 9).and(7).intoArray(out, op + 48);
            w0.lanewise(LSHR, 12).and(7).intoArray(out, op + 64);
            w0.lanewise(LSHR, 15).and(7).intoArray(out, op + 80);
            w0.lanewise(LSHR, 18).and(7).intoArray(out, op + 96);
            w0.lanewise(LSHR, 21).and(7).intoArray(out, op + 112);
            w0.lanewise(LSHR, 24).and(7).intoArray(out, op + 128);
            w0.lanewise(LSHR, 27).and(7).intoArray(out, op + 144);
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(7).intoArray(out, op + 160);
            w1.lanewise(LSHR, 1).and(7).intoArray(out, op + 176);
            w1.lanewise(LSHR, 4).and(7).intoArray(out, op + 192);
            w1.lanewise(LSHR, 7).and(7).intoArray(out, op + 208);
            w1.lanewise(LSHR, 10).and(7).intoArray(out, op + 224);
            w1.lanewise(LSHR, 13).intoArray(out, op + 240);
        }
    }

    private static void unpack4(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(15).intoArray(out, op + 0);
            w0.lanewise(LSHR, 4).and(15).intoArray(out, op + 16);
            w0.lanewise(LSHR, 8).and(15).intoArray(out, op + 32);
            w0.lanewise(LSHR, 12).and(15).intoArray(out, op + 48);
            w0.lanewise(LSHR, 16).and(15).intoArray(out, op + 64);
            w0.lanewise(LSHR, 20).and(15).intoArray(out, op + 80);
            w0.lanewise(LSHR, 24).and(15).intoArray(out, op + 96);
            w0.lanewise(LSHR, 28).intoArray(out, op + 112);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w1.and(15).intoArray(out, op + 128);
            w1.lanewise(LSHR, 4).and(15).intoArray(out, op + 144);
            w1.lanewise(LSHR, 8).and(15).intoArray(out, op + 160);
            w1.lanewise(LSHR, 12).and(15).intoArray(out, op + 176);
            w1.lanewise(LSHR, 16).and(15).intoArray(out, op + 192);
            w1.lanewise(LSHR, 20).and(15).intoArray(out, op + 208);
            w1.lanewise(LSHR, 24).and(15).intoArray(out, op + 224);
            w1.lanewise(LSHR, 28).intoArray(out, op + 240);
        }
    }

    private static void unpack5(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w2 = tail2(in, src + 128 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(31).intoArray(out, op + 0);
            w0.lanewise(LSHR, 5).and(31).intoArray(out, op + 16);
            w0.lanewise(LSHR, 10).and(31).intoArray(out, op + 32);
            w0.lanewise(LSHR, 15).and(31).intoArray(out, op + 48);
            w0.lanewise(LSHR, 20).and(31).intoArray(out, op + 64);
            w0.lanewise(LSHR, 25).and(31).intoArray(out, op + 80);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(31).intoArray(out, op + 96);
            w1.lanewise(LSHR, 3).and(31).intoArray(out, op + 112);
            w1.lanewise(LSHR, 8).and(31).intoArray(out, op + 128);
            w1.lanewise(LSHR, 13).and(31).intoArray(out, op + 144);
            w1.lanewise(LSHR, 18).and(31).intoArray(out, op + 160);
            w1.lanewise(LSHR, 23).and(31).intoArray(out, op + 176);
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(31).intoArray(out, op + 192);
            w2.lanewise(LSHR, 1).and(31).intoArray(out, op + 208);
            w2.lanewise(LSHR, 6).and(31).intoArray(out, op + 224);
            w2.lanewise(LSHR, 11).intoArray(out, op + 240);
        }
    }

    private static void unpack6(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(63).intoArray(out, op + 0);
            w0.lanewise(LSHR, 6).and(63).intoArray(out, op + 16);
            w0.lanewise(LSHR, 12).and(63).intoArray(out, op + 32);
            w0.lanewise(LSHR, 18).and(63).intoArray(out, op + 48);
            w0.lanewise(LSHR, 24).and(63).intoArray(out, op + 64);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(63).intoArray(out, op + 80);
            w1.lanewise(LSHR, 4).and(63).intoArray(out, op + 96);
            w1.lanewise(LSHR, 10).and(63).intoArray(out, op + 112);
            w1.lanewise(LSHR, 16).and(63).intoArray(out, op + 128);
            w1.lanewise(LSHR, 22).and(63).intoArray(out, op + 144);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(63).intoArray(out, op + 160);
            w2.lanewise(LSHR, 2).and(63).intoArray(out, op + 176);
            w2.lanewise(LSHR, 8).and(63).intoArray(out, op + 192);
            w2.lanewise(LSHR, 14).and(63).intoArray(out, op + 208);
            w2.lanewise(LSHR, 20).and(63).intoArray(out, op + 224);
            w2.lanewise(LSHR, 26).intoArray(out, op + 240);
        }
    }

    private static void unpack7(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w3 = tail2(in, src + 192 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(127).intoArray(out, op + 0);
            w0.lanewise(LSHR, 7).and(127).intoArray(out, op + 16);
            w0.lanewise(LSHR, 14).and(127).intoArray(out, op + 32);
            w0.lanewise(LSHR, 21).and(127).intoArray(out, op + 48);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 28).or(w1.lanewise(LSHL, 4)).and(127).intoArray(out, op + 64);
            w1.lanewise(LSHR, 3).and(127).intoArray(out, op + 80);
            w1.lanewise(LSHR, 10).and(127).intoArray(out, op + 96);
            w1.lanewise(LSHR, 17).and(127).intoArray(out, op + 112);
            w1.lanewise(LSHR, 24).and(127).intoArray(out, op + 128);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 31).or(w2.lanewise(LSHL, 1)).and(127).intoArray(out, op + 144);
            w2.lanewise(LSHR, 6).and(127).intoArray(out, op + 160);
            w2.lanewise(LSHR, 13).and(127).intoArray(out, op + 176);
            w2.lanewise(LSHR, 20).and(127).intoArray(out, op + 192);
            w2.lanewise(LSHR, 27).or(w3.lanewise(LSHL, 5)).and(127).intoArray(out, op + 208);
            w3.lanewise(LSHR, 2).and(127).intoArray(out, op + 224);
            w3.lanewise(LSHR, 9).intoArray(out, op + 240);
        }
    }

    private static void unpack8(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(255).intoArray(out, op + 0);
            w0.lanewise(LSHR, 8).and(255).intoArray(out, op + 16);
            w0.lanewise(LSHR, 16).and(255).intoArray(out, op + 32);
            w0.lanewise(LSHR, 24).intoArray(out, op + 48);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w1.and(255).intoArray(out, op + 64);
            w1.lanewise(LSHR, 8).and(255).intoArray(out, op + 80);
            w1.lanewise(LSHR, 16).and(255).intoArray(out, op + 96);
            w1.lanewise(LSHR, 24).intoArray(out, op + 112);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w2.and(255).intoArray(out, op + 128);
            w2.lanewise(LSHR, 8).and(255).intoArray(out, op + 144);
            w2.lanewise(LSHR, 16).and(255).intoArray(out, op + 160);
            w2.lanewise(LSHR, 24).intoArray(out, op + 176);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w3.and(255).intoArray(out, op + 192);
            w3.lanewise(LSHR, 8).and(255).intoArray(out, op + 208);
            w3.lanewise(LSHR, 16).and(255).intoArray(out, op + 224);
            w3.lanewise(LSHR, 24).intoArray(out, op + 240);
        }
    }

    private static void unpack9(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w4 = tail2(in, src + 256 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(511).intoArray(out, op + 0);
            w0.lanewise(LSHR, 9).and(511).intoArray(out, op + 16);
            w0.lanewise(LSHR, 18).and(511).intoArray(out, op + 32);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 27).or(w1.lanewise(LSHL, 5)).and(511).intoArray(out, op + 48);
            w1.lanewise(LSHR, 4).and(511).intoArray(out, op + 64);
            w1.lanewise(LSHR, 13).and(511).intoArray(out, op + 80);
            w1.lanewise(LSHR, 22).and(511).intoArray(out, op + 96);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 31).or(w2.lanewise(LSHL, 1)).and(511).intoArray(out, op + 112);
            w2.lanewise(LSHR, 8).and(511).intoArray(out, op + 128);
            w2.lanewise(LSHR, 17).and(511).intoArray(out, op + 144);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 26).or(w3.lanewise(LSHL, 6)).and(511).intoArray(out, op + 160);
            w3.lanewise(LSHR, 3).and(511).intoArray(out, op + 176);
            w3.lanewise(LSHR, 12).and(511).intoArray(out, op + 192);
            w3.lanewise(LSHR, 21).and(511).intoArray(out, op + 208);
            w3.lanewise(LSHR, 30).or(w4.lanewise(LSHL, 2)).and(511).intoArray(out, op + 224);
            w4.lanewise(LSHR, 7).intoArray(out, op + 240);
        }
    }

    private static void unpack10(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(1023).intoArray(out, op + 0);
            w0.lanewise(LSHR, 10).and(1023).intoArray(out, op + 16);
            w0.lanewise(LSHR, 20).and(1023).intoArray(out, op + 32);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(1023).intoArray(out, op + 48);
            w1.lanewise(LSHR, 8).and(1023).intoArray(out, op + 64);
            w1.lanewise(LSHR, 18).and(1023).intoArray(out, op + 80);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(1023).intoArray(out, op + 96);
            w2.lanewise(LSHR, 6).and(1023).intoArray(out, op + 112);
            w2.lanewise(LSHR, 16).and(1023).intoArray(out, op + 128);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 26).or(w3.lanewise(LSHL, 6)).and(1023).intoArray(out, op + 144);
            w3.lanewise(LSHR, 4).and(1023).intoArray(out, op + 160);
            w3.lanewise(LSHR, 14).and(1023).intoArray(out, op + 176);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(1023).intoArray(out, op + 192);
            w4.lanewise(LSHR, 2).and(1023).intoArray(out, op + 208);
            w4.lanewise(LSHR, 12).and(1023).intoArray(out, op + 224);
            w4.lanewise(LSHR, 22).intoArray(out, op + 240);
        }
    }

    private static void unpack11(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w5 = tail2(in, src + 320 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(2047).intoArray(out, op + 0);
            w0.lanewise(LSHR, 11).and(2047).intoArray(out, op + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 22).or(w1.lanewise(LSHL, 10)).and(2047).intoArray(out, op + 32);
            w1.lanewise(LSHR, 1).and(2047).intoArray(out, op + 48);
            w1.lanewise(LSHR, 12).and(2047).intoArray(out, op + 64);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 23).or(w2.lanewise(LSHL, 9)).and(2047).intoArray(out, op + 80);
            w2.lanewise(LSHR, 2).and(2047).intoArray(out, op + 96);
            w2.lanewise(LSHR, 13).and(2047).intoArray(out, op + 112);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 24).or(w3.lanewise(LSHL, 8)).and(2047).intoArray(out, op + 128);
            w3.lanewise(LSHR, 3).and(2047).intoArray(out, op + 144);
            w3.lanewise(LSHR, 14).and(2047).intoArray(out, op + 160);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 25).or(w4.lanewise(LSHL, 7)).and(2047).intoArray(out, op + 176);
            w4.lanewise(LSHR, 4).and(2047).intoArray(out, op + 192);
            w4.lanewise(LSHR, 15).and(2047).intoArray(out, op + 208);
            w4.lanewise(LSHR, 26).or(w5.lanewise(LSHL, 6)).and(2047).intoArray(out, op + 224);
            w5.lanewise(LSHR, 5).intoArray(out, op + 240);
        }
    }

    private static void unpack12(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(4095).intoArray(out, op + 0);
            w0.lanewise(LSHR, 12).and(4095).intoArray(out, op + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 24).or(w1.lanewise(LSHL, 8)).and(4095).intoArray(out, op + 32);
            w1.lanewise(LSHR, 4).and(4095).intoArray(out, op + 48);
            w1.lanewise(LSHR, 16).and(4095).intoArray(out, op + 64);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(4095).intoArray(out, op + 80);
            w2.lanewise(LSHR, 8).and(4095).intoArray(out, op + 96);
            w2.lanewise(LSHR, 20).intoArray(out, op + 112);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w3.and(4095).intoArray(out, op + 128);
            w3.lanewise(LSHR, 12).and(4095).intoArray(out, op + 144);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(4095).intoArray(out, op + 160);
            w4.lanewise(LSHR, 4).and(4095).intoArray(out, op + 176);
            w4.lanewise(LSHR, 16).and(4095).intoArray(out, op + 192);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 28).or(w5.lanewise(LSHL, 4)).and(4095).intoArray(out, op + 208);
            w5.lanewise(LSHR, 8).and(4095).intoArray(out, op + 224);
            w5.lanewise(LSHR, 20).intoArray(out, op + 240);
        }
    }

    private static void unpack13(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w6 = tail2(in, src + 384 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(8191).intoArray(out, op + 0);
            w0.lanewise(LSHR, 13).and(8191).intoArray(out, op + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 26).or(w1.lanewise(LSHL, 6)).and(8191).intoArray(out, op + 32);
            w1.lanewise(LSHR, 7).and(8191).intoArray(out, op + 48);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 20).or(w2.lanewise(LSHL, 12)).and(8191).intoArray(out, op + 64);
            w2.lanewise(LSHR, 1).and(8191).intoArray(out, op + 80);
            w2.lanewise(LSHR, 14).and(8191).intoArray(out, op + 96);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 27).or(w3.lanewise(LSHL, 5)).and(8191).intoArray(out, op + 112);
            w3.lanewise(LSHR, 8).and(8191).intoArray(out, op + 128);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 21).or(w4.lanewise(LSHL, 11)).and(8191).intoArray(out, op + 144);
            w4.lanewise(LSHR, 2).and(8191).intoArray(out, op + 160);
            w4.lanewise(LSHR, 15).and(8191).intoArray(out, op + 176);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 28).or(w5.lanewise(LSHL, 4)).and(8191).intoArray(out, op + 192);
            w5.lanewise(LSHR, 9).and(8191).intoArray(out, op + 208);
            w5.lanewise(LSHR, 22).or(w6.lanewise(LSHL, 10)).and(8191).intoArray(out, op + 224);
            w6.lanewise(LSHR, 3).intoArray(out, op + 240);
        }
    }

    private static void unpack14(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(16383).intoArray(out, op + 0);
            w0.lanewise(LSHR, 14).and(16383).intoArray(out, op + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 28).or(w1.lanewise(LSHL, 4)).and(16383).intoArray(out, op + 32);
            w1.lanewise(LSHR, 10).and(16383).intoArray(out, op + 48);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 24).or(w2.lanewise(LSHL, 8)).and(16383).intoArray(out, op + 64);
            w2.lanewise(LSHR, 6).and(16383).intoArray(out, op + 80);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 20).or(w3.lanewise(LSHL, 12)).and(16383).intoArray(out, op + 96);
            w3.lanewise(LSHR, 2).and(16383).intoArray(out, op + 112);
            w3.lanewise(LSHR, 16).and(16383).intoArray(out, op + 128);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 30).or(w4.lanewise(LSHL, 2)).and(16383).intoArray(out, op + 144);
            w4.lanewise(LSHR, 12).and(16383).intoArray(out, op + 160);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 26).or(w5.lanewise(LSHL, 6)).and(16383).intoArray(out, op + 176);
            w5.lanewise(LSHR, 8).and(16383).intoArray(out, op + 192);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 22).or(w6.lanewise(LSHL, 10)).and(16383).intoArray(out, op + 208);
            w6.lanewise(LSHR, 4).and(16383).intoArray(out, op + 224);
            w6.lanewise(LSHR, 18).intoArray(out, op + 240);
        }
    }

    private static void unpack15(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w7 = tail2(in, src + 448 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(32767).intoArray(out, op + 0);
            w0.lanewise(LSHR, 15).and(32767).intoArray(out, op + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(32767).intoArray(out, op + 32);
            w1.lanewise(LSHR, 13).and(32767).intoArray(out, op + 48);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(32767).intoArray(out, op + 64);
            w2.lanewise(LSHR, 11).and(32767).intoArray(out, op + 80);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 26).or(w3.lanewise(LSHL, 6)).and(32767).intoArray(out, op + 96);
            w3.lanewise(LSHR, 9).and(32767).intoArray(out, op + 112);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(32767).intoArray(out, op + 128);
            w4.lanewise(LSHR, 7).and(32767).intoArray(out, op + 144);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 22).or(w5.lanewise(LSHL, 10)).and(32767).intoArray(out, op + 160);
            w5.lanewise(LSHR, 5).and(32767).intoArray(out, op + 176);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 20).or(w6.lanewise(LSHL, 12)).and(32767).intoArray(out, op + 192);
            w6.lanewise(LSHR, 3).and(32767).intoArray(out, op + 208);
            w6.lanewise(LSHR, 18).or(w7.lanewise(LSHL, 14)).and(32767).intoArray(out, op + 224);
            w7.lanewise(LSHR, 1).intoArray(out, op + 240);
        }
    }

    private static void unpack16(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(65535).intoArray(out, op + 0);
            w0.lanewise(LSHR, 16).intoArray(out, op + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w1.and(65535).intoArray(out, op + 32);
            w1.lanewise(LSHR, 16).intoArray(out, op + 48);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w2.and(65535).intoArray(out, op + 64);
            w2.lanewise(LSHR, 16).intoArray(out, op + 80);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w3.and(65535).intoArray(out, op + 96);
            w3.lanewise(LSHR, 16).intoArray(out, op + 112);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w4.and(65535).intoArray(out, op + 128);
            w4.lanewise(LSHR, 16).intoArray(out, op + 144);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w5.and(65535).intoArray(out, op + 160);
            w5.lanewise(LSHR, 16).intoArray(out, op + 176);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w6.and(65535).intoArray(out, op + 192);
            w6.lanewise(LSHR, 16).intoArray(out, op + 208);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w7.and(65535).intoArray(out, op + 224);
            w7.lanewise(LSHR, 16).intoArray(out, op + 240);
        }
    }

    private static void unpack17(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w8 = tail2(in, src + 512 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(131071).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 17).or(w1.lanewise(LSHL, 15)).and(131071).intoArray(out, op + 16);
            w1.lanewise(LSHR, 2).and(131071).intoArray(out, op + 32);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 19).or(w2.lanewise(LSHL, 13)).and(131071).intoArray(out, op + 48);
            w2.lanewise(LSHR, 4).and(131071).intoArray(out, op + 64);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 21).or(w3.lanewise(LSHL, 11)).and(131071).intoArray(out, op + 80);
            w3.lanewise(LSHR, 6).and(131071).intoArray(out, op + 96);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 23).or(w4.lanewise(LSHL, 9)).and(131071).intoArray(out, op + 112);
            w4.lanewise(LSHR, 8).and(131071).intoArray(out, op + 128);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 25).or(w5.lanewise(LSHL, 7)).and(131071).intoArray(out, op + 144);
            w5.lanewise(LSHR, 10).and(131071).intoArray(out, op + 160);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 27).or(w6.lanewise(LSHL, 5)).and(131071).intoArray(out, op + 176);
            w6.lanewise(LSHR, 12).and(131071).intoArray(out, op + 192);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 29).or(w7.lanewise(LSHL, 3)).and(131071).intoArray(out, op + 208);
            w7.lanewise(LSHR, 14).and(131071).intoArray(out, op + 224);
            w7.lanewise(LSHR, 31).or(w8.lanewise(LSHL, 1)).intoArray(out, op + 240);
        }
    }

    private static void unpack18(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(262143).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 18).or(w1.lanewise(LSHL, 14)).and(262143).intoArray(out, op + 16);
            w1.lanewise(LSHR, 4).and(262143).intoArray(out, op + 32);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 22).or(w2.lanewise(LSHL, 10)).and(262143).intoArray(out, op + 48);
            w2.lanewise(LSHR, 8).and(262143).intoArray(out, op + 64);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 26).or(w3.lanewise(LSHL, 6)).and(262143).intoArray(out, op + 80);
            w3.lanewise(LSHR, 12).and(262143).intoArray(out, op + 96);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 30).or(w4.lanewise(LSHL, 2)).and(262143).intoArray(out, op + 112);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 16).or(w5.lanewise(LSHL, 16)).and(262143).intoArray(out, op + 128);
            w5.lanewise(LSHR, 2).and(262143).intoArray(out, op + 144);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 20).or(w6.lanewise(LSHL, 12)).and(262143).intoArray(out, op + 160);
            w6.lanewise(LSHR, 6).and(262143).intoArray(out, op + 176);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 24).or(w7.lanewise(LSHL, 8)).and(262143).intoArray(out, op + 192);
            w7.lanewise(LSHR, 10).and(262143).intoArray(out, op + 208);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 28).or(w8.lanewise(LSHL, 4)).and(262143).intoArray(out, op + 224);
            w8.lanewise(LSHR, 14).intoArray(out, op + 240);
        }
    }

    private static void unpack19(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w9 = tail2(in, src + 576 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(524287).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 19).or(w1.lanewise(LSHL, 13)).and(524287).intoArray(out, op + 16);
            w1.lanewise(LSHR, 6).and(524287).intoArray(out, op + 32);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 25).or(w2.lanewise(LSHL, 7)).and(524287).intoArray(out, op + 48);
            w2.lanewise(LSHR, 12).and(524287).intoArray(out, op + 64);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 31).or(w3.lanewise(LSHL, 1)).and(524287).intoArray(out, op + 80);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 18).or(w4.lanewise(LSHL, 14)).and(524287).intoArray(out, op + 96);
            w4.lanewise(LSHR, 5).and(524287).intoArray(out, op + 112);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 24).or(w5.lanewise(LSHL, 8)).and(524287).intoArray(out, op + 128);
            w5.lanewise(LSHR, 11).and(524287).intoArray(out, op + 144);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 30).or(w6.lanewise(LSHL, 2)).and(524287).intoArray(out, op + 160);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 17).or(w7.lanewise(LSHL, 15)).and(524287).intoArray(out, op + 176);
            w7.lanewise(LSHR, 4).and(524287).intoArray(out, op + 192);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 23).or(w8.lanewise(LSHL, 9)).and(524287).intoArray(out, op + 208);
            w8.lanewise(LSHR, 10).and(524287).intoArray(out, op + 224);
            w8.lanewise(LSHR, 29).or(w9.lanewise(LSHL, 3)).intoArray(out, op + 240);
        }
    }

    private static void unpack20(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(1048575).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 20).or(w1.lanewise(LSHL, 12)).and(1048575).intoArray(out, op + 16);
            w1.lanewise(LSHR, 8).and(1048575).intoArray(out, op + 32);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(1048575).intoArray(out, op + 48);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 16).or(w3.lanewise(LSHL, 16)).and(1048575).intoArray(out, op + 64);
            w3.lanewise(LSHR, 4).and(1048575).intoArray(out, op + 80);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(1048575).intoArray(out, op + 96);
            w4.lanewise(LSHR, 12).intoArray(out, op + 112);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w5.and(1048575).intoArray(out, op + 128);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 20).or(w6.lanewise(LSHL, 12)).and(1048575).intoArray(out, op + 144);
            w6.lanewise(LSHR, 8).and(1048575).intoArray(out, op + 160);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 28).or(w7.lanewise(LSHL, 4)).and(1048575).intoArray(out, op + 176);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 16).or(w8.lanewise(LSHL, 16)).and(1048575).intoArray(out, op + 192);
            w8.lanewise(LSHR, 4).and(1048575).intoArray(out, op + 208);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w8.lanewise(LSHR, 24).or(w9.lanewise(LSHL, 8)).and(1048575).intoArray(out, op + 224);
            w9.lanewise(LSHR, 12).intoArray(out, op + 240);
        }
    }

    private static void unpack21(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w10 = tail2(in, src + 640 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(2097151).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 21).or(w1.lanewise(LSHL, 11)).and(2097151).intoArray(out, op + 16);
            w1.lanewise(LSHR, 10).and(2097151).intoArray(out, op + 32);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 31).or(w2.lanewise(LSHL, 1)).and(2097151).intoArray(out, op + 48);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 20).or(w3.lanewise(LSHL, 12)).and(2097151).intoArray(out, op + 64);
            w3.lanewise(LSHR, 9).and(2097151).intoArray(out, op + 80);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 30).or(w4.lanewise(LSHL, 2)).and(2097151).intoArray(out, op + 96);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 19).or(w5.lanewise(LSHL, 13)).and(2097151).intoArray(out, op + 112);
            w5.lanewise(LSHR, 8).and(2097151).intoArray(out, op + 128);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 29).or(w6.lanewise(LSHL, 3)).and(2097151).intoArray(out, op + 144);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 18).or(w7.lanewise(LSHL, 14)).and(2097151).intoArray(out, op + 160);
            w7.lanewise(LSHR, 7).and(2097151).intoArray(out, op + 176);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 28).or(w8.lanewise(LSHL, 4)).and(2097151).intoArray(out, op + 192);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w8.lanewise(LSHR, 17).or(w9.lanewise(LSHL, 15)).and(2097151).intoArray(out, op + 208);
            w9.lanewise(LSHR, 6).and(2097151).intoArray(out, op + 224);
            w9.lanewise(LSHR, 27).or(w10.lanewise(LSHL, 5)).intoArray(out, op + 240);
        }
    }

    private static void unpack22(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(4194303).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 22).or(w1.lanewise(LSHL, 10)).and(4194303).intoArray(out, op + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 12).or(w2.lanewise(LSHL, 20)).and(4194303).intoArray(out, op + 32);
            w2.lanewise(LSHR, 2).and(4194303).intoArray(out, op + 48);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 24).or(w3.lanewise(LSHL, 8)).and(4194303).intoArray(out, op + 64);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 14).or(w4.lanewise(LSHL, 18)).and(4194303).intoArray(out, op + 80);
            w4.lanewise(LSHR, 4).and(4194303).intoArray(out, op + 96);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 26).or(w5.lanewise(LSHL, 6)).and(4194303).intoArray(out, op + 112);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 16).or(w6.lanewise(LSHL, 16)).and(4194303).intoArray(out, op + 128);
            w6.lanewise(LSHR, 6).and(4194303).intoArray(out, op + 144);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 28).or(w7.lanewise(LSHL, 4)).and(4194303).intoArray(out, op + 160);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 18).or(w8.lanewise(LSHL, 14)).and(4194303).intoArray(out, op + 176);
            w8.lanewise(LSHR, 8).and(4194303).intoArray(out, op + 192);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w8.lanewise(LSHR, 30).or(w9.lanewise(LSHL, 2)).and(4194303).intoArray(out, op + 208);
            IntVector w10 = ByteVector.fromArray(B, in, ip + 640).reinterpretAsInts();
            w9.lanewise(LSHR, 20).or(w10.lanewise(LSHL, 12)).and(4194303).intoArray(out, op + 224);
            w10.lanewise(LSHR, 10).intoArray(out, op + 240);
        }
    }

    private static void unpack23(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w11 = tail2(in, src + 704 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(8388607).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 23).or(w1.lanewise(LSHL, 9)).and(8388607).intoArray(out, op + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 14).or(w2.lanewise(LSHL, 18)).and(8388607).intoArray(out, op + 32);
            w2.lanewise(LSHR, 5).and(8388607).intoArray(out, op + 48);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 28).or(w3.lanewise(LSHL, 4)).and(8388607).intoArray(out, op + 64);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 19).or(w4.lanewise(LSHL, 13)).and(8388607).intoArray(out, op + 80);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 10).or(w5.lanewise(LSHL, 22)).and(8388607).intoArray(out, op + 96);
            w5.lanewise(LSHR, 1).and(8388607).intoArray(out, op + 112);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 24).or(w6.lanewise(LSHL, 8)).and(8388607).intoArray(out, op + 128);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 15).or(w7.lanewise(LSHL, 17)).and(8388607).intoArray(out, op + 144);
            w7.lanewise(LSHR, 6).and(8388607).intoArray(out, op + 160);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 29).or(w8.lanewise(LSHL, 3)).and(8388607).intoArray(out, op + 176);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w8.lanewise(LSHR, 20).or(w9.lanewise(LSHL, 12)).and(8388607).intoArray(out, op + 192);
            IntVector w10 = ByteVector.fromArray(B, in, ip + 640).reinterpretAsInts();
            w9.lanewise(LSHR, 11).or(w10.lanewise(LSHL, 21)).and(8388607).intoArray(out, op + 208);
            w10.lanewise(LSHR, 2).and(8388607).intoArray(out, op + 224);
            w10.lanewise(LSHR, 25).or(w11.lanewise(LSHL, 7)).intoArray(out, op + 240);
        }
    }

    private static void unpack24(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(16777215).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 24).or(w1.lanewise(LSHL, 8)).and(16777215).intoArray(out, op + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 16).or(w2.lanewise(LSHL, 16)).and(16777215).intoArray(out, op + 32);
            w2.lanewise(LSHR, 8).intoArray(out, op + 48);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w3.and(16777215).intoArray(out, op + 64);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(16777215).intoArray(out, op + 80);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 16).or(w5.lanewise(LSHL, 16)).and(16777215).intoArray(out, op + 96);
            w5.lanewise(LSHR, 8).intoArray(out, op + 112);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w6.and(16777215).intoArray(out, op + 128);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 24).or(w7.lanewise(LSHL, 8)).and(16777215).intoArray(out, op + 144);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 16).or(w8.lanewise(LSHL, 16)).and(16777215).intoArray(out, op + 160);
            w8.lanewise(LSHR, 8).intoArray(out, op + 176);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w9.and(16777215).intoArray(out, op + 192);
            IntVector w10 = ByteVector.fromArray(B, in, ip + 640).reinterpretAsInts();
            w9.lanewise(LSHR, 24).or(w10.lanewise(LSHL, 8)).and(16777215).intoArray(out, op + 208);
            IntVector w11 = ByteVector.fromArray(B, in, ip + 704).reinterpretAsInts();
            w10.lanewise(LSHR, 16).or(w11.lanewise(LSHL, 16)).and(16777215).intoArray(out, op + 224);
            w11.lanewise(LSHR, 8).intoArray(out, op + 240);
        }
    }

    private static void unpack25(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w12 = tail2(in, src + 768 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(33554431).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 25).or(w1.lanewise(LSHL, 7)).and(33554431).intoArray(out, op + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 18).or(w2.lanewise(LSHL, 14)).and(33554431).intoArray(out, op + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 11).or(w3.lanewise(LSHL, 21)).and(33554431).intoArray(out, op + 48);
            w3.lanewise(LSHR, 4).and(33554431).intoArray(out, op + 64);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 29).or(w4.lanewise(LSHL, 3)).and(33554431).intoArray(out, op + 80);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 22).or(w5.lanewise(LSHL, 10)).and(33554431).intoArray(out, op + 96);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 15).or(w6.lanewise(LSHL, 17)).and(33554431).intoArray(out, op + 112);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 8).or(w7.lanewise(LSHL, 24)).and(33554431).intoArray(out, op + 128);
            w7.lanewise(LSHR, 1).and(33554431).intoArray(out, op + 144);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 26).or(w8.lanewise(LSHL, 6)).and(33554431).intoArray(out, op + 160);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w8.lanewise(LSHR, 19).or(w9.lanewise(LSHL, 13)).and(33554431).intoArray(out, op + 176);
            IntVector w10 = ByteVector.fromArray(B, in, ip + 640).reinterpretAsInts();
            w9.lanewise(LSHR, 12).or(w10.lanewise(LSHL, 20)).and(33554431).intoArray(out, op + 192);
            w10.lanewise(LSHR, 5).and(33554431).intoArray(out, op + 208);
            IntVector w11 = ByteVector.fromArray(B, in, ip + 704).reinterpretAsInts();
            w10.lanewise(LSHR, 30).or(w11.lanewise(LSHL, 2)).and(33554431).intoArray(out, op + 224);
            w11.lanewise(LSHR, 23).or(w12.lanewise(LSHL, 9)).intoArray(out, op + 240);
        }
    }

    private static void unpack26(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(67108863).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 26).or(w1.lanewise(LSHL, 6)).and(67108863).intoArray(out, op + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 20).or(w2.lanewise(LSHL, 12)).and(67108863).intoArray(out, op + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 14).or(w3.lanewise(LSHL, 18)).and(67108863).intoArray(out, op + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 8).or(w4.lanewise(LSHL, 24)).and(67108863).intoArray(out, op + 64);
            w4.lanewise(LSHR, 2).and(67108863).intoArray(out, op + 80);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 28).or(w5.lanewise(LSHL, 4)).and(67108863).intoArray(out, op + 96);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 22).or(w6.lanewise(LSHL, 10)).and(67108863).intoArray(out, op + 112);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 16).or(w7.lanewise(LSHL, 16)).and(67108863).intoArray(out, op + 128);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 10).or(w8.lanewise(LSHL, 22)).and(67108863).intoArray(out, op + 144);
            w8.lanewise(LSHR, 4).and(67108863).intoArray(out, op + 160);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w8.lanewise(LSHR, 30).or(w9.lanewise(LSHL, 2)).and(67108863).intoArray(out, op + 176);
            IntVector w10 = ByteVector.fromArray(B, in, ip + 640).reinterpretAsInts();
            w9.lanewise(LSHR, 24).or(w10.lanewise(LSHL, 8)).and(67108863).intoArray(out, op + 192);
            IntVector w11 = ByteVector.fromArray(B, in, ip + 704).reinterpretAsInts();
            w10.lanewise(LSHR, 18).or(w11.lanewise(LSHL, 14)).and(67108863).intoArray(out, op + 208);
            IntVector w12 = ByteVector.fromArray(B, in, ip + 768).reinterpretAsInts();
            w11.lanewise(LSHR, 12).or(w12.lanewise(LSHL, 20)).and(67108863).intoArray(out, op + 224);
            w12.lanewise(LSHR, 6).intoArray(out, op + 240);
        }
    }

    private static void unpack27(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w13 = tail2(in, src + 832 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(134217727).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 27).or(w1.lanewise(LSHL, 5)).and(134217727).intoArray(out, op + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 22).or(w2.lanewise(LSHL, 10)).and(134217727).intoArray(out, op + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 17).or(w3.lanewise(LSHL, 15)).and(134217727).intoArray(out, op + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 12).or(w4.lanewise(LSHL, 20)).and(134217727).intoArray(out, op + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 7).or(w5.lanewise(LSHL, 25)).and(134217727).intoArray(out, op + 80);
            w5.lanewise(LSHR, 2).and(134217727).intoArray(out, op + 96);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 29).or(w6.lanewise(LSHL, 3)).and(134217727).intoArray(out, op + 112);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 24).or(w7.lanewise(LSHL, 8)).and(134217727).intoArray(out, op + 128);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 19).or(w8.lanewise(LSHL, 13)).and(134217727).intoArray(out, op + 144);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w8.lanewise(LSHR, 14).or(w9.lanewise(LSHL, 18)).and(134217727).intoArray(out, op + 160);
            IntVector w10 = ByteVector.fromArray(B, in, ip + 640).reinterpretAsInts();
            w9.lanewise(LSHR, 9).or(w10.lanewise(LSHL, 23)).and(134217727).intoArray(out, op + 176);
            w10.lanewise(LSHR, 4).and(134217727).intoArray(out, op + 192);
            IntVector w11 = ByteVector.fromArray(B, in, ip + 704).reinterpretAsInts();
            w10.lanewise(LSHR, 31).or(w11.lanewise(LSHL, 1)).and(134217727).intoArray(out, op + 208);
            IntVector w12 = ByteVector.fromArray(B, in, ip + 768).reinterpretAsInts();
            w11.lanewise(LSHR, 26).or(w12.lanewise(LSHL, 6)).and(134217727).intoArray(out, op + 224);
            w12.lanewise(LSHR, 21).or(w13.lanewise(LSHL, 11)).intoArray(out, op + 240);
        }
    }

    private static void unpack28(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(268435455).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 28).or(w1.lanewise(LSHL, 4)).and(268435455).intoArray(out, op + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 24).or(w2.lanewise(LSHL, 8)).and(268435455).intoArray(out, op + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 20).or(w3.lanewise(LSHL, 12)).and(268435455).intoArray(out, op + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 16).or(w4.lanewise(LSHL, 16)).and(268435455).intoArray(out, op + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 12).or(w5.lanewise(LSHL, 20)).and(268435455).intoArray(out, op + 80);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 8).or(w6.lanewise(LSHL, 24)).and(268435455).intoArray(out, op + 96);
            w6.lanewise(LSHR, 4).intoArray(out, op + 112);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w7.and(268435455).intoArray(out, op + 128);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 28).or(w8.lanewise(LSHL, 4)).and(268435455).intoArray(out, op + 144);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w8.lanewise(LSHR, 24).or(w9.lanewise(LSHL, 8)).and(268435455).intoArray(out, op + 160);
            IntVector w10 = ByteVector.fromArray(B, in, ip + 640).reinterpretAsInts();
            w9.lanewise(LSHR, 20).or(w10.lanewise(LSHL, 12)).and(268435455).intoArray(out, op + 176);
            IntVector w11 = ByteVector.fromArray(B, in, ip + 704).reinterpretAsInts();
            w10.lanewise(LSHR, 16).or(w11.lanewise(LSHL, 16)).and(268435455).intoArray(out, op + 192);
            IntVector w12 = ByteVector.fromArray(B, in, ip + 768).reinterpretAsInts();
            w11.lanewise(LSHR, 12).or(w12.lanewise(LSHL, 20)).and(268435455).intoArray(out, op + 208);
            IntVector w13 = ByteVector.fromArray(B, in, ip + 832).reinterpretAsInts();
            w12.lanewise(LSHR, 8).or(w13.lanewise(LSHL, 24)).and(268435455).intoArray(out, op + 224);
            w13.lanewise(LSHR, 4).intoArray(out, op + 240);
        }
    }

    private static void unpack29(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w14 = tail2(in, src + 896 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(536870911).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 29).or(w1.lanewise(LSHL, 3)).and(536870911).intoArray(out, op + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 26).or(w2.lanewise(LSHL, 6)).and(536870911).intoArray(out, op + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 23).or(w3.lanewise(LSHL, 9)).and(536870911).intoArray(out, op + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 20).or(w4.lanewise(LSHL, 12)).and(536870911).intoArray(out, op + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 17).or(w5.lanewise(LSHL, 15)).and(536870911).intoArray(out, op + 80);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 14).or(w6.lanewise(LSHL, 18)).and(536870911).intoArray(out, op + 96);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 11).or(w7.lanewise(LSHL, 21)).and(536870911).intoArray(out, op + 112);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 8).or(w8.lanewise(LSHL, 24)).and(536870911).intoArray(out, op + 128);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w8.lanewise(LSHR, 5).or(w9.lanewise(LSHL, 27)).and(536870911).intoArray(out, op + 144);
            w9.lanewise(LSHR, 2).and(536870911).intoArray(out, op + 160);
            IntVector w10 = ByteVector.fromArray(B, in, ip + 640).reinterpretAsInts();
            w9.lanewise(LSHR, 31).or(w10.lanewise(LSHL, 1)).and(536870911).intoArray(out, op + 176);
            IntVector w11 = ByteVector.fromArray(B, in, ip + 704).reinterpretAsInts();
            w10.lanewise(LSHR, 28).or(w11.lanewise(LSHL, 4)).and(536870911).intoArray(out, op + 192);
            IntVector w12 = ByteVector.fromArray(B, in, ip + 768).reinterpretAsInts();
            w11.lanewise(LSHR, 25).or(w12.lanewise(LSHL, 7)).and(536870911).intoArray(out, op + 208);
            IntVector w13 = ByteVector.fromArray(B, in, ip + 832).reinterpretAsInts();
            w12.lanewise(LSHR, 22).or(w13.lanewise(LSHL, 10)).and(536870911).intoArray(out, op + 224);
            w13.lanewise(LSHR, 19).or(w14.lanewise(LSHL, 13)).intoArray(out, op + 240);
        }
    }

    private static void unpack30(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(1073741823).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(1073741823).intoArray(out, op + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(1073741823).intoArray(out, op + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 26).or(w3.lanewise(LSHL, 6)).and(1073741823).intoArray(out, op + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(1073741823).intoArray(out, op + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 22).or(w5.lanewise(LSHL, 10)).and(1073741823).intoArray(out, op + 80);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 20).or(w6.lanewise(LSHL, 12)).and(1073741823).intoArray(out, op + 96);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 18).or(w7.lanewise(LSHL, 14)).and(1073741823).intoArray(out, op + 112);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 16).or(w8.lanewise(LSHL, 16)).and(1073741823).intoArray(out, op + 128);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w8.lanewise(LSHR, 14).or(w9.lanewise(LSHL, 18)).and(1073741823).intoArray(out, op + 144);
            IntVector w10 = ByteVector.fromArray(B, in, ip + 640).reinterpretAsInts();
            w9.lanewise(LSHR, 12).or(w10.lanewise(LSHL, 20)).and(1073741823).intoArray(out, op + 160);
            IntVector w11 = ByteVector.fromArray(B, in, ip + 704).reinterpretAsInts();
            w10.lanewise(LSHR, 10).or(w11.lanewise(LSHL, 22)).and(1073741823).intoArray(out, op + 176);
            IntVector w12 = ByteVector.fromArray(B, in, ip + 768).reinterpretAsInts();
            w11.lanewise(LSHR, 8).or(w12.lanewise(LSHL, 24)).and(1073741823).intoArray(out, op + 192);
            IntVector w13 = ByteVector.fromArray(B, in, ip + 832).reinterpretAsInts();
            w12.lanewise(LSHR, 6).or(w13.lanewise(LSHL, 26)).and(1073741823).intoArray(out, op + 208);
            IntVector w14 = ByteVector.fromArray(B, in, ip + 896).reinterpretAsInts();
            w13.lanewise(LSHR, 4).or(w14.lanewise(LSHL, 28)).and(1073741823).intoArray(out, op + 224);
            w14.lanewise(LSHR, 2).intoArray(out, op + 240);
        }
    }

    private static void unpack31(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w15 = tail2(in, src + 960 + 2 * (lane + LANES));
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.and(2147483647).intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w0.lanewise(LSHR, 31).or(w1.lanewise(LSHL, 1)).and(2147483647).intoArray(out, op + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w1.lanewise(LSHR, 30).or(w2.lanewise(LSHL, 2)).and(2147483647).intoArray(out, op + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w2.lanewise(LSHR, 29).or(w3.lanewise(LSHL, 3)).and(2147483647).intoArray(out, op + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w3.lanewise(LSHR, 28).or(w4.lanewise(LSHL, 4)).and(2147483647).intoArray(out, op + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w4.lanewise(LSHR, 27).or(w5.lanewise(LSHL, 5)).and(2147483647).intoArray(out, op + 80);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w5.lanewise(LSHR, 26).or(w6.lanewise(LSHL, 6)).and(2147483647).intoArray(out, op + 96);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w6.lanewise(LSHR, 25).or(w7.lanewise(LSHL, 7)).and(2147483647).intoArray(out, op + 112);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w7.lanewise(LSHR, 24).or(w8.lanewise(LSHL, 8)).and(2147483647).intoArray(out, op + 128);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w8.lanewise(LSHR, 23).or(w9.lanewise(LSHL, 9)).and(2147483647).intoArray(out, op + 144);
            IntVector w10 = ByteVector.fromArray(B, in, ip + 640).reinterpretAsInts();
            w9.lanewise(LSHR, 22).or(w10.lanewise(LSHL, 10)).and(2147483647).intoArray(out, op + 160);
            IntVector w11 = ByteVector.fromArray(B, in, ip + 704).reinterpretAsInts();
            w10.lanewise(LSHR, 21).or(w11.lanewise(LSHL, 11)).and(2147483647).intoArray(out, op + 176);
            IntVector w12 = ByteVector.fromArray(B, in, ip + 768).reinterpretAsInts();
            w11.lanewise(LSHR, 20).or(w12.lanewise(LSHL, 12)).and(2147483647).intoArray(out, op + 192);
            IntVector w13 = ByteVector.fromArray(B, in, ip + 832).reinterpretAsInts();
            w12.lanewise(LSHR, 19).or(w13.lanewise(LSHL, 13)).and(2147483647).intoArray(out, op + 208);
            IntVector w14 = ByteVector.fromArray(B, in, ip + 896).reinterpretAsInts();
            w13.lanewise(LSHR, 18).or(w14.lanewise(LSHL, 14)).and(2147483647).intoArray(out, op + 224);
            w14.lanewise(LSHR, 17).or(w15.lanewise(LSHL, 15)).intoArray(out, op + 240);
        }
    }

    private static void unpack32(byte[] in, int src, int[] out, int dst) {
        for (int lane = 0; lane != 16; lane += LANES) {
            int ip = src + 4 * lane;
            int op = dst + lane;
            IntVector w0 = ByteVector.fromArray(B, in, ip + 0).reinterpretAsInts();
            w0.intoArray(out, op + 0);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64).reinterpretAsInts();
            w1.intoArray(out, op + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128).reinterpretAsInts();
            w2.intoArray(out, op + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192).reinterpretAsInts();
            w3.intoArray(out, op + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256).reinterpretAsInts();
            w4.intoArray(out, op + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320).reinterpretAsInts();
            w5.intoArray(out, op + 80);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384).reinterpretAsInts();
            w6.intoArray(out, op + 96);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448).reinterpretAsInts();
            w7.intoArray(out, op + 112);
            IntVector w8 = ByteVector.fromArray(B, in, ip + 512).reinterpretAsInts();
            w8.intoArray(out, op + 128);
            IntVector w9 = ByteVector.fromArray(B, in, ip + 576).reinterpretAsInts();
            w9.intoArray(out, op + 144);
            IntVector w10 = ByteVector.fromArray(B, in, ip + 640).reinterpretAsInts();
            w10.intoArray(out, op + 160);
            IntVector w11 = ByteVector.fromArray(B, in, ip + 704).reinterpretAsInts();
            w11.intoArray(out, op + 176);
            IntVector w12 = ByteVector.fromArray(B, in, ip + 768).reinterpretAsInts();
            w12.intoArray(out, op + 192);
            IntVector w13 = ByteVector.fromArray(B, in, ip + 832).reinterpretAsInts();
            w13.intoArray(out, op + 208);
            IntVector w14 = ByteVector.fromArray(B, in, ip + 896).reinterpretAsInts();
            w14.intoArray(out, op + 224);
            IntVector w15 = ByteVector.fromArray(B, in, ip + 960).reinterpretAsInts();
            w15.intoArray(out, op + 240);
        }
    }
}
