package io.github.sherman.bitpacking;

/**
 * Stateless, thread-safe codec for 256 unsigned integers in sixteen interleaved streams.
 *
 * <p>A block uses exactly {@code 32 * bits} bytes. Stream {@code lane} contains
 * values {@code lane, lane + 16, ..., lane + 240}, packed least-significant bit
 * first. Full 32-bit words are interleaved across the sixteen streams in little
 * endian order. Odd widths end with one 16-bit word per stream, without padding.
 *
 * <p>Store the width and any initial value separately. Compression keeps the low
 * {@code bits} of each value or delta. For lossless compression, callers must
 * choose a sufficient width and supply sorted inputs in unsigned order when
 * required. Arithmetic wraps modulo 2^32. Callers must supply valid array
 * ranges for a complete block. Zero values or deltas require one bit.
 *
 * <p>Every operation processes one complete block. Array offsets count elements
 * of the corresponding array. Compression and decompression return the number
 * of bytes written or consumed. Sorted convenience overloads use an initial
 * value of zero. Strictly sorted overloads default to {@code -1}, allowing a
 * first value of zero. To chain blocks, pass the preceding block's last value
 * to width detection, compression and decompression.
 *
 * <p>The fallback uses the JVM's preferred vector width when supported.
 * Set {@code -Dbitpacking.fallback=true} to force it even when the specialized
 * 512-bit kernels are available. Launch with {@code --add-modules=jdk.incubator.vector}.
 */
public final class BitPacker256 {
    /**
     * Number of integers in one block.
     */
    public static final int BLOCK_LEN = Block256Plain.BLOCK_LEN;

    /**
     * Maximum encoded size of one block, in bytes.
     */
    public static final int MAX_COMPRESSED_BYTES = Block256Plain.MAX_COMPRESSED_BYTES;

    private BitPacker256() {}

    /**
     * Returns the encoded block size in bytes.
     *
     * @param bits bit width in [1, 32]
     * @return encoded size, {@code 32 * bits} bytes
     * @throws IllegalArgumentException if {@code bits} is outside [1, 32]
     */
    public static int compressedBlockSize(int bits) {
        return Block256Plain.compressedBlockSize(bits);
    }

    /**
     * Returns the minimum width for unsigned values in one block.
     *
     * @param input  block values
     * @param offset index of the first value
     * @return required bit width in [1, 32]
     */
    public static int numBits(int[] input, int offset) {
        return Block256Plain.numBits(input, offset);
    }

    /**
     * Returns the minimum width for consecutive differences in one block.
     *
     * @param initial preceding value, less than or equal to the first value in unsigned order
     * @param input   block values in unsigned nondecreasing order
     * @param offset  index of the first value
     * @return required bit width in [1, 32]
     */
    public static int numBitsSorted(int initial, int[] input, int offset) {
        return Block256Sorted.numBits(initial, input, offset);
    }

    /**
     * Returns the minimum delta width with an initial value of zero.
     *
     * @param input  block values in unsigned nondecreasing order
     * @param offset index of the first value
     * @return required bit width in [1, 32]
     * @see #numBitsSorted(int, int[], int)
     */
    public static int numBitsSorted(int[] input, int offset) {
        return Block256Sorted.numBits(input, offset);
    }

    /**
     * Returns the minimum width for consecutive differences minus one in one block.
     *
     * @param initial preceding value, less than the first value in unsigned order,
     *                or {@code -1} to indicate no preceding value
     * @param input   block values in unsigned strictly increasing order
     * @param offset  index of the first value
     * @return required bit width in [1, 32]
     */
    public static int numBitsStrictlySorted(int initial, int[] input, int offset) {
        return Block256StrictlySorted.numBits(initial, input, offset);
    }

    /**
     * Returns the minimum strict-delta width with no preceding value.
     * Uses an initial value of {@code -1}, allowing a first value of zero.
     *
     * @param input  block values in unsigned strictly increasing order
     * @param offset index of the first value
     * @return required bit width in [1, 32]
     * @see #numBitsStrictlySorted(int, int[], int)
     */
    public static int numBitsStrictlySorted(int[] input, int offset) {
        return Block256StrictlySorted.numBits(input, offset);
    }

    /**
     * Packs one block of unsigned values.
     * The caller must provide 256 input values and {@code 32 * bits} writable
     * bytes starting at the supplied offsets. If compression throws, discard
     * the output block because it may have been partially written.
     *
     * @param input     block values that fit {@code bits}
     * @param inOffset  index of the first value
     * @param output    destination buffer
     * @param outOffset index of the first destination byte
     * @param bits      bit width in [1, 32]
     * @return bytes written, equal to {@link #compressedBlockSize(int)}
     * @throws IllegalArgumentException if the width is outside [1, 32]
     * @throws IndexOutOfBoundsException if either range is outside its array
     */
    public static int compress(int[] input, int inOffset, byte[] output, int outOffset, int bits) {
        return Block256Plain.compress(input, inOffset, output, outOffset, bits);
    }

    /**
     * Packs consecutive differences for one block.
     *
     * @param initial   preceding value, less than or equal to the first value in unsigned order
     * @param input     block values in unsigned nondecreasing order, with deltas that fit {@code bits}
     * @param inOffset  index of the first value
     * @param output    destination buffer
     * @param outOffset index of the first destination byte
     * @param bits      bit width in [1, 32]
     * @return bytes written, equal to {@link #compressedBlockSize(int)}
     */
    public static int compressSorted(int initial, int[] input, int inOffset, byte[] output, int outOffset, int bits) {
        return Block256Sorted.compress(initial, input, inOffset, output, outOffset, bits);
    }

    /**
     * Packs consecutive differences with an initial value of zero.
     *
     * @param input     block values in unsigned nondecreasing order, with deltas that fit {@code bits}
     * @param inOffset  index of the first value
     * @param output    destination buffer
     * @param outOffset index of the first destination byte
     * @param bits      bit width in [1, 32]
     * @return bytes written, equal to {@link #compressedBlockSize(int)}
     * @see #compressSorted(int, int[], int, byte[], int, int)
     */
    public static int compressSorted(int[] input, int inOffset, byte[] output, int outOffset, int bits) {
        return Block256Sorted.compress(input, inOffset, output, outOffset, bits);
    }

    /**
     * Packs consecutive differences minus one for one block.
     *
     * @param initial   preceding value, less than the first value in unsigned order,
     *                  or {@code -1} to indicate no preceding value
     * @param input     block values in unsigned strictly increasing order, with strict deltas that fit {@code bits}
     * @param inOffset  index of the first value
     * @param output    destination buffer
     * @param outOffset index of the first destination byte
     * @param bits      bit width in [1, 32]
     * @return bytes written, equal to {@link #compressedBlockSize(int)}
     */
    public static int compressStrictlySorted(int initial, int[] input, int inOffset, byte[] output, int outOffset, int bits) {
        return Block256StrictlySorted.compress(initial, input, inOffset, output, outOffset, bits);
    }

    /**
     * Packs strict deltas with no preceding value.
     * Uses an initial value of {@code -1}, allowing a first value of zero.
     *
     * @param input     block values in unsigned strictly increasing order, with strict deltas that fit {@code bits}
     * @param inOffset  index of the first value
     * @param output    destination buffer
     * @param outOffset index of the first destination byte
     * @param bits      bit width in [1, 32]
     * @return bytes written, equal to {@link #compressedBlockSize(int)}
     * @see #compressStrictlySorted(int, int[], int, byte[], int, int)
     */
    public static int compressStrictlySorted(int[] input, int inOffset, byte[] output, int outOffset, int bits) {
        return Block256StrictlySorted.compress(input, inOffset, output, outOffset, bits);
    }

    /**
     * Unpacks one block of unsigned values.
     *
     * @param input     encoded block
     * @param inOffset  index of the first encoded byte
     * @param output    destination buffer
     * @param outOffset index of the first destination value
     * @param bits      bit width used for compression
     * @return bytes consumed, equal to {@link #compressedBlockSize(int)}
     */
    public static int decompress(byte[] input, int inOffset, int[] output, int outOffset, int bits) {
        return Block256Plain.decompress(input, inOffset, output, outOffset, bits);
    }

    /**
     * Unpacks consecutive differences for one block.
     *
     * @param initial   initial value used for compression
     * @param input     encoded block
     * @param inOffset  index of the first encoded byte
     * @param output    destination buffer
     * @param outOffset index of the first destination value
     * @param bits      bit width used for compression
     * @return bytes consumed, equal to {@link #compressedBlockSize(int)}
     */
    public static int decompressSorted(int initial, byte[] input, int inOffset, int[] output, int outOffset, int bits) {
        return Block256Sorted.decompress(initial, input, inOffset, output, outOffset, bits);
    }

    /**
     * Unpacks consecutive differences with an initial value of zero.
     *
     * @param input     encoded block
     * @param inOffset  index of the first encoded byte
     * @param output    destination buffer
     * @param outOffset index of the first destination value
     * @param bits      bit width used for compression
     * @return bytes consumed, equal to {@link #compressedBlockSize(int)}
     * @see #decompressSorted(int, byte[], int, int[], int, int)
     */
    public static int decompressSorted(byte[] input, int inOffset, int[] output, int outOffset, int bits) {
        return Block256Sorted.decompress(input, inOffset, output, outOffset, bits);
    }

    /**
     * Unpacks consecutive differences plus one for one block.
     *
     * @param initial   initial value used for compression
     * @param input     encoded block
     * @param inOffset  index of the first encoded byte
     * @param output    destination buffer
     * @param outOffset index of the first destination value
     * @param bits      bit width used for compression
     * @return bytes consumed, equal to {@link #compressedBlockSize(int)}
     */
    public static int decompressStrictlySorted(int initial, byte[] input, int inOffset, int[] output, int outOffset, int bits) {
        return Block256StrictlySorted.decompress(initial, input, inOffset, output, outOffset, bits);
    }

    /**
     * Unpacks strict deltas with no preceding value.
     * Uses an initial value of {@code -1}.
     *
     * @param input     encoded block
     * @param inOffset  index of the first encoded byte
     * @param output    destination buffer
     * @param outOffset index of the first destination value
     * @param bits      bit width used for compression
     * @return bytes consumed, equal to {@link #compressedBlockSize(int)}
     * @see #decompressStrictlySorted(int, byte[], int, int[], int, int)
     */
    public static int decompressStrictlySorted(byte[] input, int inOffset, int[] output, int outOffset, int bits) {
        return Block256StrictlySorted.decompress(input, inOffset, output, outOffset, bits);
    }
}
