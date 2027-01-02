package io.github.sherman.bitpacking;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Checks C2's bytecode limits for hot callees and the order of the eight-lane decoder's tail loads.
 * An edit anywhere in a class can enlarge an unchanged method by widening {@code ldc} to {@code ldc_w}.
 * A method that fits the size limit can still exceed the caller's remaining inlining budget.
 */
class KernelInliningTest {
    // Entry points, width detection, all plain decoders and encoders, and selected sorted encoders.
    private static final Pattern MUST_INLINE = Pattern
        .compile("pack|unpack|numBits|numBits[0-2]|unpack0_\\d+(Part[01])?|pack0_\\d+(Rest)?|pack[12]_(8|16)");
    private static final int EXPECTED_METHODS = 3 + 3 + 32 + 31 * 2 + 32 + 21 + 2 * 2;

    @Test
    void hotKernelsFitTheInliningLimit() throws Exception {
        assertFitsInliningLimit(Block128Vector512Kernels.class, MUST_INLINE, EXPECTED_METHODS);
    }

    @Test
    void vector512DispatchersFitTheInliningLimit() throws Exception {
        Pattern dispatch = Pattern.compile("(de)?compress(Low|High)?");
        for (Class<?> owner : List.of(Block256Vector512PlainDispatch.class, Block256Vector512SortedDispatch.class,
            Block256Vector512StrictlySortedDispatch.class)) {
            assertFitsInliningLimit(owner, dispatch, 6);
        }
    }

    @Test
    void vector512ShortLoopsFitTheInliningLimit() throws Exception {
        // At four bits only plain compression fits. Sorted decoding always scans all 16 rows.
        assertFitsInliningLimit(Block256Vector512Width4.class, Pattern.compile("compress"), 1);
        Pattern loops = Pattern.compile("compress((Strictly)?Sorted)?|decompress");
        for (Class<?> owner : List.of(Block256Vector512Width8.class, Block256Vector512Width16.class, Block256Vector512Width24.class,
            Block256Vector512Width32.class)) {
            assertFitsInliningLimit(owner, loops, 4);
        }
    }

    @Test
    void fallbackEncodersFitTheInliningLimit() throws Exception {
        // Inlining the gap scan lets C2 fold the step supplied by each sorted mode.
        assertFitsInliningLimit(Block256Fallback.class, Pattern.compile("numBits(Sorted)?"), 2);
        assertFitsInliningLimit(Block256Fallback.class, Pattern.compile("compress((Strictly)?Sorted)?(Low|High)?"), 9);
    }

    @Test
    void perWidthDecodersAndSortedHelpersFitTheInliningLimit() throws Exception {
        Pattern decoders = Pattern.compile("decompress(Strictly)?Sorted");
        Pattern prefixes = Pattern.compile("first[36]?Rows(Strictly)?Sorted");
        for (int bits = 1; bits <= 32; bits++) {
            Class<?> kernel = Class.forName(Block256Fallback.class.getName() + "Width" + bits, false, getClass().getClassLoader());
            assertFitsInliningLimit(kernel, decoders, 2);
            // Each sorted mode has zero, one or three hot helpers. A missed inline can box a vector.
            int helpers = switch (bits) {
                case 16 -> 0;
                default -> bits <= 14 || bits == 32 ? 2 : 6;
            };
            assertFitsInliningLimit(kernel, prefixes, helpers);
        }
    }

    @Test
    void fallbackDecodersFitTheInliningLimit() throws Exception {
        assertFitsInliningLimit(Block128Fallback.class, Pattern.compile("unpack|shortBlock[123]|tail[13]"), 6);
        // The eight-lane decoder is a standalone kernel. Preserve the inlining budget for
        // the original loops called by that kernel when the preferred width differs.
        Pattern decoder = Pattern.compile("preferred");
        for (int bits : List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 16, 32)) {
            Class<?> kernel = Class.forName(Block128Fallback.class.getName() + "Width" + bits, false, getClass().getClassLoader());
            assertFitsInliningLimit(kernel, decoder, 1);
        }
        // Guard the 256-value dispatchers and the shared helpers separately from the per-width wrappers.
        assertFitsInliningLimit(Block256Fallback.class, Pattern.compile("decompress((Strictly)?Sorted)?(Low|High)?"), 9);
        assertFitsInliningLimit(PreferredVectorSupport.class,
            Pattern.compile("head2|tail2|restore|restore256|restoreScalar|prefix|prefix8"), 7);
    }

    @Test
    void fallbackPartialWordsLoadBeforeUnpacking() throws Exception {
        // A late call can exceed the remaining C2 inlining budget and box its IntVector.
        // Widths 1–3 have only a short block. Multiples of four use complete words.
        for (int bits = 5; bits <= 31; bits++) {
            if (bits % 4 == 0) {
                continue;
            }
            Class<?> kernel = Class.forName(Block128Fallback.class.getName() + "Width" + bits, false, getClass().getClassLoader());
            MethodModel decoder = classModel(kernel).methods().stream().filter(m -> m.methodName().equalsString("decompress")).findFirst()
                .orElseThrow();
            int tails = 0;
            for (var element : decoder.code().orElseThrow()) {
                if (element instanceof InvokeInstruction call) {
                    if (call.name().equalsString("fromArray")) {
                        break;
                    }
                    if (call.name().equalsString("tail" + (bits % 4))) {
                        tails++;
                    }
                }
            }
            assertEquals(2, tails, kernel.getSimpleName() + " must load both tails before the first full word");
        }
    }

    private static ClassModel classModel(Class<?> owner) throws Exception {
        try (InputStream in = owner.getResourceAsStream(owner.getSimpleName() + ".class")) {
            return ClassFile.of().parse(in.readAllBytes());
        }
    }

    private static void assertFitsInliningLimit(Class<?> owner, Pattern methods, int expectedCount) throws Exception {
        String option = "FreqInlineSize";
        HotSpotDiagnosticMXBean hotspot = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        assumeTrue(hotspot != null, "requires HotSpot");
        int limit = Integer.parseInt(hotspot.getVMOption(option).getValue());

        ClassModel model = classModel(owner);
        Map<String, Integer> sizes = new TreeMap<>();
        for (MethodModel method : model.methods()) {
            String name = method.methodName().stringValue();
            if (methods.matcher(name).matches()) {
                method.findAttribute(Attributes.code()).ifPresent(code -> sizes.put(name, code.codeLength()));
            }
        }

        List<String> tooLarge = new ArrayList<>();
        sizes.forEach((name, size) -> {
            if (size > limit) {
                tooLarge.add(name + " (" + size + " bytes)");
            }
        });
        assertTrue(tooLarge.isEmpty(), owner.getSimpleName() + " methods above " + option + "=" + limit + ": " + tooLarge);
        assertEquals(expectedCount, sizes.size(), owner.getSimpleName() + " methods covered by the guard: " + sizes.keySet());
    }
}
