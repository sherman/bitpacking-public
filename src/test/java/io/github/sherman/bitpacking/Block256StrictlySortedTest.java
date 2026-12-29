package io.github.sherman.bitpacking;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class Block256StrictlySortedTest {
    private static IntStream widths() {
        return IntStream.rangeClosed(1, 32);
    }

    @ParameterizedTest
    @MethodSource("widths")
    void matchesPlainEncodingOfGapsMinusOne(int bits) {
        var random = new SplittableRandom(0x5711ab58L + bits);
        int size = 32 * bits;
        assertEquals(size, BitPacker256.compressedBlockSize(bits));
        // Move the only field requiring this width across vector, loop and half-block boundaries.
        int[] positions = {0, 1, 14, 15, 16, 31, 32, 63, 64, 127, 128, 255};
        for (int trial = 0; trial < positions.length; trial++) {
            int ip = trial % 5, bp = trial % 7, op = trial % 3, extra = trial % 2 * 11;
            int initial = random.nextInt(65536);
            long peak = 1L << (bits - 1);
            int cap = (int) Math.min(peak - 1, (0xffff_ffffL - initial - 256 - peak) / 255);
            int[] fields = new int[256];
            int[] input = random.ints(ip + 256 + extra).toArray();
            int previous = initial;
            for (int i = 0; i < 256; i++) {
                fields[i] = i == positions[trial] ? (int) peak : random.nextInt(cap + 1);
                previous += fields[i] + 1;
                input[ip + i] = previous;
            }
            int[] original = input.clone();
            byte[] expected = new byte[bp + size + extra];
            Arrays.fill(expected, (byte) 0xca);
            byte[] packed = expected.clone();
            BitPacker256.compress(fields, 0, expected, bp, bits);
            assertEquals(bits, BitPacker256.numBitsStrictlySorted(initial, input, ip));
            assertEquals(size, BitPacker256.compressStrictlySorted(initial, input, ip, packed, bp, bits));
            assertArrayEquals(original, input);
            assertArrayEquals(expected, packed);

            int[] values = new int[op + 256 + extra];
            Arrays.fill(values, 0x73511379);
            int[] decoded = values.clone();
            System.arraycopy(original, ip, values, op, 256);
            assertEquals(size, BitPacker256.decompressStrictlySorted(initial, packed, bp, decoded, op, bits));
            assertArrayEquals(expected, packed);
            assertArrayEquals(values, decoded);
        }
    }

    @Test
    void consecutiveValuesStartingAtZeroStoreAllZeros() {
        int[] values = IntStream.range(0, 256).toArray();
        assertEquals(1, BitPacker256.numBitsStrictlySorted(values, 0));
        byte[] packed = new byte[32];
        Arrays.fill(packed, (byte) 0xff);
        assertEquals(32, BitPacker256.compressStrictlySorted(values, 0, packed, 0, 1));
        assertArrayEquals(new byte[32], packed);
        int[] decoded = new int[256];
        assertEquals(32, BitPacker256.decompressStrictlySorted(packed, 0, decoded, 0, 1));
        assertArrayEquals(values, decoded);
    }

    @Test
    void chainsBlocksAcrossTheUnsignedSignBoundary() {
        int[] values = IntStream.range(0, 512).map(i -> Integer.MAX_VALUE - 255 + i).toArray();
        assertEquals(31, BitPacker256.numBitsStrictlySorted(values, 0));
        assertEquals(1, BitPacker256.numBitsStrictlySorted(values[255], values, 256));
        byte[] packed = new byte[32 * (31 + 1)];
        int pos = BitPacker256.compressStrictlySorted(values, 0, packed, 0, 31);
        assertEquals(packed.length, pos + BitPacker256.compressStrictlySorted(values[255], values, 256, packed, pos, 1));
        int[] decoded = new int[512];
        assertEquals(pos, BitPacker256.decompressStrictlySorted(packed, 0, decoded, 0, 31));
        assertEquals(32, BitPacker256.decompressStrictlySorted(decoded[255], packed, pos, decoded, 256, 1));
        assertArrayEquals(values, decoded);
    }

    @ParameterizedTest
    @MethodSource("widths")
    void matchesTwoChainedBlocksOnlyAtWholeWordBoundaries(int bits) {
        int field = 1 << (bits - 1);
        int[] values = IntStream.range(0, 256).map(i -> i < 128 ? i : i + field).toArray();
        byte[] block = new byte[32 * bits];
        byte[] pair = new byte[block.length];
        BitPacker256.compressStrictlySorted(values, 0, block, 0, bits);
        BitPacker128.compressStrictlySorted(values, 0, pair, 0, bits);
        BitPacker128.compressStrictlySorted(values[127], values, 128, pair, 16 * bits, bits);
        assertEquals(bits % 4 == 0, Arrays.equals(block, pair));
    }

    @ParameterizedTest
    @MethodSource("widths")
    void keepsOnlyLowBitsOfEachStoredField(int bits) {
        int field = 0xfedc_ba98;
        int mask = (int) ((1L << bits) - 1);
        int[] values = IntStream.range(0, 256).map(i -> i < 15 ? i : i + field).toArray();
        int[] expected = IntStream.range(0, 256).map(i -> i < 15 ? i : i + (field & mask)).toArray();
        assertEquals(32, BitPacker256.numBitsStrictlySorted(values, 0));
        byte[] packed = new byte[32 * bits];
        BitPacker256.compressStrictlySorted(values, 0, packed, 0, bits);
        int[] decoded = new int[256];
        BitPacker256.decompressStrictlySorted(packed, 0, decoded, 0, bits);
        assertArrayEquals(expected, decoded);
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 33, Integer.MAX_VALUE})
    void rejectsInvalidWidthsBeforeAccessingArrays(int bits) {
        assertThrows(IllegalArgumentException.class, () -> BitPacker256.compressedBlockSize(bits));
        assertThrows(IllegalArgumentException.class, () -> BitPacker256.compressStrictlySorted(null, 0, null, 0, bits));
        assertThrows(IllegalArgumentException.class, () -> BitPacker256.decompressStrictlySorted(null, 0, null, 0, bits));
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 1, Integer.MAX_VALUE})
    void rejectsInvalidRangesBeforeWriting(int offset) {
        int[] values = IntStream.range(0, BitPacker256.BLOCK_LEN).toArray();
        int[] original = values.clone();
        byte[] packed = new byte[BitPacker256.MAX_COMPRESSED_BYTES];
        Arrays.fill(packed, (byte) 0xca);
        byte[] untouched = packed.clone();
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.numBitsStrictlySorted(values, offset));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.compressStrictlySorted(values, offset, packed, 0, 32));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.compressStrictlySorted(values, 0, packed, offset, 32));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.decompressStrictlySorted(packed, offset, values, 0, 32));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.decompressStrictlySorted(packed, 0, values, offset, 32));
        assertArrayEquals(original, values);
        assertArrayEquals(untouched, packed);
    }
}
