package io.github.sherman.bitpacking;

import static io.github.sherman.bitpacking.PreferredVectorSupport.*;
import static jdk.incubator.vector.VectorOperators.*;

import java.util.Arrays;
import jdk.incubator.vector.*;

/**
 * Fallback for 128 integers. Detection and packing are scalar.
 * The generated kernels decode eight rows of 16 interleaved streams using the JVM's preferred vector width.
 * Modes are 0 (plain), 1 (sorted), and 2 (strictly sorted).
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

    private static IntVector tail1(byte[] in, int end) {
        return ByteVector.fromArray(B, in, end - B.length()).rearrange(Shuffles.TAIL1).reinterpretAsInts().and(0xff);
    }

    private static IntVector tail3(byte[] in, int end) {
        return ByteVector.fromArray(B, in, end - B.length()).rearrange(Shuffles.TAIL3).reinterpretAsInts().and(0xffffff);
    }

    // Widths 1–3 have no preceding full word. Never read before the input offset
    // or beyond the last byte, even if the whole block is shorter than a vector.
    private static IntVector shortBlock1(byte[] in, int ip, int i) {
        ByteVector bytes = switch (LANES) {
            case 2 -> ShortVector.broadcast(ShortVector.SPECIES_PREFERRED, (short) SHORT.get(in, ip + i)).reinterpretAsBytes();
            case 4 -> IntVector.broadcast(S, (int) INT.get(in, ip + i)).reinterpretAsBytes();
            case 8 -> LongVector.broadcast(LongVector.SPECIES_PREFERRED, (long) LONG.get(in, ip + i)).reinterpretAsBytes();
            default -> ByteVector.fromArray(B, in, ip, B.indexInRange(0, 16));
        };
        return bytes.rearrange(Shuffles.HEAD1).reinterpretAsInts().and(0xff);
    }

    private static IntVector shortBlock2(byte[] in, int ip, int i) {
        return i == 0 ? head2(in, ip) : tail2(in, ip + (i + LANES) * 2);
    }

    private static IntVector shortBlock3(byte[] in, int ip, int i) {
        if (i != 0) {
            return tail3(in, ip + (i + LANES) * 3);
        }
        ByteVector bytes = B.length() <= 48 ? ByteVector.fromArray(B, in, ip) : ByteVector.fromArray(B, in, ip, B.indexInRange(0, 48));
        return bytes.rearrange(Shuffles.HEAD3).reinterpretAsInts().and(0xffffff);
    }

    // Generated by tools/fallback128/generate.py from here to the end of the class.
    private static void unpackPreferred(byte[] in, int ip, int[] out, int op, int bits) {
        switch (bits) {
            case 1 -> unpack1(in, ip, out, op);
            case 2 -> unpack2(in, ip, out, op);
            case 3 -> unpack3(in, ip, out, op);
            case 4 -> unpack4(in, ip, out, op);
            case 5 -> unpack5(in, ip, out, op);
            case 6 -> unpack6(in, ip, out, op);
            case 7 -> unpack7(in, ip, out, op);
            case 8 -> unpack8(in, ip, out, op);
            case 9 -> unpack9(in, ip, out, op);
            case 10 -> unpack10(in, ip, out, op);
            case 11 -> unpack11(in, ip, out, op);
            case 12 -> unpack12(in, ip, out, op);
            case 13 -> unpack13(in, ip, out, op);
            case 14 -> unpack14(in, ip, out, op);
            case 15 -> unpack15(in, ip, out, op);
            case 16 -> unpack16(in, ip, out, op);
            case 17 -> unpack17(in, ip, out, op);
            case 18 -> unpack18(in, ip, out, op);
            case 19 -> unpack19(in, ip, out, op);
            case 20 -> unpack20(in, ip, out, op);
            case 21 -> unpack21(in, ip, out, op);
            case 22 -> unpack22(in, ip, out, op);
            case 23 -> unpack23(in, ip, out, op);
            case 24 -> unpack24(in, ip, out, op);
            case 25 -> unpack25(in, ip, out, op);
            case 26 -> unpack26(in, ip, out, op);
            case 27 -> unpack27(in, ip, out, op);
            case 28 -> unpack28(in, ip, out, op);
            case 29 -> unpack29(in, ip, out, op);
            case 30 -> unpack30(in, ip, out, op);
            case 31 -> unpack31(in, ip, out, op);
            case 32 -> unpack32(in, ip, out, op);
            default -> throw new IllegalArgumentException("Invalid width");
        }
    }

    private static void unpack1(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = shortBlock1(in, ip, i);
            w0.and(1).intoArray(out, op + i);
            w0.lanewise(LSHR, 1).and(1).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 2).and(1).intoArray(out, op + i + 32);
            w0.lanewise(LSHR, 3).and(1).intoArray(out, op + i + 48);
            w0.lanewise(LSHR, 4).and(1).intoArray(out, op + i + 64);
            w0.lanewise(LSHR, 5).and(1).intoArray(out, op + i + 80);
            w0.lanewise(LSHR, 6).and(1).intoArray(out, op + i + 96);
            w0.lanewise(LSHR, 7).intoArray(out, op + i + 112);
        }
    }

    private static void unpack2(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = shortBlock2(in, ip, i);
            w0.and(3).intoArray(out, op + i);
            w0.lanewise(LSHR, 2).and(3).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 4).and(3).intoArray(out, op + i + 32);
            w0.lanewise(LSHR, 6).and(3).intoArray(out, op + i + 48);
            w0.lanewise(LSHR, 8).and(3).intoArray(out, op + i + 64);
            w0.lanewise(LSHR, 10).and(3).intoArray(out, op + i + 80);
            w0.lanewise(LSHR, 12).and(3).intoArray(out, op + i + 96);
            w0.lanewise(LSHR, 14).intoArray(out, op + i + 112);
        }
    }

    private static void unpack3(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = shortBlock3(in, ip, i);
            w0.and(7).intoArray(out, op + i);
            w0.lanewise(LSHR, 3).and(7).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 6).and(7).intoArray(out, op + i + 32);
            w0.lanewise(LSHR, 9).and(7).intoArray(out, op + i + 48);
            w0.lanewise(LSHR, 12).and(7).intoArray(out, op + i + 64);
            w0.lanewise(LSHR, 15).and(7).intoArray(out, op + i + 80);
            w0.lanewise(LSHR, 18).and(7).intoArray(out, op + i + 96);
            w0.lanewise(LSHR, 21).intoArray(out, op + i + 112);
        }
    }

    private static void unpack4(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(15).intoArray(out, op + i);
            w0.lanewise(LSHR, 4).and(15).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 8).and(15).intoArray(out, op + i + 32);
            w0.lanewise(LSHR, 12).and(15).intoArray(out, op + i + 48);
            w0.lanewise(LSHR, 16).and(15).intoArray(out, op + i + 64);
            w0.lanewise(LSHR, 20).and(15).intoArray(out, op + i + 80);
            w0.lanewise(LSHR, 24).and(15).intoArray(out, op + i + 96);
            w0.lanewise(LSHR, 28).intoArray(out, op + i + 112);
        }
    }

    private static void unpack5(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(31).intoArray(out, op + i);
            w0.lanewise(LSHR, 5).and(31).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 10).and(31).intoArray(out, op + i + 32);
            w0.lanewise(LSHR, 15).and(31).intoArray(out, op + i + 48);
            w0.lanewise(LSHR, 20).and(31).intoArray(out, op + i + 64);
            w0.lanewise(LSHR, 25).and(31).intoArray(out, op + i + 80);
            IntVector w1 = tail1(in, ip + 64 + i + LANES);
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(31).intoArray(out, op + i + 96);
            w1.lanewise(LSHR, 3).intoArray(out, op + i + 112);
        }
    }

    private static void unpack6(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(63).intoArray(out, op + i);
            w0.lanewise(LSHR, 6).and(63).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 12).and(63).intoArray(out, op + i + 32);
            w0.lanewise(LSHR, 18).and(63).intoArray(out, op + i + 48);
            w0.lanewise(LSHR, 24).and(63).intoArray(out, op + i + 64);
            IntVector w1 = tail2(in, ip + 64 + (i + LANES) * 2);
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(63).intoArray(out, op + i + 80);
            w1.lanewise(LSHR, 4).and(63).intoArray(out, op + i + 96);
            w1.lanewise(LSHR, 10).intoArray(out, op + i + 112);
        }
    }

    private static void unpack7(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(127).intoArray(out, op + i);
            w0.lanewise(LSHR, 7).and(127).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 14).and(127).intoArray(out, op + i + 32);
            w0.lanewise(LSHR, 21).and(127).intoArray(out, op + i + 48);
            IntVector w1 = tail3(in, ip + 64 + (i + LANES) * 3);
            w0.lanewise(LSHR, 28).or(w1.lanewise(LSHL, 4)).and(127).intoArray(out, op + i + 64);
            w1.lanewise(LSHR, 3).and(127).intoArray(out, op + i + 80);
            w1.lanewise(LSHR, 10).and(127).intoArray(out, op + i + 96);
            w1.lanewise(LSHR, 17).intoArray(out, op + i + 112);
        }
    }

    private static void unpack8(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(255).intoArray(out, op + i);
            w0.lanewise(LSHR, 8).and(255).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 16).and(255).intoArray(out, op + i + 32);
            w0.lanewise(LSHR, 24).intoArray(out, op + i + 48);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w1.and(255).intoArray(out, op + i + 64);
            w1.lanewise(LSHR, 8).and(255).intoArray(out, op + i + 80);
            w1.lanewise(LSHR, 16).and(255).intoArray(out, op + i + 96);
            w1.lanewise(LSHR, 24).intoArray(out, op + i + 112);
        }
    }

    private static void unpack9(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(511).intoArray(out, op + i);
            w0.lanewise(LSHR, 9).and(511).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 18).and(511).intoArray(out, op + i + 32);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 27).or(w1.lanewise(LSHL, 5)).and(511).intoArray(out, op + i + 48);
            w1.lanewise(LSHR, 4).and(511).intoArray(out, op + i + 64);
            w1.lanewise(LSHR, 13).and(511).intoArray(out, op + i + 80);
            w1.lanewise(LSHR, 22).and(511).intoArray(out, op + i + 96);
            IntVector w2 = tail1(in, ip + 128 + i + LANES);
            w1.lanewise(LSHR, 31).or(w2.lanewise(LSHL, 1)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack10(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(1023).intoArray(out, op + i);
            w0.lanewise(LSHR, 10).and(1023).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 20).and(1023).intoArray(out, op + i + 32);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(1023).intoArray(out, op + i + 48);
            w1.lanewise(LSHR, 8).and(1023).intoArray(out, op + i + 64);
            w1.lanewise(LSHR, 18).and(1023).intoArray(out, op + i + 80);
            IntVector w2 = tail2(in, ip + 128 + (i + LANES) * 2);
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(1023).intoArray(out, op + i + 96);
            w2.lanewise(LSHR, 6).intoArray(out, op + i + 112);
        }
    }

    private static void unpack11(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(2047).intoArray(out, op + i);
            w0.lanewise(LSHR, 11).and(2047).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 22).or(w1.lanewise(LSHL, 10)).and(2047).intoArray(out, op + i + 32);
            w1.lanewise(LSHR, 1).and(2047).intoArray(out, op + i + 48);
            w1.lanewise(LSHR, 12).and(2047).intoArray(out, op + i + 64);
            IntVector w2 = tail3(in, ip + 128 + (i + LANES) * 3);
            w1.lanewise(LSHR, 23).or(w2.lanewise(LSHL, 9)).and(2047).intoArray(out, op + i + 80);
            w2.lanewise(LSHR, 2).and(2047).intoArray(out, op + i + 96);
            w2.lanewise(LSHR, 13).intoArray(out, op + i + 112);
        }
    }

    private static void unpack12(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(4095).intoArray(out, op + i);
            w0.lanewise(LSHR, 12).and(4095).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 24).or(w1.lanewise(LSHL, 8)).and(4095).intoArray(out, op + i + 32);
            w1.lanewise(LSHR, 4).and(4095).intoArray(out, op + i + 48);
            w1.lanewise(LSHR, 16).and(4095).intoArray(out, op + i + 64);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(4095).intoArray(out, op + i + 80);
            w2.lanewise(LSHR, 8).and(4095).intoArray(out, op + i + 96);
            w2.lanewise(LSHR, 20).intoArray(out, op + i + 112);
        }
    }

    private static void unpack13(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(8191).intoArray(out, op + i);
            w0.lanewise(LSHR, 13).and(8191).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 26).or(w1.lanewise(LSHL, 6)).and(8191).intoArray(out, op + i + 32);
            w1.lanewise(LSHR, 7).and(8191).intoArray(out, op + i + 48);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 20).or(w2.lanewise(LSHL, 12)).and(8191).intoArray(out, op + i + 64);
            w2.lanewise(LSHR, 1).and(8191).intoArray(out, op + i + 80);
            w2.lanewise(LSHR, 14).and(8191).intoArray(out, op + i + 96);
            IntVector w3 = tail1(in, ip + 192 + i + LANES);
            w2.lanewise(LSHR, 27).or(w3.lanewise(LSHL, 5)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack14(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(16383).intoArray(out, op + i);
            w0.lanewise(LSHR, 14).and(16383).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 28).or(w1.lanewise(LSHL, 4)).and(16383).intoArray(out, op + i + 32);
            w1.lanewise(LSHR, 10).and(16383).intoArray(out, op + i + 48);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 24).or(w2.lanewise(LSHL, 8)).and(16383).intoArray(out, op + i + 64);
            w2.lanewise(LSHR, 6).and(16383).intoArray(out, op + i + 80);
            IntVector w3 = tail2(in, ip + 192 + (i + LANES) * 2);
            w2.lanewise(LSHR, 20).or(w3.lanewise(LSHL, 12)).and(16383).intoArray(out, op + i + 96);
            w3.lanewise(LSHR, 2).intoArray(out, op + i + 112);
        }
    }

    private static void unpack15(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(32767).intoArray(out, op + i);
            w0.lanewise(LSHR, 15).and(32767).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(32767).intoArray(out, op + i + 32);
            w1.lanewise(LSHR, 13).and(32767).intoArray(out, op + i + 48);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(32767).intoArray(out, op + i + 64);
            w2.lanewise(LSHR, 11).and(32767).intoArray(out, op + i + 80);
            IntVector w3 = tail3(in, ip + 192 + (i + LANES) * 3);
            w2.lanewise(LSHR, 26).or(w3.lanewise(LSHL, 6)).and(32767).intoArray(out, op + i + 96);
            w3.lanewise(LSHR, 9).intoArray(out, op + i + 112);
        }
    }

    private static void unpack16(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(65535).intoArray(out, op + i);
            w0.lanewise(LSHR, 16).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w1.and(65535).intoArray(out, op + i + 32);
            w1.lanewise(LSHR, 16).intoArray(out, op + i + 48);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w2.and(65535).intoArray(out, op + i + 64);
            w2.lanewise(LSHR, 16).intoArray(out, op + i + 80);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w3.and(65535).intoArray(out, op + i + 96);
            w3.lanewise(LSHR, 16).intoArray(out, op + i + 112);
        }
    }

    private static void unpack17(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(131071).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 17).or(w1.lanewise(LSHL, 15)).and(131071).intoArray(out, op + i + 16);
            w1.lanewise(LSHR, 2).and(131071).intoArray(out, op + i + 32);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 19).or(w2.lanewise(LSHL, 13)).and(131071).intoArray(out, op + i + 48);
            w2.lanewise(LSHR, 4).and(131071).intoArray(out, op + i + 64);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 21).or(w3.lanewise(LSHL, 11)).and(131071).intoArray(out, op + i + 80);
            w3.lanewise(LSHR, 6).and(131071).intoArray(out, op + i + 96);
            IntVector w4 = tail1(in, ip + 256 + i + LANES);
            w3.lanewise(LSHR, 23).or(w4.lanewise(LSHL, 9)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack18(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(262143).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 18).or(w1.lanewise(LSHL, 14)).and(262143).intoArray(out, op + i + 16);
            w1.lanewise(LSHR, 4).and(262143).intoArray(out, op + i + 32);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 22).or(w2.lanewise(LSHL, 10)).and(262143).intoArray(out, op + i + 48);
            w2.lanewise(LSHR, 8).and(262143).intoArray(out, op + i + 64);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 26).or(w3.lanewise(LSHL, 6)).and(262143).intoArray(out, op + i + 80);
            w3.lanewise(LSHR, 12).and(262143).intoArray(out, op + i + 96);
            IntVector w4 = tail2(in, ip + 256 + (i + LANES) * 2);
            w3.lanewise(LSHR, 30).or(w4.lanewise(LSHL, 2)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack19(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(524287).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 19).or(w1.lanewise(LSHL, 13)).and(524287).intoArray(out, op + i + 16);
            w1.lanewise(LSHR, 6).and(524287).intoArray(out, op + i + 32);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 25).or(w2.lanewise(LSHL, 7)).and(524287).intoArray(out, op + i + 48);
            w2.lanewise(LSHR, 12).and(524287).intoArray(out, op + i + 64);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 31).or(w3.lanewise(LSHL, 1)).and(524287).intoArray(out, op + i + 80);
            IntVector w4 = tail3(in, ip + 256 + (i + LANES) * 3);
            w3.lanewise(LSHR, 18).or(w4.lanewise(LSHL, 14)).and(524287).intoArray(out, op + i + 96);
            w4.lanewise(LSHR, 5).intoArray(out, op + i + 112);
        }
    }

    private static void unpack20(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(1048575).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 20).or(w1.lanewise(LSHL, 12)).and(1048575).intoArray(out, op + i + 16);
            w1.lanewise(LSHR, 8).and(1048575).intoArray(out, op + i + 32);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(1048575).intoArray(out, op + i + 48);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 16).or(w3.lanewise(LSHL, 16)).and(1048575).intoArray(out, op + i + 64);
            w3.lanewise(LSHR, 4).and(1048575).intoArray(out, op + i + 80);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(1048575).intoArray(out, op + i + 96);
            w4.lanewise(LSHR, 12).intoArray(out, op + i + 112);
        }
    }

    private static void unpack21(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(2097151).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 21).or(w1.lanewise(LSHL, 11)).and(2097151).intoArray(out, op + i + 16);
            w1.lanewise(LSHR, 10).and(2097151).intoArray(out, op + i + 32);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 31).or(w2.lanewise(LSHL, 1)).and(2097151).intoArray(out, op + i + 48);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 20).or(w3.lanewise(LSHL, 12)).and(2097151).intoArray(out, op + i + 64);
            w3.lanewise(LSHR, 9).and(2097151).intoArray(out, op + i + 80);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 30).or(w4.lanewise(LSHL, 2)).and(2097151).intoArray(out, op + i + 96);
            IntVector w5 = tail1(in, ip + 320 + i + LANES);
            w4.lanewise(LSHR, 19).or(w5.lanewise(LSHL, 13)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack22(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(4194303).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 22).or(w1.lanewise(LSHL, 10)).and(4194303).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 12).or(w2.lanewise(LSHL, 20)).and(4194303).intoArray(out, op + i + 32);
            w2.lanewise(LSHR, 2).and(4194303).intoArray(out, op + i + 48);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 24).or(w3.lanewise(LSHL, 8)).and(4194303).intoArray(out, op + i + 64);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 14).or(w4.lanewise(LSHL, 18)).and(4194303).intoArray(out, op + i + 80);
            w4.lanewise(LSHR, 4).and(4194303).intoArray(out, op + i + 96);
            IntVector w5 = tail2(in, ip + 320 + (i + LANES) * 2);
            w4.lanewise(LSHR, 26).or(w5.lanewise(LSHL, 6)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack23(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(8388607).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 23).or(w1.lanewise(LSHL, 9)).and(8388607).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 14).or(w2.lanewise(LSHL, 18)).and(8388607).intoArray(out, op + i + 32);
            w2.lanewise(LSHR, 5).and(8388607).intoArray(out, op + i + 48);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 28).or(w3.lanewise(LSHL, 4)).and(8388607).intoArray(out, op + i + 64);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 19).or(w4.lanewise(LSHL, 13)).and(8388607).intoArray(out, op + i + 80);
            IntVector w5 = tail3(in, ip + 320 + (i + LANES) * 3);
            w4.lanewise(LSHR, 10).or(w5.lanewise(LSHL, 22)).and(8388607).intoArray(out, op + i + 96);
            w5.lanewise(LSHR, 1).intoArray(out, op + i + 112);
        }
    }

    private static void unpack24(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(16777215).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 24).or(w1.lanewise(LSHL, 8)).and(16777215).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 16).or(w2.lanewise(LSHL, 16)).and(16777215).intoArray(out, op + i + 32);
            w2.lanewise(LSHR, 8).intoArray(out, op + i + 48);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w3.and(16777215).intoArray(out, op + i + 64);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(16777215).intoArray(out, op + i + 80);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 16).or(w5.lanewise(LSHL, 16)).and(16777215).intoArray(out, op + i + 96);
            w5.lanewise(LSHR, 8).intoArray(out, op + i + 112);
        }
    }

    private static void unpack25(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(33554431).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 25).or(w1.lanewise(LSHL, 7)).and(33554431).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 18).or(w2.lanewise(LSHL, 14)).and(33554431).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 11).or(w3.lanewise(LSHL, 21)).and(33554431).intoArray(out, op + i + 48);
            w3.lanewise(LSHR, 4).and(33554431).intoArray(out, op + i + 64);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 29).or(w4.lanewise(LSHL, 3)).and(33554431).intoArray(out, op + i + 80);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 22).or(w5.lanewise(LSHL, 10)).and(33554431).intoArray(out, op + i + 96);
            IntVector w6 = tail1(in, ip + 384 + i + LANES);
            w5.lanewise(LSHR, 15).or(w6.lanewise(LSHL, 17)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack26(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(67108863).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 26).or(w1.lanewise(LSHL, 6)).and(67108863).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 20).or(w2.lanewise(LSHL, 12)).and(67108863).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 14).or(w3.lanewise(LSHL, 18)).and(67108863).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 8).or(w4.lanewise(LSHL, 24)).and(67108863).intoArray(out, op + i + 64);
            w4.lanewise(LSHR, 2).and(67108863).intoArray(out, op + i + 80);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 28).or(w5.lanewise(LSHL, 4)).and(67108863).intoArray(out, op + i + 96);
            IntVector w6 = tail2(in, ip + 384 + (i + LANES) * 2);
            w5.lanewise(LSHR, 22).or(w6.lanewise(LSHL, 10)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack27(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(134217727).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 27).or(w1.lanewise(LSHL, 5)).and(134217727).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 22).or(w2.lanewise(LSHL, 10)).and(134217727).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 17).or(w3.lanewise(LSHL, 15)).and(134217727).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 12).or(w4.lanewise(LSHL, 20)).and(134217727).intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 7).or(w5.lanewise(LSHL, 25)).and(134217727).intoArray(out, op + i + 80);
            w5.lanewise(LSHR, 2).and(134217727).intoArray(out, op + i + 96);
            IntVector w6 = tail3(in, ip + 384 + (i + LANES) * 3);
            w5.lanewise(LSHR, 29).or(w6.lanewise(LSHL, 3)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack28(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(268435455).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 28).or(w1.lanewise(LSHL, 4)).and(268435455).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 24).or(w2.lanewise(LSHL, 8)).and(268435455).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 20).or(w3.lanewise(LSHL, 12)).and(268435455).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 16).or(w4.lanewise(LSHL, 16)).and(268435455).intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 12).or(w5.lanewise(LSHL, 20)).and(268435455).intoArray(out, op + i + 80);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384 + i * 4).reinterpretAsInts();
            w5.lanewise(LSHR, 8).or(w6.lanewise(LSHL, 24)).and(268435455).intoArray(out, op + i + 96);
            w6.lanewise(LSHR, 4).intoArray(out, op + i + 112);
        }
    }

    private static void unpack29(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(536870911).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 29).or(w1.lanewise(LSHL, 3)).and(536870911).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 26).or(w2.lanewise(LSHL, 6)).and(536870911).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 23).or(w3.lanewise(LSHL, 9)).and(536870911).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 20).or(w4.lanewise(LSHL, 12)).and(536870911).intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 17).or(w5.lanewise(LSHL, 15)).and(536870911).intoArray(out, op + i + 80);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384 + i * 4).reinterpretAsInts();
            w5.lanewise(LSHR, 14).or(w6.lanewise(LSHL, 18)).and(536870911).intoArray(out, op + i + 96);
            IntVector w7 = tail1(in, ip + 448 + i + LANES);
            w6.lanewise(LSHR, 11).or(w7.lanewise(LSHL, 21)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack30(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(1073741823).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(1073741823).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(1073741823).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 26).or(w3.lanewise(LSHL, 6)).and(1073741823).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(1073741823).intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 22).or(w5.lanewise(LSHL, 10)).and(1073741823).intoArray(out, op + i + 80);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384 + i * 4).reinterpretAsInts();
            w5.lanewise(LSHR, 20).or(w6.lanewise(LSHL, 12)).and(1073741823).intoArray(out, op + i + 96);
            IntVector w7 = tail2(in, ip + 448 + (i + LANES) * 2);
            w6.lanewise(LSHR, 18).or(w7.lanewise(LSHL, 14)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack31(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.and(2147483647).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 31).or(w1.lanewise(LSHL, 1)).and(2147483647).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 30).or(w2.lanewise(LSHL, 2)).and(2147483647).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 29).or(w3.lanewise(LSHL, 3)).and(2147483647).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 28).or(w4.lanewise(LSHL, 4)).and(2147483647).intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 27).or(w5.lanewise(LSHL, 5)).and(2147483647).intoArray(out, op + i + 80);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384 + i * 4).reinterpretAsInts();
            w5.lanewise(LSHR, 26).or(w6.lanewise(LSHL, 6)).and(2147483647).intoArray(out, op + i + 96);
            IntVector w7 = tail3(in, ip + 448 + (i + LANES) * 3);
            w6.lanewise(LSHR, 25).or(w7.lanewise(LSHL, 7)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack32(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(B, in, ip + i * 4).reinterpretAsInts();
            w0.intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(B, in, ip + 64 + i * 4).reinterpretAsInts();
            w1.intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(B, in, ip + 128 + i * 4).reinterpretAsInts();
            w2.intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(B, in, ip + 192 + i * 4).reinterpretAsInts();
            w3.intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(B, in, ip + 256 + i * 4).reinterpretAsInts();
            w4.intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(B, in, ip + 320 + i * 4).reinterpretAsInts();
            w5.intoArray(out, op + i + 80);
            IntVector w6 = ByteVector.fromArray(B, in, ip + 384 + i * 4).reinterpretAsInts();
            w6.intoArray(out, op + i + 96);
            IntVector w7 = ByteVector.fromArray(B, in, ip + 448 + i * 4).reinterpretAsInts();
            w7.intoArray(out, op + i + 112);
        }
    }
}
