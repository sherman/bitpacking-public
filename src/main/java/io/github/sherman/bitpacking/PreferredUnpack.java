package io.github.sherman.bitpacking;

import static jdk.incubator.vector.VectorOperators.*;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import jdk.incubator.vector.*;

/** Decodes the eight rows of a 128-value block in groups of adjacent streams. */
final class PreferredUnpack {
    private PreferredUnpack() {}

    private static final VectorSpecies<Byte> BYTES = ByteVector.SPECIES_PREFERRED;
    private static final VectorSpecies<Integer> INTS = IntVector.SPECIES_PREFERRED;
    private static final int LANES = INTS.length();
    static final boolean FULL_GROUPS = 16 % LANES == 0;

    // Load a full vector ending at the last requested tail byte. Any leading bytes
    // come from earlier in this block and are discarded by the shuffle.
    private static final VectorShuffle<Byte> TAIL1 = expand(1, LANES * 3);
    private static final VectorShuffle<Byte> TAIL2 = expand(2, LANES * 2);
    private static final VectorShuffle<Byte> TAIL3 = expand(3, LANES);
    private static final VectorShuffle<Byte> HEAD1 = expand(1, 0);
    private static final VectorShuffle<Byte> HEAD2 = expand(2, 0);
    private static final VectorShuffle<Byte> HEAD3 = expand(3, 0);

    private static VectorShuffle<Byte> expand(int bytes, int start) {
        // Repeat a byte in the unused positions. The mask below clears them.
        return VectorShuffle.fromOp(BYTES, i -> start + (i / 4) * bytes + (i % 4) % bytes);
    }

    private static IntVector tail1(byte[] in, int end) {
        return ByteVector.fromArray(BYTES, in, end - BYTES.length()).rearrange(TAIL1).reinterpretAsInts().and(0xff);
    }

    static IntVector tail2(byte[] in, int end) {
        return ByteVector.fromArray(BYTES, in, end - BYTES.length()).rearrange(TAIL2).reinterpretAsInts().and(0xffff);
    }

    private static IntVector tail3(byte[] in, int end) {
        return ByteVector.fromArray(BYTES, in, end - BYTES.length()).rearrange(TAIL3).reinterpretAsInts().and(0xffffff);
    }

    // Widths 1–3 have no preceding full word. Never read before the input offset
    // or beyond the last byte, even if the whole block is shorter than a vector.
    private static final VarHandle SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private static IntVector shortBlock1(byte[] in, int ip, int i) {
        ByteVector bytes = switch (LANES) {
            case 2 -> ShortVector.broadcast(ShortVector.SPECIES_PREFERRED, (short) SHORT.get(in, ip + i)).reinterpretAsBytes();
            case 4 -> IntVector.broadcast(INTS, (int) INT.get(in, ip + i)).reinterpretAsBytes();
            case 8 -> LongVector.broadcast(LongVector.SPECIES_PREFERRED, (long) LONG.get(in, ip + i)).reinterpretAsBytes();
            default -> ByteVector.fromArray(BYTES, in, ip, BYTES.indexInRange(0, 16));
        };
        return bytes.rearrange(HEAD1).reinterpretAsInts().and(0xff);
    }

    private static IntVector shortBlock2(byte[] in, int ip, int i) {
        return i == 0 ? head2(in, ip) : tail2(in, ip + (i + LANES) * 2);
    }

    static IntVector head2(byte[] in, int ip) {
        ByteVector bytes = BYTES.length() <= 32
            ? ByteVector.fromArray(BYTES, in, ip)
            : ByteVector.fromArray(BYTES, in, ip, BYTES.indexInRange(0, 32));
        return bytes.rearrange(HEAD2).reinterpretAsInts().and(0xffff);
    }

    private static IntVector shortBlock3(byte[] in, int ip, int i) {
        if (i != 0) {
            return tail3(in, ip + (i + LANES) * 3);
        }
        ByteVector bytes = BYTES.length() <= 48
            ? ByteVector.fromArray(BYTES, in, ip)
            : ByteVector.fromArray(BYTES, in, ip, BYTES.indexInRange(0, 48));
        return bytes.rearrange(HEAD3).reinterpretAsInts().and(0xffffff);
    }

    private static final VectorShuffle<Integer> LAST = VectorShuffle.fromOp(INTS, i -> LANES - 1);
    private static final VectorShuffle<Integer> BACK2 = previousPair(2);
    private static final VectorShuffle<Integer> BACK4 = previousPair(4);
    private static final VectorShuffle<Integer> BACK8 = previousPair(8);
    private static final VectorMask<Integer> FROM2 = VectorMask.fromLong(INTS, -1L << 2);
    private static final VectorMask<Integer> FROM4 = VectorMask.fromLong(INTS, -1L << 4);
    private static final VectorMask<Integer> FROM8 = VectorMask.fromLong(INTS, -1L << 8);

    private static VectorShuffle<Integer> previousPair(int distance) {
        return VectorShuffle.fromOp(INTS, i -> Math.max(0, (i / 2) * 2 + 1 - distance));
    }

    private static IntVector prefix(IntVector v) {
        // Each odd lane first holds its pair's sum. Double the span at each step.
        v = v.add(v.reinterpretAsLongs().lanewise(LSHL, 32).reinterpretAsInts());
        v = v.add(v.rearrange(BACK2, FROM2));
        v = v.add(v.rearrange(BACK4, FROM4));
        if (LANES == 16) {
            v = v.add(v.rearrange(BACK8, FROM8));
        }
        return v;
    }

    // The stored differences are in output order. Strict deltas need one extra unit per value.
    static void restore(int[] out, int op, int initial, int step, int length) {
        if (!FULL_GROUPS || LANES <= 4) {
            restoreScalar(out, op, initial, step, length);
            return;
        }
        // Sum four independent groups of deltas, then apply their starting values in order.
        IntVector carry = IntVector.broadcast(INTS, initial);
        for (int i = op; i < op + length; i += 4 * LANES) {
            IntVector a = prefix(IntVector.fromArray(INTS, out, i).add(step));
            IntVector b = prefix(IntVector.fromArray(INTS, out, i + LANES).add(step));
            IntVector c = prefix(IntVector.fromArray(INTS, out, i + 2 * LANES).add(step));
            IntVector d = prefix(IntVector.fromArray(INTS, out, i + 3 * LANES).add(step));
            a.add(carry).intoArray(out, i);
            carry = carry.add(a.rearrange(LAST));
            b.add(carry).intoArray(out, i + LANES);
            carry = carry.add(b.rearrange(LAST));
            c.add(carry).intoArray(out, i + 2 * LANES);
            carry = carry.add(c.rearrange(LAST));
            d.add(carry).intoArray(out, i + 3 * LANES);
            carry = carry.add(d.rearrange(LAST));
        }
    }

    private static void restoreScalar(int[] out, int op, int initial, int step, int length) {
        // Four scalar partial sums cost less than the shuffles on narrow vectors.
        for (int i = op; i < op + length; i += 4) {
            int a = out[i];
            int b = a + out[i + 1];
            int c = b + out[i + 2];
            int d = c + out[i + 3];
            out[i] = initial + a + step;
            out[i + 1] = initial + b + 2 * step;
            out[i + 2] = initial + c + 3 * step;
            out[i + 3] = initial + d + 4 * step;
            initial = out[i + 3];
        }
    }

    // Generated by tools/fallback128/generate.py from here to the end of the class.
    static void unpack(byte[] in, int ip, int[] out, int op, int bits) {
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
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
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
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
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
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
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
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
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
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(255).intoArray(out, op + i);
            w0.lanewise(LSHR, 8).and(255).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 16).and(255).intoArray(out, op + i + 32);
            w0.lanewise(LSHR, 24).intoArray(out, op + i + 48);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w1.and(255).intoArray(out, op + i + 64);
            w1.lanewise(LSHR, 8).and(255).intoArray(out, op + i + 80);
            w1.lanewise(LSHR, 16).and(255).intoArray(out, op + i + 96);
            w1.lanewise(LSHR, 24).intoArray(out, op + i + 112);
        }
    }

    private static void unpack9(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(511).intoArray(out, op + i);
            w0.lanewise(LSHR, 9).and(511).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 18).and(511).intoArray(out, op + i + 32);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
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
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(1023).intoArray(out, op + i);
            w0.lanewise(LSHR, 10).and(1023).intoArray(out, op + i + 16);
            w0.lanewise(LSHR, 20).and(1023).intoArray(out, op + i + 32);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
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
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(2047).intoArray(out, op + i);
            w0.lanewise(LSHR, 11).and(2047).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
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
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(4095).intoArray(out, op + i);
            w0.lanewise(LSHR, 12).and(4095).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 24).or(w1.lanewise(LSHL, 8)).and(4095).intoArray(out, op + i + 32);
            w1.lanewise(LSHR, 4).and(4095).intoArray(out, op + i + 48);
            w1.lanewise(LSHR, 16).and(4095).intoArray(out, op + i + 64);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(4095).intoArray(out, op + i + 80);
            w2.lanewise(LSHR, 8).and(4095).intoArray(out, op + i + 96);
            w2.lanewise(LSHR, 20).intoArray(out, op + i + 112);
        }
    }

    private static void unpack13(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(8191).intoArray(out, op + i);
            w0.lanewise(LSHR, 13).and(8191).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 26).or(w1.lanewise(LSHL, 6)).and(8191).intoArray(out, op + i + 32);
            w1.lanewise(LSHR, 7).and(8191).intoArray(out, op + i + 48);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 20).or(w2.lanewise(LSHL, 12)).and(8191).intoArray(out, op + i + 64);
            w2.lanewise(LSHR, 1).and(8191).intoArray(out, op + i + 80);
            w2.lanewise(LSHR, 14).and(8191).intoArray(out, op + i + 96);
            IntVector w3 = tail1(in, ip + 192 + i + LANES);
            w2.lanewise(LSHR, 27).or(w3.lanewise(LSHL, 5)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack14(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(16383).intoArray(out, op + i);
            w0.lanewise(LSHR, 14).and(16383).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 28).or(w1.lanewise(LSHL, 4)).and(16383).intoArray(out, op + i + 32);
            w1.lanewise(LSHR, 10).and(16383).intoArray(out, op + i + 48);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 24).or(w2.lanewise(LSHL, 8)).and(16383).intoArray(out, op + i + 64);
            w2.lanewise(LSHR, 6).and(16383).intoArray(out, op + i + 80);
            IntVector w3 = tail2(in, ip + 192 + (i + LANES) * 2);
            w2.lanewise(LSHR, 20).or(w3.lanewise(LSHL, 12)).and(16383).intoArray(out, op + i + 96);
            w3.lanewise(LSHR, 2).intoArray(out, op + i + 112);
        }
    }

    private static void unpack15(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(32767).intoArray(out, op + i);
            w0.lanewise(LSHR, 15).and(32767).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(32767).intoArray(out, op + i + 32);
            w1.lanewise(LSHR, 13).and(32767).intoArray(out, op + i + 48);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(32767).intoArray(out, op + i + 64);
            w2.lanewise(LSHR, 11).and(32767).intoArray(out, op + i + 80);
            IntVector w3 = tail3(in, ip + 192 + (i + LANES) * 3);
            w2.lanewise(LSHR, 26).or(w3.lanewise(LSHL, 6)).and(32767).intoArray(out, op + i + 96);
            w3.lanewise(LSHR, 9).intoArray(out, op + i + 112);
        }
    }

    private static void unpack16(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(65535).intoArray(out, op + i);
            w0.lanewise(LSHR, 16).intoArray(out, op + i + 16);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w1.and(65535).intoArray(out, op + i + 32);
            w1.lanewise(LSHR, 16).intoArray(out, op + i + 48);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w2.and(65535).intoArray(out, op + i + 64);
            w2.lanewise(LSHR, 16).intoArray(out, op + i + 80);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w3.and(65535).intoArray(out, op + i + 96);
            w3.lanewise(LSHR, 16).intoArray(out, op + i + 112);
        }
    }

    private static void unpack17(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(131071).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 17).or(w1.lanewise(LSHL, 15)).and(131071).intoArray(out, op + i + 16);
            w1.lanewise(LSHR, 2).and(131071).intoArray(out, op + i + 32);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 19).or(w2.lanewise(LSHL, 13)).and(131071).intoArray(out, op + i + 48);
            w2.lanewise(LSHR, 4).and(131071).intoArray(out, op + i + 64);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 21).or(w3.lanewise(LSHL, 11)).and(131071).intoArray(out, op + i + 80);
            w3.lanewise(LSHR, 6).and(131071).intoArray(out, op + i + 96);
            IntVector w4 = tail1(in, ip + 256 + i + LANES);
            w3.lanewise(LSHR, 23).or(w4.lanewise(LSHL, 9)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack18(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(262143).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 18).or(w1.lanewise(LSHL, 14)).and(262143).intoArray(out, op + i + 16);
            w1.lanewise(LSHR, 4).and(262143).intoArray(out, op + i + 32);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 22).or(w2.lanewise(LSHL, 10)).and(262143).intoArray(out, op + i + 48);
            w2.lanewise(LSHR, 8).and(262143).intoArray(out, op + i + 64);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 26).or(w3.lanewise(LSHL, 6)).and(262143).intoArray(out, op + i + 80);
            w3.lanewise(LSHR, 12).and(262143).intoArray(out, op + i + 96);
            IntVector w4 = tail2(in, ip + 256 + (i + LANES) * 2);
            w3.lanewise(LSHR, 30).or(w4.lanewise(LSHL, 2)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack19(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(524287).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 19).or(w1.lanewise(LSHL, 13)).and(524287).intoArray(out, op + i + 16);
            w1.lanewise(LSHR, 6).and(524287).intoArray(out, op + i + 32);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 25).or(w2.lanewise(LSHL, 7)).and(524287).intoArray(out, op + i + 48);
            w2.lanewise(LSHR, 12).and(524287).intoArray(out, op + i + 64);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 31).or(w3.lanewise(LSHL, 1)).and(524287).intoArray(out, op + i + 80);
            IntVector w4 = tail3(in, ip + 256 + (i + LANES) * 3);
            w3.lanewise(LSHR, 18).or(w4.lanewise(LSHL, 14)).and(524287).intoArray(out, op + i + 96);
            w4.lanewise(LSHR, 5).intoArray(out, op + i + 112);
        }
    }

    private static void unpack20(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(1048575).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 20).or(w1.lanewise(LSHL, 12)).and(1048575).intoArray(out, op + i + 16);
            w1.lanewise(LSHR, 8).and(1048575).intoArray(out, op + i + 32);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(1048575).intoArray(out, op + i + 48);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 16).or(w3.lanewise(LSHL, 16)).and(1048575).intoArray(out, op + i + 64);
            w3.lanewise(LSHR, 4).and(1048575).intoArray(out, op + i + 80);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(1048575).intoArray(out, op + i + 96);
            w4.lanewise(LSHR, 12).intoArray(out, op + i + 112);
        }
    }

    private static void unpack21(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(2097151).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 21).or(w1.lanewise(LSHL, 11)).and(2097151).intoArray(out, op + i + 16);
            w1.lanewise(LSHR, 10).and(2097151).intoArray(out, op + i + 32);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 31).or(w2.lanewise(LSHL, 1)).and(2097151).intoArray(out, op + i + 48);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 20).or(w3.lanewise(LSHL, 12)).and(2097151).intoArray(out, op + i + 64);
            w3.lanewise(LSHR, 9).and(2097151).intoArray(out, op + i + 80);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 30).or(w4.lanewise(LSHL, 2)).and(2097151).intoArray(out, op + i + 96);
            IntVector w5 = tail1(in, ip + 320 + i + LANES);
            w4.lanewise(LSHR, 19).or(w5.lanewise(LSHL, 13)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack22(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(4194303).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 22).or(w1.lanewise(LSHL, 10)).and(4194303).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 12).or(w2.lanewise(LSHL, 20)).and(4194303).intoArray(out, op + i + 32);
            w2.lanewise(LSHR, 2).and(4194303).intoArray(out, op + i + 48);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 24).or(w3.lanewise(LSHL, 8)).and(4194303).intoArray(out, op + i + 64);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 14).or(w4.lanewise(LSHL, 18)).and(4194303).intoArray(out, op + i + 80);
            w4.lanewise(LSHR, 4).and(4194303).intoArray(out, op + i + 96);
            IntVector w5 = tail2(in, ip + 320 + (i + LANES) * 2);
            w4.lanewise(LSHR, 26).or(w5.lanewise(LSHL, 6)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack23(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(8388607).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 23).or(w1.lanewise(LSHL, 9)).and(8388607).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 14).or(w2.lanewise(LSHL, 18)).and(8388607).intoArray(out, op + i + 32);
            w2.lanewise(LSHR, 5).and(8388607).intoArray(out, op + i + 48);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 28).or(w3.lanewise(LSHL, 4)).and(8388607).intoArray(out, op + i + 64);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 19).or(w4.lanewise(LSHL, 13)).and(8388607).intoArray(out, op + i + 80);
            IntVector w5 = tail3(in, ip + 320 + (i + LANES) * 3);
            w4.lanewise(LSHR, 10).or(w5.lanewise(LSHL, 22)).and(8388607).intoArray(out, op + i + 96);
            w5.lanewise(LSHR, 1).intoArray(out, op + i + 112);
        }
    }

    private static void unpack24(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(16777215).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 24).or(w1.lanewise(LSHL, 8)).and(16777215).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 16).or(w2.lanewise(LSHL, 16)).and(16777215).intoArray(out, op + i + 32);
            w2.lanewise(LSHR, 8).intoArray(out, op + i + 48);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w3.and(16777215).intoArray(out, op + i + 64);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(16777215).intoArray(out, op + i + 80);
            IntVector w5 = ByteVector.fromArray(BYTES, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 16).or(w5.lanewise(LSHL, 16)).and(16777215).intoArray(out, op + i + 96);
            w5.lanewise(LSHR, 8).intoArray(out, op + i + 112);
        }
    }

    private static void unpack25(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(33554431).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 25).or(w1.lanewise(LSHL, 7)).and(33554431).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 18).or(w2.lanewise(LSHL, 14)).and(33554431).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 11).or(w3.lanewise(LSHL, 21)).and(33554431).intoArray(out, op + i + 48);
            w3.lanewise(LSHR, 4).and(33554431).intoArray(out, op + i + 64);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 29).or(w4.lanewise(LSHL, 3)).and(33554431).intoArray(out, op + i + 80);
            IntVector w5 = ByteVector.fromArray(BYTES, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 22).or(w5.lanewise(LSHL, 10)).and(33554431).intoArray(out, op + i + 96);
            IntVector w6 = tail1(in, ip + 384 + i + LANES);
            w5.lanewise(LSHR, 15).or(w6.lanewise(LSHL, 17)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack26(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(67108863).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 26).or(w1.lanewise(LSHL, 6)).and(67108863).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 20).or(w2.lanewise(LSHL, 12)).and(67108863).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 14).or(w3.lanewise(LSHL, 18)).and(67108863).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 8).or(w4.lanewise(LSHL, 24)).and(67108863).intoArray(out, op + i + 64);
            w4.lanewise(LSHR, 2).and(67108863).intoArray(out, op + i + 80);
            IntVector w5 = ByteVector.fromArray(BYTES, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 28).or(w5.lanewise(LSHL, 4)).and(67108863).intoArray(out, op + i + 96);
            IntVector w6 = tail2(in, ip + 384 + (i + LANES) * 2);
            w5.lanewise(LSHR, 22).or(w6.lanewise(LSHL, 10)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack27(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(134217727).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 27).or(w1.lanewise(LSHL, 5)).and(134217727).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 22).or(w2.lanewise(LSHL, 10)).and(134217727).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 17).or(w3.lanewise(LSHL, 15)).and(134217727).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 12).or(w4.lanewise(LSHL, 20)).and(134217727).intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(BYTES, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 7).or(w5.lanewise(LSHL, 25)).and(134217727).intoArray(out, op + i + 80);
            w5.lanewise(LSHR, 2).and(134217727).intoArray(out, op + i + 96);
            IntVector w6 = tail3(in, ip + 384 + (i + LANES) * 3);
            w5.lanewise(LSHR, 29).or(w6.lanewise(LSHL, 3)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack28(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(268435455).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 28).or(w1.lanewise(LSHL, 4)).and(268435455).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 24).or(w2.lanewise(LSHL, 8)).and(268435455).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 20).or(w3.lanewise(LSHL, 12)).and(268435455).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 16).or(w4.lanewise(LSHL, 16)).and(268435455).intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(BYTES, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 12).or(w5.lanewise(LSHL, 20)).and(268435455).intoArray(out, op + i + 80);
            IntVector w6 = ByteVector.fromArray(BYTES, in, ip + 384 + i * 4).reinterpretAsInts();
            w5.lanewise(LSHR, 8).or(w6.lanewise(LSHL, 24)).and(268435455).intoArray(out, op + i + 96);
            w6.lanewise(LSHR, 4).intoArray(out, op + i + 112);
        }
    }

    private static void unpack29(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(536870911).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 29).or(w1.lanewise(LSHL, 3)).and(536870911).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 26).or(w2.lanewise(LSHL, 6)).and(536870911).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 23).or(w3.lanewise(LSHL, 9)).and(536870911).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 20).or(w4.lanewise(LSHL, 12)).and(536870911).intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(BYTES, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 17).or(w5.lanewise(LSHL, 15)).and(536870911).intoArray(out, op + i + 80);
            IntVector w6 = ByteVector.fromArray(BYTES, in, ip + 384 + i * 4).reinterpretAsInts();
            w5.lanewise(LSHR, 14).or(w6.lanewise(LSHL, 18)).and(536870911).intoArray(out, op + i + 96);
            IntVector w7 = tail1(in, ip + 448 + i + LANES);
            w6.lanewise(LSHR, 11).or(w7.lanewise(LSHL, 21)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack30(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(1073741823).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 30).or(w1.lanewise(LSHL, 2)).and(1073741823).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 28).or(w2.lanewise(LSHL, 4)).and(1073741823).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 26).or(w3.lanewise(LSHL, 6)).and(1073741823).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 24).or(w4.lanewise(LSHL, 8)).and(1073741823).intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(BYTES, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 22).or(w5.lanewise(LSHL, 10)).and(1073741823).intoArray(out, op + i + 80);
            IntVector w6 = ByteVector.fromArray(BYTES, in, ip + 384 + i * 4).reinterpretAsInts();
            w5.lanewise(LSHR, 20).or(w6.lanewise(LSHL, 12)).and(1073741823).intoArray(out, op + i + 96);
            IntVector w7 = tail2(in, ip + 448 + (i + LANES) * 2);
            w6.lanewise(LSHR, 18).or(w7.lanewise(LSHL, 14)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack31(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.and(2147483647).intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w0.lanewise(LSHR, 31).or(w1.lanewise(LSHL, 1)).and(2147483647).intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w1.lanewise(LSHR, 30).or(w2.lanewise(LSHL, 2)).and(2147483647).intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w2.lanewise(LSHR, 29).or(w3.lanewise(LSHL, 3)).and(2147483647).intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w3.lanewise(LSHR, 28).or(w4.lanewise(LSHL, 4)).and(2147483647).intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(BYTES, in, ip + 320 + i * 4).reinterpretAsInts();
            w4.lanewise(LSHR, 27).or(w5.lanewise(LSHL, 5)).and(2147483647).intoArray(out, op + i + 80);
            IntVector w6 = ByteVector.fromArray(BYTES, in, ip + 384 + i * 4).reinterpretAsInts();
            w5.lanewise(LSHR, 26).or(w6.lanewise(LSHL, 6)).and(2147483647).intoArray(out, op + i + 96);
            IntVector w7 = tail3(in, ip + 448 + (i + LANES) * 3);
            w6.lanewise(LSHR, 25).or(w7.lanewise(LSHL, 7)).intoArray(out, op + i + 112);
        }
    }

    private static void unpack32(byte[] in, int ip, int[] out, int op) {
        for (int i = 0; i < 16; i += LANES) {
            IntVector w0 = ByteVector.fromArray(BYTES, in, ip + i * 4).reinterpretAsInts();
            w0.intoArray(out, op + i);
            IntVector w1 = ByteVector.fromArray(BYTES, in, ip + 64 + i * 4).reinterpretAsInts();
            w1.intoArray(out, op + i + 16);
            IntVector w2 = ByteVector.fromArray(BYTES, in, ip + 128 + i * 4).reinterpretAsInts();
            w2.intoArray(out, op + i + 32);
            IntVector w3 = ByteVector.fromArray(BYTES, in, ip + 192 + i * 4).reinterpretAsInts();
            w3.intoArray(out, op + i + 48);
            IntVector w4 = ByteVector.fromArray(BYTES, in, ip + 256 + i * 4).reinterpretAsInts();
            w4.intoArray(out, op + i + 64);
            IntVector w5 = ByteVector.fromArray(BYTES, in, ip + 320 + i * 4).reinterpretAsInts();
            w5.intoArray(out, op + i + 80);
            IntVector w6 = ByteVector.fromArray(BYTES, in, ip + 384 + i * 4).reinterpretAsInts();
            w6.intoArray(out, op + i + 96);
            IntVector w7 = ByteVector.fromArray(BYTES, in, ip + 448 + i * 4).reinterpretAsInts();
            w7.intoArray(out, op + i + 112);
        }
    }
}
