package io.github.sherman.bitpacking;

import static io.github.sherman.bitpacking.KernelConfig.*;

import java.util.Objects;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.VectorOperators;

/**
 * Independent plain codec for one block of 256 unsigned integers in 16 parallel
 * streams. The fallback uses the preferred species of the Java Vector API.
 *
 * <p>Stream s holds entries s, s+16, ..., s+240. Each field is packed low bit
 * first. Each group stores a little-endian 32-bit word from each stream in
 * order. At odd widths, the final group uses one little-endian 16-bit word per
 * stream. Store the width separately. No padding or overreads are required.
 *
 * <p>Both offsets count elements in their respective arrays. Callers supply
 * complete ranges and choose a width large enough for lossless compression.
 * On failure, compression may have written part of the destination.
 */
final class Plain256 {
    public static final int BLOCK_LEN = 256;
    public static final int MAX_COMPRESSED_BYTES = 1024;
    private static final boolean EIGHT_LANES = IntVector.SPECIES_PREFERRED.length() == 8;

    private Plain256() {}

    /** Exact byte count for a width in [1, 32]. */
    public static int compressedBlockSize(int bits) {
        if (bits < 1 || bits > 32) {
            throw new IllegalArgumentException("Expected 1 to 32 bits");
        }
        return bits * 32;
    }

    /** Unsigned width of a block. All-zero input uses one bit. */
    public static int numBits(int[] input, int offset) {
        Objects.checkFromIndexSize(offset, BLOCK_LEN, input.length);
        if (!USE_VECTOR_512) {
            return Fallback256.numBits(input, offset, PLAIN, 0);
        }
        IntVector union = IntVector.zero(IntVector.SPECIES_512);
        for (int i = 0; i < BLOCK_LEN; i += 16) {
            union = union.or(IntVector.fromArray(IntVector.SPECIES_512, input, offset + i));
        }
        return 32 - Integer.numberOfLeadingZeros(union.reduceLanes(VectorOperators.OR) | 1);
    }

    /** Writes the low bits of each integer and returns the number of bytes written. */
    public static int compress(int[] input, int offset, byte[] output, int dest, int bits) {
        int bytes = compressedBlockSize(bits);
        if (EIGHT_LANES) {
            // Check the whole block during testing. Otherwise each vector access
            // checks its own range and a later failure can leave partial output.
            assert Objects.checkFromIndexSize(offset, BLOCK_LEN, input.length) == offset;
            assert Objects.checkFromIndexSize(dest, bytes, output.length) == dest;
            Plain256EightLaneKernels.pack(input, offset, output, dest, bits);
            return bytes;
        }
        Objects.checkFromIndexSize(offset, BLOCK_LEN, input.length);
        Objects.checkFromIndexSize(dest, bytes, output.length);
        if (USE_VECTOR_512) {
            Plain256Kernels.pack(input, offset, output, dest, bits);
        } else {
            Fallback256.pack(input, offset, output, dest, bits, PLAIN, 0);
        }
        return bytes;
    }

    /** Decodes exactly 256 integers and returns the number of bytes consumed. */
    public static int decompress(byte[] input, int offset, int[] output, int dest, int bits) {
        int bytes = compressedBlockSize(bits);
        Objects.checkFromIndexSize(offset, bytes, input.length);
        Objects.checkFromIndexSize(dest, BLOCK_LEN, output.length);
        if (USE_VECTOR_512) {
            Plain256Kernels.unpack(input, offset, output, dest, bits);
        } else {
            Fallback256.unpack(input, offset, output, dest, bits, PLAIN, 0);
        }
        return bytes;
    }
}
