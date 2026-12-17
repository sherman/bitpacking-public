package io.github.sherman.bitpacking;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Keeps hot kernels inlinable. C2 does not inline a hot callee whose bytecode exceeds {@code FreqInlineSize}, and an
 * edit anywhere in the class can enlarge an unchanged method by widening {@code ldc} to {@code ldc_w}.
 */
class KernelInliningTest {
    // Entry points, width detection, all plain decoders and selected encoders in all three modes.
    private static final Pattern MUST_INLINE = Pattern
        .compile("pack|unpack|numBits|numBits[0-2]|unpack0_\\d+(Part[01])?|pack0_([1-8]|16|24|32)|pack0_(9|1[0-5])(Rest)?|pack[12]_(8|16)");
    private static final int EXPECTED_METHODS = 3 + 3 + 32 + 31 * 2 + 11 + 7 * 2 + 2 * 2;

    @Test
    void hotKernelsFitTheInliningLimit() throws Exception {
        HotSpotDiagnosticMXBean hotspot = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        assumeTrue(hotspot != null, "requires HotSpot");
        int limit = Integer.parseInt(hotspot.getVMOption("FreqInlineSize").getValue());

        ClassModel model;
        try (InputStream in = Vector512Kernels.class.getResourceAsStream("Vector512Kernels.class")) {
            model = ClassFile.of().parse(in.readAllBytes());
        }
        Map<String, Integer> sizes = new TreeMap<>();
        for (MethodModel method : model.methods()) {
            String name = method.methodName().stringValue();
            if (MUST_INLINE.matcher(name).matches()) {
                method.findAttribute(Attributes.code()).ifPresent(code -> sizes.put(name, code.codeLength()));
            }
        }

        List<String> tooLarge = new ArrayList<>();
        sizes.forEach((name, size) -> {
            if (size > limit) {
                tooLarge.add(name + " (" + size + " bytes)");
            }
        });
        assertTrue(tooLarge.isEmpty(), "above FreqInlineSize=" + limit + ", so C2 will not inline: " + tooLarge);
        assertEquals(EXPECTED_METHODS, sizes.size(), "methods covered by the guard: " + sizes.keySet());
    }
}
