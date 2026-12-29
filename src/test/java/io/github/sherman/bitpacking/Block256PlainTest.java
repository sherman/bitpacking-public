package io.github.sherman.bitpacking;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.stream.IntStream;
import jdk.incubator.vector.IntVector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class Block256PlainTest {
    private static final boolean CHECKS_WHOLE_BLOCK = IntVector.SPECIES_PREFERRED.length() != 8
        || Block256Plain.class.desiredAssertionStatus();

    private static IntStream widths() {
        return IntStream.rangeClosed(1, 32);
    }

    // Address field bits individually so the oracle does not share the kernel's shifts or grouping.
    static byte[] packReference(int[] values, int offset, int bits) {
        byte[] bytes = new byte[32 * bits];
        for (int i = 0; i < 256; i++) {
            for (int j = 0; j < bits; j++) {
                int position = i / 16 * bits + j;
                int word = position / 32;
                int stride = Math.min(32, 16 * bits - word * 32);
                int bit = word * 512 + i % 16 * stride + position % 32;
                bytes[bit / 8] |= (byte) (((values[offset + i] >>> j) & 1) << (bit % 8));
            }
        }
        return bytes;
    }

    @ParameterizedTest
    @MethodSource("widths")
    void matchesBitLayoutAndPreservesSurroundingData(int bits) {
        var random = new SplittableRandom(0x5711ab56L + bits);
        int size = 32 * bits;
        int mask = (int) ((1L << bits) - 1);
        assertEquals(size, BitPacker256.compressedBlockSize(bits));
        for (int trial = 0; trial < 12; trial++) {
            int ip = trial % 5, bp = trial % 7, op = trial % 3, extra = trial % 2 * 11;
            int[] input = random.ints(ip + 256 + extra).toArray();
            int[] expected = new int[op + 256 + extra];
            Arrays.fill(expected, 0x73511379);
            int[] decoded = expected.clone();
            for (int i = 0; i < 256; i++) {
                expected[op + i] = input[ip + i] & mask;
            }
            int[] original = input.clone();
            byte[] reference = new byte[bp + size + extra];
            Arrays.fill(reference, (byte) 0xca);
            byte[] packed = reference.clone();
            System.arraycopy(packReference(input, ip, bits), 0, reference, bp, size);
            assertEquals(size, BitPacker256.compress(input, ip, packed, bp, bits));
            assertArrayEquals(original, input);
            assertArrayEquals(reference, packed);
            assertEquals(size, BitPacker256.decompress(packed, bp, decoded, op, bits));
            assertArrayEquals(reference, packed);
            assertArrayEquals(expected, decoded);
        }
    }

    @ParameterizedTest
    @MethodSource("widths")
    void detectsUnsignedWidthAndChecksTheBoundaryBetweenHalves(int bits) {
        int[] values = new int[258];
        values[0] = values[257] = -1;
        assertEquals(1, BitPacker256.numBits(values, 1));
        values[256] = 1 << (bits - 1);
        assertEquals(bits, BitPacker256.numBits(values, 1));
        values[129] = 1;
        byte[] nativeBlock = new byte[32 * bits];
        byte[] pair = new byte[nativeBlock.length];
        BitPacker256.compress(values, 1, nativeBlock, 0, bits);
        BitPacker128.compress(values, 1, pair, 0, bits);
        BitPacker128.compress(values, 129, pair, 16 * bits, bits);
        assertEquals(bits % 4 == 0, Arrays.equals(nativeBlock, pair));
    }

    @Test
    void sevenBitFieldStraddlesTwoWordGroups() {
        int[] input = new int[256];
        input[128] = 85;
        input[144] = 91;
        byte[] expected = new byte[224];
        expected[67] = (byte) 0xd5;
        expected[128] = 0x2d;
        byte[] packed = new byte[224];
        BitPacker256.compress(input, 0, packed, 0, 7);
        assertArrayEquals(expected, packed);
        int[] decoded = new int[256];
        BitPacker256.decompress(expected, 0, decoded, 0, 7);
        assertArrayEquals(input, decoded);
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 33, Integer.MAX_VALUE})
    void rejectsInvalidWidthsBeforeAccessingArrays(int bits) {
        assertThrows(IllegalArgumentException.class, () -> BitPacker256.compressedBlockSize(bits));
        assertThrows(IllegalArgumentException.class, () -> BitPacker256.compress(null, 0, null, 0, bits));
        assertThrows(IllegalArgumentException.class, () -> BitPacker256.decompress(null, 0, null, 0, bits));
    }

    @ParameterizedTest
    @MethodSource("widths")
    void rejectsShortDecompressionRangesBeforeWriting(int bits) {
        byte[] packed = new byte[BitPacker256.compressedBlockSize(bits) + 1];
        int[] values = new int[BitPacker256.BLOCK_LEN + 1];
        Arrays.fill(values, -1);
        int[] original = values.clone();

        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.decompress(packed, 2, values, 1, bits));
        assertArrayEquals(original, values);
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.decompress(packed, 1, values, 2, bits));
        assertArrayEquals(original, values);
    }

    @ParameterizedTest
    @MethodSource("widths")
    void rejectsShortCompressionRanges(int bits) {
        int[] values = new int[BitPacker256.BLOCK_LEN + 1];
        int size = BitPacker256.compressedBlockSize(bits);
        byte[] packed = new byte[size + 2];
        Arrays.fill(packed, (byte) 0xca);
        byte[] original = packed.clone();

        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.compress(values, 2, packed, 1, bits));
        assertEquals(original[0], packed[0]);
        assertEquals(original[size + 1], packed[size + 1]);
        if (CHECKS_WHOLE_BLOCK) {
            assertArrayEquals(original, packed);
        }

        Arrays.fill(packed, (byte) 0xca);
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.compress(values, 1, packed, 3, bits));
        assertTrue(Arrays.equals(original, 0, 3, packed, 0, 3));
        if (CHECKS_WHOLE_BLOCK) {
            assertArrayEquals(original, packed);
        }

        Arrays.fill(packed, (byte) 0xca);
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.compress(values, 1 << 30, packed, 1, bits));
        assertArrayEquals(original, packed);
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 1, Integer.MAX_VALUE})
    void rejectsInvalidRanges(int offset) {
        int[] values = new int[BitPacker256.BLOCK_LEN];
        byte[] packed = new byte[BitPacker256.MAX_COMPRESSED_BYTES];
        Arrays.fill(values, -1);
        int[] original = values.clone();
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.numBits(values, offset));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.compress(values, offset, packed, 0, 32));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.compress(values, 0, packed, offset, 32));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.decompress(packed, offset, values, 0, 32));
        assertThrows(IndexOutOfBoundsException.class, () -> BitPacker256.decompress(packed, 0, values, offset, 32));
        assertArrayEquals(original, values);
        // A valid starting index can allow the first vectors to be written before a later access fails.
        if (CHECKS_WHOLE_BLOCK || offset < 0 || offset >= packed.length) {
            assertArrayEquals(new byte[1024], packed);
        }
    }
}
