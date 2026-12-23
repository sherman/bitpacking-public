package io.github.sherman.bitpacking;

import jdk.incubator.vector.IntVector;

/**
 * Shared mode numbers and backend selection for both block sizes.
 */
final class KernelConfig {
    static final int PLAIN = 0;
    static final int SORTED = 1;
    static final int STRICTLY_SORTED = 2;

    static final boolean USE_VECTOR_512 = IntVector.SPECIES_PREFERRED.vectorBitSize() >= 512
            && !Boolean.getBoolean("bitpacking.fallback")
            && !Boolean.getBoolean("bitpacking.scalar");

    private KernelConfig() {
    }
}
