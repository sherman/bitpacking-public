package io.github.sherman.bitpacking;

import static io.github.sherman.bitpacking.Block256Vector512Support.Deltas.PREVIOUS_INDEX;
import static io.github.sherman.bitpacking.KernelConfig.*;

import java.util.Objects;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.VectorOperators;

/**
 * Encodes 256 strictly increasing unsigned integers.
 * The payload is the {@link Block256Plain} encoding of {@code value - previous - 1}
 * for each input in order, computed modulo 2^32. Consecutive values store zero.
 *
 * <p>The first value uses {@code initial} as its predecessor. The default of
 * {@code -1} allows a block to start at zero.
 * When chaining blocks, pass the preceding block's last value to all three operations.
 * Store the width and any initial value separately.
 *
 * <p>Offsets count elements in their respective arrays. The codec checks widths
 * and ranges before writing. Callers are responsible for the input order and for
 * choosing a width large enough to preserve every stored field.
 */
final class Block256StrictlySorted {
    public static final int BLOCK_LEN = Block256Plain.BLOCK_LEN;
    public static final int MAX_COMPRESSED_BYTES = Block256Plain.MAX_COMPRESSED_BYTES;

    private Block256StrictlySorted() {}

    /** Exact byte count for a width in [1, 32]. */
    public static int compressedBlockSize(int bits) {
        return Block256Plain.compressedBlockSize(bits);
    }

    /** Unsigned width of the largest gap minus one, with a minimum width of one bit. */
    public static int numBits(int initial, int[] input, int offset) {
        Objects.checkFromIndexSize(offset, BLOCK_LEN, input.length);
        if (!USE_VECTOR_512) {
            return Block256Fallback.numBitsSorted(input, offset, initial, 1);
        }
        IntVector union = IntVector.zero(IntVector.SPECIES_512);
        IntVector previous = IntVector.broadcast(IntVector.SPECIES_512, initial);
        for (int i = 0; i < BLOCK_LEN; i += 16) {
            IntVector current = IntVector.fromArray(IntVector.SPECIES_512, input, offset + i);
            union = union.or(current.sub(PREVIOUS_INDEX.selectFrom(previous, current)).sub(1));
            previous = current;
        }
        return 32 - Integer.numberOfLeadingZeros(union.reduceLanes(VectorOperators.OR) | 1);
    }

    /** Determines the width with an initial value of -1. */
    public static int numBits(int[] input, int offset) {
        return numBits(-1, input, offset);
    }

    /** Writes the low {@code bits} of each gap minus one and returns the number of bytes written. */
    public static int compress(int initial, int[] input, int offset, byte[] output, int dest, int bits) {
        int bytes = compressedBlockSize(bits);
        Objects.checkFromIndexSize(offset, BLOCK_LEN, input.length);
        Objects.checkFromIndexSize(dest, bytes, output.length);
        if (USE_VECTOR_512) {
            Block256Vector512StrictlySortedDispatch.compress(input, offset, output, dest, bits, initial);
        } else {
            Block256Fallback.compressStrictlySorted(input, offset, output, dest, bits, initial);
        }
        return bytes;
    }

    /** Encodes with an initial value of -1. */
    public static int compress(int[] input, int offset, byte[] output, int dest, int bits) {
        return compress(-1, input, offset, output, dest, bits);
    }

    /** Restores each value as {@code previous + field + 1} and returns the number of bytes consumed. */
    public static int decompress(int initial, byte[] input, int offset, int[] output, int dest, int bits) {
        int bytes = compressedBlockSize(bits);
        Objects.checkFromIndexSize(offset, bytes, input.length);
        Objects.checkFromIndexSize(dest, BLOCK_LEN, output.length);
        if (USE_VECTOR_512) {
            Block256Vector512StrictlySortedDispatch.decompress(input, offset, output, dest, bits, initial);
        } else {
            Block256Fallback.decompressStrictlySorted(input, offset, output, dest, bits, initial);
        }
        return bytes;
    }

    /** Decodes with an initial value of -1. */
    public static int decompress(byte[] input, int offset, int[] output, int dest, int bits) {
        return decompress(-1, input, offset, output, dest, bits);
    }
}
