package io.github.sherman.bitpacking;

import static jdk.incubator.vector.VectorOperators.LSHL;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import jdk.incubator.vector.*;

/**
 * Shared operations for the 16 interleaved streams in {@link Block128Fallback} and {@link Block256Fallback}.
 * The generic unpackers share the preferred vector species and 16-bit tail loads.
 * Sorted modes reconstruct values from deltas in the output array.
 */
final class PreferredVectorSupport {
    private PreferredVectorSupport() {}

    static final VectorSpecies<Byte> B = ByteVector.SPECIES_PREFERRED;
    static final VectorSpecies<Integer> S = IntVector.SPECIES_PREFERRED;
    static final int LANES = S.length();
    static final boolean FULL_GROUPS = 16 % LANES == 0;

    static final VarHandle SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private static final VectorShuffle<Byte> HEAD2 = expand(2, 0);
    private static final VectorShuffle<Byte> TAIL2 = expand(2, LANES * 2);

    static VectorShuffle<Byte> expand(int bytes, int start) {
        // Repeat a byte in the unused positions. The caller's mask clears them.
        return VectorShuffle.fromOp(B, i -> start + (i / 4) * bytes + (i % 4) % bytes);
    }

    // A block with only a 16-bit word per stream may be shorter than a vector.
    static IntVector head2(byte[] in, int ip) {
        ByteVector bytes = B.length() <= 32 ? ByteVector.fromArray(B, in, ip) : ByteVector.fromArray(B, in, ip, B.indexInRange(0, 32));
        return bytes.rearrange(HEAD2).reinterpretAsInts().and(0xffff);
    }

    // Load a full vector ending at the last requested tail byte. Any leading bytes
    // come from earlier in this block and are discarded by the shuffle.
    static IntVector tail2(byte[] in, int end) {
        return ByteVector.fromArray(B, in, end - B.length()).rearrange(TAIL2).reinterpretAsInts().and(0xffff);
    }

    private static final VectorShuffle<Integer> LAST = VectorShuffle.fromOp(S, i -> LANES - 1);
    private static final VectorShuffle<Integer> BACK2 = previousPair(2);
    private static final VectorShuffle<Integer> BACK4 = previousPair(4);
    private static final VectorShuffle<Integer> BACK8 = previousPair(8);
    private static final VectorMask<Integer> FROM2 = VectorMask.fromLong(S, -1L << 2);
    private static final VectorMask<Integer> FROM4 = VectorMask.fromLong(S, -1L << 4);
    private static final VectorMask<Integer> FROM8 = VectorMask.fromLong(S, -1L << 8);
    // Expand once so the eight-lane scan clears unused lanes with integer ANDs.
    private static final Vector<Integer> MASK2 = FROM2.toVector();
    private static final Vector<Integer> MASK4 = FROM4.toVector();

    private static VectorShuffle<Integer> previousPair(int distance) {
        return VectorShuffle.fromOp(S, i -> Math.max(0, (i / 2) * 2 + 1 - distance));
    }

    private static IntVector prefix8(IntVector v) {
        v = v.add(v.reinterpretAsLongs().lanewise(LSHL, 32).reinterpretAsInts());
        v = v.add(v.rearrange(BACK2).and(MASK2));
        return v.add(v.rearrange(BACK4).and(MASK4));
    }

    static void restore256(int[] out, int op, int initial, int step) {
        if (LANES != 8) {
            restore(out, op, initial, step, Block256Plain.BLOCK_LEN);
            return;
        }
        // Keep the lane index in a register. A separate per-vector carry helper
        // can prevent HotSpot from eliminating the temporary vector objects.
        IntVector last = IntVector.broadcast(S, LANES - 1);
        IntVector carry = IntVector.broadcast(S, initial);
        for (int i = op; i < op + Block256Plain.BLOCK_LEN; i += 4 * LANES) {
            IntVector a = prefix8(IntVector.fromArray(S, out, i).add(step));
            IntVector b = prefix8(IntVector.fromArray(S, out, i + LANES).add(step));
            IntVector c = prefix8(IntVector.fromArray(S, out, i + 2 * LANES).add(step));
            IntVector d = prefix8(IntVector.fromArray(S, out, i + 3 * LANES).add(step));
            a.add(carry).intoArray(out, i);
            carry = carry.add(last.selectFrom(a));
            b.add(carry).intoArray(out, i + LANES);
            carry = carry.add(last.selectFrom(b));
            c.add(carry).intoArray(out, i + 2 * LANES);
            carry = carry.add(last.selectFrom(c));
            d.add(carry).intoArray(out, i + 3 * LANES);
            carry = carry.add(last.selectFrom(d));
        }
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
        IntVector carry = IntVector.broadcast(S, initial);
        for (int i = op; i < op + length; i += 4 * LANES) {
            IntVector a = prefix(IntVector.fromArray(S, out, i).add(step));
            IntVector b = prefix(IntVector.fromArray(S, out, i + LANES).add(step));
            IntVector c = prefix(IntVector.fromArray(S, out, i + 2 * LANES).add(step));
            IntVector d = prefix(IntVector.fromArray(S, out, i + 3 * LANES).add(step));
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
}
