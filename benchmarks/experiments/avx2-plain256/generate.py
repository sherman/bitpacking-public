"""Emit the isolated plain AVX2 experiment as Pack8.java. Requires the benchmark JAR on the classpath."""

import argparse
from textwrap import indent

HEADER = """package io.github.sherman.bitpacking;

import java.lang.foreign.MemorySegment;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Objects;
import jdk.incubator.vector.*;
import static jdk.incubator.vector.VectorOperators.*;

// Experimental packer for 8 independent streams of 32 values each.
final class Pack8 {
    private static final VectorSpecies<Integer> S = IntVector.SPECIES_256;
    private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;


    static int compress(int[] in, int src, byte[] out, int dst, int bits) {
        int n = Block256Plain.compressedBlockSize(bits);
        Objects.checkFromIndexSize(src, 256, in.length);
        Objects.checkFromIndexSize(dst, n, out.length);
        if (bits <= 16) low(in, src, out, dst, bits);
        else high(in, src, out, dst, bits);
        return n;
    }
"""

BATCH = """    static int blocks(int[] in, int src, byte[] out, int dst, int bits, int count) {
        int n = Block256Plain.compressedBlockSize(bits);
        if (count < 1 || count > 16) throw new IllegalArgumentException();
        Objects.checkFromIndexSize(src, count * 256, in.length);
        Objects.checkFromIndexSize(dst, n * count, out.length);"""


def combine(terms):
    """Match the OR dependencies observed in rustc 1.93.0 with AVX-512 disabled."""
    def fold(items):
        return items[0] + "".join(f".or({x})" for x in items[1:])

    result = fold(terms[:2])
    start = size = 2
    while start < len(terms):
        result += ".or(" + fold(terms[start:start + size]) + ")"
        start += size
        size += 1
    return result


def pack(bits, mask, slices):
    """One load per row, retaining both sides of fields crossing a word boundary."""
    if slices:
        yield "MemorySegment input = MemorySegment.ofArray(in).asSlice(src * 4L, 1024L);"
        yield "MemorySegment output = MemorySegment.ofArray(out).asSlice(dst, 32L);"

    # Preserve the measured generator's local slots and C2 code shape.
    yield "IntVector x, acc;"
    yield "IntVector " + ", ".join(f"x{i}" for i in range(32)) + ";"
    terms = []
    stores = 0
    for i in range(32):
        shift = i * bits % 32
        space = 32 - shift
        x = f"x{i}"
        if slices:
            load = f"IntVector.fromMemorySegment(S, input, {32*i}L, LE)"
        else:
            load = f"IntVector.fromArray(S, in, src + {8*i})"
        if mask and bits != space:
            load += f".and(0x{(1 << bits) - 1:08x})"
        yield f"{x} = {load};"
        if shift == 1:
            terms.append(f"{x}.add({x})")
        elif shift:
            terms.append(f"{x}.lanewise(LSHL, {shift})")
        else:
            terms.append(x)
        if space <= bits:
            yield f"acc = {combine(terms)};"
            if slices:
                yield "acc.reinterpretAsBytes().intoMemorySegment(output, 0L, LE);"
            else:
                yield f"acc.reinterpretAsBytes().intoArray(out, dst + {32*stores});"
            stores += 1
            terms = [f"{x}.lanewise(LSHR, {space})"] if space < bits else []
        # Limit the number of live inputs. Check the actual C2 assembly on each JVM.
        if i < 31:
            yield "VarHandle.acquireFence();"
    assert stores == bits and not terms


def generate(mask=False, batch=None):
    yield HEADER
    for name, first in (("low", 1), ("high", 17)):
        yield f"    private static void {name}(int[] in, int src, byte[] out, int dst, int bits) {{"
        yield "        switch (bits) {"
        for w in range(first, first + 16):
            yield f"            case {w} -> pack{w}(in, src, out, dst);"
        yield "            default -> throw new AssertionError();\n        }\n    }\n"

    for w in range(1, 33):
        yield f"    private static void pack{w}(int[] in, int src, byte[] out, int dst) {{"
        yield indent("\n".join(pack(w, mask, slices=w == 1)), "        ")
        yield "    }" if w == 32 else "    }\n"

    if batch:
        yield BATCH
        if batch == "fixed":
            yield """        for (int i = 0; i < count; i++) {
            if (bits <= 16) low(in, src + i*256, out, dst + i*n, bits);
            else high(in, src + i*256, out, dst + i*n, bits);
        }"""
        else:
            yield "        switch (bits) {"
            for w in range(1, 33):
                yield f"            case {w} -> batch{w}(in, src, out, dst, count);"
            yield "            default -> throw new AssertionError();\n        }"
        yield "        return n*count;\n    }"

    if batch == "bounded":
        yield "\n"
        for w in range(1, 33):
            yield f"""    private static void batch{w}(int[] in, int start, byte[] out, int dest, int count) {{
        if (count != 16 || start != 0 || dest != 0 || in.length < 4096 || out.length < {512*w}) {{
            for (int j=0; j<count; j++) pack{w}(in, start + 256*j, out, dest + {32*w}*j);
            return;
        }}
        for (int i=0; i<16; i++) {{
            int src=(i & 15)*256, dst=(i & 15)*{32*w};"""
            yield indent("\n".join(pack(w, mask, slices=False)), "            ")
            yield "        }\n    }"
    yield "}"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mask", action="store_true", help="Truncate oversized fields. Otherwise all input values must fit.")
    parser.add_argument("--batch", choices=["fixed", "bounded"], help="Add an entry point for 1 to 16 equal-width blocks.")
    args = parser.parse_args()
    print("\n".join(generate(args.mask, args.batch)))
