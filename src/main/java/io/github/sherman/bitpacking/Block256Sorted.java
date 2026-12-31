package io.github.sherman.bitpacking;

import static io.github.sherman.bitpacking.Block256Vector512Support.Deltas.PREVIOUS_INDEX;
import static io.github.sherman.bitpacking.KernelConfig.*;

import java.util.Objects;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.VectorOperators;

/**
 * Encodes one block of 256 unsigned nondecreasing integers.
 * The payload is exactly the {@link Block256Plain} encoding of the 256 adjacent
 * differences, computed modulo 2^32. Repeated values have zero difference.
 *
 * <p>The first difference uses the supplied initial value, which defaults to zero.
 * When chaining blocks, pass the preceding block's last value to all three operations.
 * Store the width and any initial value separately.
 *
 * <p>Offsets count elements in their respective arrays. The codec checks widths
 * and ranges before writing. Callers are responsible for the input order and for
 * choosing a width large enough to preserve every difference.
 */
final class Block256Sorted {
    public static final int BLOCK_LEN = Block256Plain.BLOCK_LEN;
    public static final int MAX_COMPRESSED_BYTES = Block256Plain.MAX_COMPRESSED_BYTES;

    private Block256Sorted() {}

    /** Exact byte count for a width in [1, 32]. */
    public static int compressedBlockSize(int bits) {
        return Block256Plain.compressedBlockSize(bits);
    }

    /** Unsigned width of the largest difference. All-zero differences use one bit. */
    public static int numBits(int initial, int[] input, int offset) {
        Objects.checkFromIndexSize(offset, BLOCK_LEN, input.length);
        if (!USE_VECTOR_512) {
            return Block256Fallback.numBitsSorted(input, offset, initial, 0);
        }
        IntVector union = IntVector.zero(IntVector.SPECIES_512);
        IntVector previous = IntVector.broadcast(IntVector.SPECIES_512, initial);
        for (int i = 0; i < BLOCK_LEN; i += 16) {
            IntVector current = IntVector.fromArray(IntVector.SPECIES_512, input, offset + i);
            union = union.or(current.sub(PREVIOUS_INDEX.selectFrom(previous, current)));
            previous = current;
        }
        return 32 - Integer.numberOfLeadingZeros(union.reduceLanes(VectorOperators.OR) | 1);
    }

    /** Determines the width with an initial value of zero. */
    public static int numBits(int[] input, int offset) {
        return numBits(0, input, offset);
    }

    /** Writes the low bits of each difference and returns the number of bytes written. */
    public static int compress(int initial, int[] input, int offset, byte[] output, int dest, int bits) {
        int bytes = compressedBlockSize(bits);
        Objects.checkFromIndexSize(offset, BLOCK_LEN, input.length);
        Objects.checkFromIndexSize(dest, bytes, output.length);
        if (USE_VECTOR_512) {
            Block256Vector512SortedDispatch.compress(input, offset, output, dest, bits, initial);
        } else {
            Block256Fallback.compressSorted(input, offset, output, dest, bits, initial);
        }
        return bytes;
    }

    /** Encodes with an initial value of zero. */
    public static int compress(int[] input, int offset, byte[] output, int dest, int bits) {
        return compress(0, input, offset, output, dest, bits);
    }

    /** Adds the decoded differences to the initial value and returns the number of bytes consumed. */
    public static int decompress(int initial, byte[] input, int offset, int[] output, int dest, int bits) {
        int bytes = compressedBlockSize(bits);
        Objects.checkFromIndexSize(offset, bytes, input.length);
        Objects.checkFromIndexSize(dest, BLOCK_LEN, output.length);
        if (USE_VECTOR_512) {
            Block256Vector512SortedDispatch.decompress(input, offset, output, dest, bits, initial);
        } else {
            Block256Fallback.decompressSorted(input, offset, output, dest, bits, initial);
        }
        return bytes;
    }

    /** Decodes with an initial value of zero. */
    public static int decompress(byte[] input, int offset, int[] output, int dest, int bits) {
        return decompress(0, input, offset, output, dest, bits);
    }
}
