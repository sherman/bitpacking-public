package io.github.sherman.bitpacking;

import static io.github.sherman.bitpacking.KernelConfig.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class Block256FallbackTest {
    private static IntStream widths() {
        return IntStream.rangeClosed(1, 32);
    }

    private static void compressByMode(int[] in, int ip, byte[] out, int op, int bits, int mode, int initial) {
        switch (mode) {
            case PLAIN -> Block256Fallback.compress(in, ip, out, op, bits);
            case SORTED -> Block256Fallback.compressSorted(in, ip, out, op, bits, initial);
            case STRICTLY_SORTED -> Block256Fallback.compressStrictlySorted(in, ip, out, op, bits, initial);
            default -> throw new AssertionError(mode);
        }
    }

    private static void decompressByMode(byte[] in, int ip, int[] out, int op, int bits, int mode, int initial) {
        switch (mode) {
            case PLAIN -> Block256Fallback.decompress(in, ip, out, op, bits);
            case SORTED -> Block256Fallback.decompressSorted(in, ip, out, op, bits, initial);
            case STRICTLY_SORTED -> Block256Fallback.decompressStrictlySorted(in, ip, out, op, bits, initial);
            default -> throw new AssertionError(mode);
        }
    }

    @Test
    void loadFencesAreLimitedToEightLaneX86_64() {
        assertTrue(useLoadFences("amd64", 8));
        assertTrue(useLoadFences("x86_64", 8));
        assertFalse(useLoadFences("amd64", 4));
        assertFalse(useLoadFences("amd64", 16));
        assertFalse(useLoadFences("aarch64", 8));
        assertFalse(useLoadFences("arm64", 8));
        assertFalse(useLoadFences("unknown", 8));
    }

    @ParameterizedTest
    @MethodSource("widths")
    void matchesIndependentFieldsForAllModesAndPreservesGuards(int bits) {
        var random = new SplittableRandom(0x71e256L + bits);
        int[] fields = new int[256];
        int mask = -1 >>> (32 - bits);
        for (int i = 0; i < fields.length; i++) {
            // Exercise carry at vector, row and half-block boundaries, including 32-bit wraparound.
            fields[i] = (i & 3) == 3 ? mask : random.nextInt() & mask;
        }
        byte[] expected = new byte[5 + 32 * bits + 3];
        Arrays.fill(expected, (byte) 0xca);
        System.arraycopy(Block256PlainTest.packReference(fields, 0, bits), 0, expected, 5, 32 * bits);
        for (int mode : new int[]{PLAIN, SORTED, STRICTLY_SORTED}) {
            int initial = random.nextInt();
            int previous = initial;
            int[] values = new int[7 + 256 + 2];
            Arrays.fill(values, 0x73511379);
            for (int i = 0; i < fields.length; i++) {
                previous = mode == PLAIN ? fields[i] : previous + fields[i] + (mode == STRICTLY_SORTED ? 1 : 0);
                values[7 + i] = previous;
            }
            int[] original = values.clone();
            byte[] packed = new byte[expected.length];
            Arrays.fill(packed, (byte) 0xca);
            int step = mode == STRICTLY_SORTED ? 1 : 0;
            assertEquals(bits,
                mode == PLAIN ? Block256Fallback.numBits(values, 7) : Block256Fallback.numBitsSorted(values, 7, initial, step));
            compressByMode(values, 7, packed, 5, bits, mode, initial);
            assertArrayEquals(original, values);
            assertArrayEquals(expected, packed);
            int[] decoded = new int[values.length];
            Arrays.fill(decoded, 0x73511379);
            decompressByMode(packed, 5, decoded, 7, bits, mode, initial);
            assertArrayEquals(original, decoded);
            assertArrayEquals(expected, packed);

            // Exercise the scalar path on machines with ordinary vector widths too.
            Arrays.fill(packed, (byte) 0xca);
            Block256Fallback.packStreams(values, 7, packed, 5, bits, mode, initial);
            assertArrayEquals(expected, packed);
        }
    }

    @Test
    void packsEveryStrictFieldValueThroughSixteenBits() {
        int[] values = new int[256];
        int[] fields = new int[256];
        for (int bits = 1; bits <= 16; bits++) {
            int mask = (1 << bits) - 1;
            byte[] packed = new byte[32 * bits];
            for (int base = 0; base <= mask; base += fields.length) {
                // Start at the signed limit to exercise wraparound on the first gap.
                int previous = Integer.MAX_VALUE;
                for (int i = 0; i < fields.length; i++) {
                    fields[i] = (base + i) & mask;
                    previous += fields[i] + 1;
                    values[i] = previous;
                }
                Block256Fallback.compressStrictlySorted(values, 0, packed, 0, bits, Integer.MAX_VALUE);
                assertArrayEquals(Block256PlainTest.packReference(fields, 0, bits), packed, "bits=" + bits + ", base=" + base);
            }
        }
    }

    @Test
    void strictGapsComplementPackedReverseDifferences() {
        int[] values = new int[256];
        int[] reversed = new int[256];
        int previous = Integer.MAX_VALUE;
        for (int i = 0; i < values.length; i++) {
            // Move a single bit through every row. Include wraparound, wide gaps and the short final word.
            int current = previous + (1 << (i % 32)) + 1;
            values[i] = current;
            reversed[i] = previous - current;
            previous = current;
        }
        for (int bits = 1; bits <= 32; bits++) {
            byte[] expected = Block256PlainTest.packReference(reversed, 0, bits);
            for (int i = 0; i < expected.length; i++) {
                expected[i] = (byte) ~expected[i];
            }
            byte[] packed = new byte[expected.length];
            Block256Fallback.compressStrictlySorted(values, 0, packed, 0, bits, Integer.MAX_VALUE);
            assertArrayEquals(expected, packed, "bits=" + bits);
        }
    }

    @Test
    void discardedGapBitsCannotLeakIntoTheNextField() {
        int[] values = new int[256];
        int initial = 37;
        // Put the first discarded bit in every lane, including splits between words and the short tail.
        for (int bits = 1; bits < 32; bits++) {
            byte[] expected = new byte[32 * bits];
            byte[] packed = new byte[expected.length];
            for (int mode : new int[]{SORTED, STRICTLY_SORTED}) {
                for (int position = 0; position < values.length; position++) {
                    int previous = initial;
                    for (int i = 0; i < values.length; i++) {
                        previous += (mode == STRICTLY_SORTED ? 1 : 0) + (i == position ? 1 << bits : 0);
                        values[i] = previous;
                    }
                    Arrays.fill(packed, (byte) 0xca);
                    compressByMode(values, 0, packed, 0, bits, mode, initial);
                    assertArrayEquals(expected, packed, "bits=" + bits + ", mode=" + mode + ", position=" + position);
                    // Exercise the public entry point and the selected backend too.
                    Arrays.fill(packed, (byte) 0xca);
                    if (mode == SORTED) {
                        BitPacker256.compressSorted(initial, values, 0, packed, 0, bits);
                    } else {
                        BitPacker256.compressStrictlySorted(initial, values, 0, packed, 0, bits);
                    }
                    assertArrayEquals(expected, packed, "public bits=" + bits + ", mode=" + mode + ", position=" + position);
                }
            }
        }
    }

    @Test
    void carriesASingleGapFromEveryLaneToTheEndOfTheBlock() {
        int[] gaps = new int[256];
        int[] decoded = new int[256];
        int[] expected = new int[256];
        for (int position = 0; position < gaps.length; position++) {
            gaps[position] = 1;
            byte[] packed = Block256PlainTest.packReference(gaps, 0, 1);
            gaps[position] = 0;
            for (int mode : new int[]{SORTED, STRICTLY_SORTED}) {
                for (int i = 0; i < expected.length; i++) {
                    int base = mode == SORTED ? -1 : i;
                    expected[i] = i < position ? base : base + 1;
                }
                decompressByMode(packed, 0, decoded, 0, 1, mode, -1);
                assertArrayEquals(expected, decoded, "mode=" + mode + ", position=" + position);
            }
        }
    }

    @Test
    void decodesEveryPayloadBitInAnExactBuffer() {
        int[] expected = new int[256];
        int[] actual = new int[256];
        for (int bits = 1; bits <= 32; bits++) {
            byte[] packed = new byte[32 * bits];
            // Walk each physical word in the block, including the final short group at odd widths.
            int offset = 0;
            for (int start = 0; start < 2 * bits; start += 4) {
                int bytes = Math.min(4, 2 * bits - start);
                for (int lane = 0; lane < 16; lane++) {
                    for (int bit = 0; bit < 8 * bytes; bit++) {
                        int position = 8 * start + bit;
                        int index = 16 * (position / bits) + lane;
                        expected[index] = 1 << (position % bits);
                        packed[offset + bit / 8] = (byte) (1 << (bit % 8));
                        Block256Fallback.decompress(packed, 0, actual, 0, bits);
                        assertArrayEquals(expected, actual);
                        Arrays.fill(actual, -1);
                        Block256Fallback.unpackStreams(packed, 0, actual, 0, bits);
                        assertArrayEquals(expected, actual);
                        packed[offset + bit / 8] = 0;
                        expected[index] = 0;
                    }
                    offset += bytes;
                }
            }
        }
    }
}
