package io.github.sherman.bitpacking;

import jdk.incubator.vector.IntVector;

/**
 * Shared mode numbers and backend selection for both block sizes.
 */
final class KernelConfig {
    static final int PLAIN = 0;
    static final int SORTED = 1;
    static final int STRICTLY_SORTED = 2;

    static final boolean USE_VECTOR_512 = IntVector.SPECIES_PREFERRED.vectorBitSize() >= 512 && !Boolean.getBoolean("bitpacking.fallback");

    // Test this constant directly at each fence. C2 can leave calls to a wrapper in large unrolled kernels.
    static final boolean FENCE_LOADS = useLoadFences(System.getProperty("os.arch", ""), IntVector.SPECIES_PREFERRED.length());

    private KernelConfig() {}

    static boolean useLoadFences(String arch, int lanes) {
        // A 256-bit Arm SVE vector also has eight lanes, but an acquire fence can emit a hardware barrier there.
        return lanes == 8 && ("amd64".equalsIgnoreCase(arch) || "x86_64".equalsIgnoreCase(arch));
    }
}
