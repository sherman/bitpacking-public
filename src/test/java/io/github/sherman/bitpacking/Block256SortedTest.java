package io.github.sherman.bitpacking;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class Block256SortedTest {
    private static IntStream widths() {
        return IntStream.rangeClosed(1, 32);
    }

    @ParameterizedTest
    @MethodSource("widths")
    void matchesPlainEncodingOfScalarDifferences(int bits) {
        var random = new SplittableRandom(0x5711ab57L + bits);
        int size = 32 * bits;
        assertEquals(size, BitPacker256.compressedBlockSize(bits));
        // Move the only width-determining gap across lanes, rows and the 128-value boundary.
        int[] positions = {0, 1, 14, 15, 16, 31, 32, 63, 64, 127, 128, 255};
        for (int trial = 0; trial < positions.length; trial++) {
            int ip = trial % 5, bp = trial % 7, op = trial % 3, extra = trial % 2 * 11;
            int initial = random.nextInt(65536);
            long peak = 1L << (bits - 1);
            int cap = (int) Math.min(peak - 1, (0xffff_ffffL - initial - peak) / 255);
            int[] gaps = new int[256];
            int[] input = random.ints(ip + 256 + extra).toArray();
            int previous = initial;
            for (int i = 0; i < 256; i++) {
                gaps[i] = i == positions[trial] ? (int) peak : random.nextInt(cap + 1);
                previous += gaps[i];
                input[ip + i] = previous;
            }
            int[] original = input.clone();
            byte[] reference = new byte[bp + size + extra];
            Arrays.fill(reference, (byte) 0xca);
            byte[] packed = reference.clone();
            BitPacker256.compress(gaps, 0, reference, bp, bits);
            assertEquals(bits, BitPacker256.numBitsSorted(initial, input, ip));
            assertEquals(size, BitPacker256.compressSorted(initial, input, ip, packed, bp, bits));
            assertArrayEquals(original, input);
            assertArrayEquals(reference, packed);

            int[] expected = new int[op + 256 + extra];
            Arrays.fill(expected, 0x73511379);
            int[] decoded = expected.clone();
            System.arraycopy(original, ip, expected, op, 256);
            assertEquals(size, BitPacker256.decompressSorted(initial, packed, bp, decoded, op, bits));
            assertArrayEquals(reference, packed);
            assertArrayEquals(expected, decoded);
        }
    }

    @Test
    void chainsBlocksAcrossTheUnsignedSignBoundaryAndAllowsRepeats() {
        int[] values = new int[512];
        Arrays.fill(values, 0, 256, Integer.MAX_VALUE);
        Arrays.fill(values, 256, 512, Integer.MIN_VALUE);
        assertEquals(31, BitPacker256.numBitsSorted(values, 0));
        assertEquals(1, BitPacker256.numBitsSorted(values[255], values, 256));
        byte[] packed = new byte[32 * (31 + 1)];
        int pos = BitPacker256.compressSorted(values, 0, packed, 0, 31);
        assertEquals(packed.length, pos + BitPacker256.compressSorted(values[255], values, 256, packed, pos, 1));
        int[] decoded = new int[512];
        assertEquals(pos, BitPacker256.decompressSorted(packed, 0, decoded, 0, 31));
        assertEquals(32, BitPacker256.decompressSorted(decoded[255], packed, pos, decoded, 256, 1));
        assertArrayEquals(values, decoded);
    }

    @Test
    void allZeroDifferencesUseOneBit() {
        int[] values = new int[256];
        Arrays.fill(values, -1);
        assertEquals(32, BitPacker256.numBitsSorted(values, 0));
        assertEquals(1, BitPacker256.numBitsSorted(-1, values, 0));
        byte[] packed = new byte[32];
        Arrays.fill(packed, (byte) 0xff);
        BitPacker256.compressSorted(-1, values, 0, packed, 0, 1);
        assertArrayEquals(new byte[32], packed);
        int[] decoded = new int[256];
        BitPacker256.decompressSorted(-1, packed, 0, decoded, 0, 1);
        assertArrayEquals(values, decoded);
    }

    @ParameterizedTest
    @MethodSource("widths")
    void keepsOnlyLowBitsOfEachDifference(int bits) {
        int[] values = new int[256];
        Arrays.fill(values, 15, 256, -1);
        int[] expected = new int[256];
        Arrays.fill(expected, 15, 256, (int) ((1L << bits) - 1));
        byte[] packed = new byte[32 * bits];
        BitPacker256.compressSorted(values, 0, packed, 0, bits);
        int[] decoded = new int[256];
        BitPacker256.decompressSorted(packed, 0, decoded, 0, bits);
        assertArrayEquals(expected, decoded);
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 33, Integer.MAX_VALUE})
    void rejectsInvalidWidthsBeforeAccessingArrays(int bits) {
        assertThrows(IllegalArgumentException.class, () -> BitPacker256.compressedBlockSize(bits));
        assertThrows(IllegalArgumentException.class, () -> BitPacker256.compressSorted(null, 0, null, 0, bits));
        assertThrows(IllegalArgumentException.class, () -> BitPacker256.decompressSorted(null, 0, null, 0, bits));
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 1, Integer.MAX_VALUE})
    void rejectsInvalidRangesBeforeWriting(int offset) {
        int[] values = new int[BitPacker256.BLOCK_LEN];
        byte[] packed = new byte[BitPacker256.MAX_COMPRESSED_BYTES];
        Arrays.fill(values, -1);
        int[] original = values.clone();
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.numBitsSorted(values, offset));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.compressSorted(values, offset, packed, 0, 32));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.compressSorted(values, 0, packed, offset, 32));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.decompressSorted(packed, offset, values, 0, 32));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.decompressSorted(packed, 0, values, offset, 32));
        assertArrayEquals(original, values);
        assertArrayEquals(new byte[1024], packed);
    }
}
