package io.github.sherman.bitpacking;

import java.util.Arrays;

/**
 * Fallback for 128 integers. Detection and packing are scalar. Decoding uses the preferred vector width.
 * Modes are 0 (plain), 1 (sorted), and 2 (strictly sorted).
 */
final class FallbackKernels {
    private FallbackKernels() {}

    static int numBits(int[] input, int offset, int mode, int initial) {
        int union = 0;
        int previous = initial;
        for (int i = 0; i < 128; i++) {
            int value = input[offset + i];
            union |= mode == 0 ? value : value - previous - (mode == 2 ? 1 : 0);
            previous = value;
        }
        return 32 - Integer.numberOfLeadingZeros(union | 1);
    }

    private static int byteIndex(int bits, int lane, int position) {
        int word = position >>> 5;
        int bytes = word < bits / 4 ? 4 : bits % 4;
        return word * 64 + lane * bytes + ((position & 31) >>> 3);
    }

    static void pack(int[] in, int ip, byte[] out, int op, int bits, int mode, int initial) {
        Arrays.fill(out, op, op + bits * 16, (byte) 0);
        int previous = initial;
        for (int i = 0; i < 128; i++) {
            int current = in[ip + i];
            int value = mode == 0 ? current : current - previous - (mode == 2 ? 1 : 0);
            previous = current;
            for (int b = 0; b < bits; b++) {
                int position = (i >>> 4) * bits + b;
                out[op + byteIndex(bits, i & 15, position)] |= (byte) (((value >>> b) & 1) << (position & 7));
            }
        }
    }

    static void unpack(byte[] in, int ip, int[] out, int op, int bits, int mode, int initial) {
        if (PreferredUnpack.FULL_GROUPS) {
            PreferredUnpack.unpack(in, ip, out, op, bits);
        } else {
            unpackStreams(in, ip, out, op, bits);
        }
        if (mode != 0) {
            PreferredUnpack.restore(out, op, initial, mode == 2 ? 1 : 0, BitPacker16x.BLOCK_LEN);
        }
    }

    // A scalable vector can have, for example, 12 lanes. In that case decode
    // each stream separately, keeping at most 31 pending bits plus one byte.
    static void unpackStreams(byte[] in, int ip, int[] out, int op, int bits) {
        int mask = -1 >>> (32 - bits);
        for (int lane = 0; lane < 16; lane++) {
            long pending = 0;
            int available = 0;
            int dest = op + lane;
            for (int b = 0; b < bits; b++) {
                int index = ip + byteIndex(bits, lane, b * 8);
                pending |= (in[index] & 255L) << available;
                available += 8;
                while (available >= bits) {
                    out[dest] = (int) pending & mask;
                    dest += 16;
                    pending >>>= bits;
                    available -= bits;
                }
            }
        }
    }
}
