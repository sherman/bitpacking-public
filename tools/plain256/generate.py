"""Regenerate the 256-value kernels, then run mvn spotless:apply from the repository root."""

from pathlib import Path


PACKAGE = Path(__file__).resolve().parents[2] / "src/main/java/io/github/sherman/bitpacking"
PLAIN = "Plain"
SORTED = "Sorted"
STRICTLY_SORTED = "StrictlySorted"
WIDTHS = range(1, 33)
PACK_ARGS = "int[] in, int ip, byte[] out, int op"
UNPACK_ARGS = "byte[] in, int ip, int[] out, int op"

# Keep the existing induction variables in the preferred-width sorted loops.
# The separate eight-lane kernel always uses constant offsets.
ADVANCE_SORTED_INPUT = (1, 2, 3, 5, 6, 7, 9, 10, 16)

# C2 folds the constant branch even when its inlining budget for a Java helper is exhausted.
LOAD_FENCE = "if (KernelConfig.FENCE_LOADS) { VarHandle.acquireFence(); }"

# A shorter group repeats only at a whole-word boundary. Each row represents 16 integers.
ROWS = {
    "pack": {4: 8, 8: 4, 16: 2, 24: 4, 32: 2},
    "unpack": {8: 4, 16: 2, 24: 4, 32: 2},
}


def shift(value, distance):
    if not distance:
        return value
    operator = "LSHL" if distance > 0 else "LSHR"
    return f"{value}.lanewise({operator}, {abs(distance)})"


def combine(terms):
    """Keep independent halves of the OR expression in separate subtrees."""
    if len(terms) == 1:
        return terms[0]
    middle = len(terms) // 2
    return f"{combine(terms[:middle])}.or({combine(terms[middle:])})"


def needs_mask(row, bits, rows):
    # A shift or the final store already discards high bits at these boundaries.
    return (row + 1) * bits % 32 != 0 and row + 1 != rows


def preferred_tail_store(value, word):
    # Keep the conversion inline. Passing the vector to a Java helper can
    # allocate when a large kernel exhausts HotSpot's inlining budget.
    dest = f"dst + {64 * word} + 2 * lane" if word else "dst + 2 * lane"
    yield f"int tail = {dest};"
    yield "if (LANES == 4) {"
    yield f"ByteVector bytes = {value}.reinterpretAsBytes().rearrange(COMPACT_SHORTS);"
    yield "LONG.set(out, tail, bytes.reinterpretAsLongs().lane(0));"
    yield "} else {"
    yield f"((ShortVector) {value}.convertShape(I2S, SHORTS, 0)).reinterpretAsBytes().intoArray(out, tail);"
    yield "}"


def pack(bits, rows, mode, preferred=False, words=None):
    if words is None:
        words = range((rows * bits + 31) // 32)
    loaded = set()
    for word in words:
        start = word * 32
        stop = min(start + 32, rows * bits)
        terms = []
        # A field crossing a word boundary contributes to both adjacent words.
        for row in range(start // bits, (stop - 1) // bits + 1):
            if row not in loaded:
                value = f"IntVector.fromArray(S, in, ip + {16 * row})"
                if preferred:
                    # Vector-returning calls near the end of a 16-row kernel can exceed C2's
                    # inlining budget. Keep these loads in the generated method.
                    yield f"IntVector x{row} = {value};"
                    value = f"x{row}"
                    if mode != PLAIN:
                        if row:
                            previous = f"IntVector.fromArray(S, in, ip + {16 * row - 1})"
                        else:
                            previous = ("lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial)"
                                        " : IntVector.fromArray(S, in, ip - 1)")
                        value += f".sub({previous})"
                    if mode == STRICTLY_SORTED:
                        value += ".sub(1)"
                elif mode != PLAIN:
                    yield f"IntVector x{row} = {value};"
                    prior = f"x{row - 1}" if row else "previous"
                    value = f"x{row}.sub(PREVIOUS_INDEX.selectFrom({prior}, x{row}))"
                    if mode == STRICTLY_SORTED:
                        value += ".sub(ONE)"
                if needs_mask(row, bits, rows):
                    value += f".and({(1 << bits) - 1})"
                yield f"IntVector v{row} = {value};"
                loaded.add(row)
            terms.append(shift(f"v{row}", row * bits - start))
        yield f"IntVector w{word} = {combine(terms)};"
        value = f"w{word}"
        if stop - start == 16:
            if preferred:
                yield from preferred_tail_store(value, word)
                continue
            value = f"((ShortVector) {value}.convertShape(I2S, SHORTS, 0))"
        yield f"{value}.reinterpretAsBytes().intoArray(out, op + {64 * word});"
    if mode != PLAIN and rows != 16:
        yield f"previous = x{rows - 1};"


def prefix_sums(rows):
    # Keep the independent prefix sums separate from the carry dependency between rows.
    for row in range(rows):
        v = f"v{row}"
        yield f"{v} = {v}.add({v}.reinterpretAsLongs().lanewise(LSHL, 32).reinterpretAsInts());"
        for distance in (1, 2, 4):
            yield f"{v} = {v}.add(INDEX{distance}.selectFrom({v}, ZERO));"
    for row in range(rows):
        yield f"v{row}.add(carry).intoArray(out, op + {16 * row});"
        if row + 1 < rows:
            yield f"carry = carry.add(END.selectFrom(v{row}));"


def unpack(bits, rows, mode, preferred=False):
    loaded = set()
    if preferred and bits % 2:
        # Load the short group first, while C2 can still inline the shuffle helper.
        word = bits // 2
        if word:
            yield f"IntVector w{word} = tail2(in, src + {64 * word} + 2 * (lane + LANES));"
        else:
            # Width one has no full word before the tail and may be shorter than a vector.
            yield ("IntVector w0 = lane == 0 ? head2(in, src)"
                   " : tail2(in, src + 2 * (lane + LANES));")
        loaded.add(word)
    for row in range(rows):
        first, offset = divmod(row * bits, 32)
        last = ((row + 1) * bits - 1) // 32
        for word in range(first, last + 1):
            if word in loaded:
                continue
            if (word + 1) * 32 <= rows * bits:
                value = f"ByteVector.fromArray(B, in, ip + {64 * word}).reinterpretAsInts()"
            else:
                value = (f"(IntVector) ByteVector.fromArray(HALF, in, ip + {64 * word})"
                         ".reinterpretAsShorts().convertShape(ZERO_EXTEND_S2I, S, 0)")
            yield f"IntVector w{word} = {value};"
            loaded.add(word)
        value = shift(f"w{first}", -offset)
        if last != first:
            value += f".or({shift(f'w{last}', 32 - offset)})"
        if needs_mask(row, bits, rows):
            value += f".and({(1 << bits) - 1})"
        if mode == STRICTLY_SORTED:
            # Restore the mandatory increment after extracting the field, before the scan.
            value += ".add(ONE)"
        if mode != PLAIN:
            yield f"IntVector v{row} = {value};"
        else:
            yield f"{value}.intoArray(out, op + {16 * row});"
    if mode != PLAIN:
        yield from prefix_sums(rows)


OPERATIONS = (("pack", "compress", PACK_ARGS, pack), ("unpack", "decompress", UNPACK_ARGS, unpack))
MODES = (PLAIN, SORTED, STRICTLY_SORTED)


def dispatch(method, args, mode, *, fallback=False):
    suffix = "" if mode == PLAIN else mode
    initial = ", int initial" if suffix else ""
    extra = ", initial" if suffix else ""
    # The fallback shares one dispatcher class across modes. Each vector dispatcher covers one mode.
    dispatcher = method + suffix if fallback else method
    method += suffix

    # Split the switch to keep both halves below HotSpot's hot inlining limit.
    call = f"(in, ip, out, op, bits{extra});"
    yield f"static void {dispatcher}({args}, int bits{initial}) {{"
    yield f"if (bits <= 16) {{ {dispatcher}Low{call} }} else {{ {dispatcher}High{call} }}"
    yield "}"
    for half, start in (("Low", 1), ("High", 17)):
        yield f"private static void {dispatcher}{half}({args}, int bits{initial}) {{"
        yield "switch (bits) {"
        for bits in range(start, start + 16):
            if fallback:
                # Return from each case to keep the switch compact.
                yield f"case {bits} -> {{ Block256FallbackWidth{bits}.{method}(in, ip, out, op{extra}); return; }}"
            else:
                yield f"case {bits} -> Block256Vector512Width{bits}.{method}(in, ip, out, op{extra});"
        yield 'default -> throw new IllegalArgumentException("Invalid width");'
        yield "}"
        yield "}"


def vector512_dispatcher(mode):
    name = f"Block256Vector512{mode}Dispatch"
    yield "package io.github.sherman.bitpacking;"
    yield "// Generated by tools/plain256/generate.py. Keep each width call static."
    yield f"final class {name} {{"
    yield f"private {name}() {{}}"
    for _, method, args, _ in OPERATIONS:
        yield from dispatch(method, args, mode)
    yield "}"


def vector512_width(bits):
    yield """package io.github.sherman.bitpacking;

import static io.github.sherman.bitpacking.Block256Vector512Support.*;
import static io.github.sherman.bitpacking.Block256Vector512Support.Deltas.*;
import static jdk.incubator.vector.VectorOperators.*;

import jdk.incubator.vector.*;

// Generated by tools/plain256/generate.py. One logical block is 16 rows of 16 integers."""
    yield f"final class Block256Vector512Width{bits} {{"
    yield f"private Block256Vector512Width{bits}() {{}}"
    for direction, method, args, kernel in OPERATIONS:
        for mode in MODES:
            suffix = "" if mode == PLAIN else mode
            initial = ", int initial" if suffix else ""
            # Sorted decoding scans all 16 rows before propagating the carry.
            rows = 16 if suffix and direction == "unpack" else ROWS[direction].get(bits, 16)
            yield f"static void {method}{suffix}({args}{initial}) {{"
            if suffix:
                state = "previous" if direction == "pack" else "carry"
                yield f"IntVector {state} = IntVector.broadcast(S, initial);"
            if rows != 16:
                assert 16 % rows == 0 and rows * bits % 32 == 0
                yield f"for (int group = 0; group < {16 // rows}; group++) {{"
            yield from kernel(bits, rows, mode)
            if rows != 16:
                values, size = 16 * rows, 2 * rows * bits
                src, dst = (values, size) if direction == "pack" else (size, values)
                yield f"ip += {src};"
                yield f"op += {dst};"
                yield "}"
            yield "}"
    yield "}"


def vector512_support():
    yield """package io.github.sherman.bitpacking;

import jdk.incubator.vector.*;

// Generated by tools/plain256/generate.py. Shared by all 32 widths.
final class Block256Vector512Support {
    private Block256Vector512Support() {}

    static final VectorSpecies<Integer> S = IntVector.SPECIES_512;
    static final VectorSpecies<Byte> B = ByteVector.SPECIES_512;
    static final VectorSpecies<Byte> HALF = ByteVector.SPECIES_256;
    static final VectorSpecies<Short> SHORTS = ShortVector.SPECIES_256;

    // Plain blocks never need to initialize the difference and prefix-sum vectors.
    static final class Deltas {
        private Deltas() {}

        static final IntVector ONE = IntVector.broadcast(S, 1);
        // Select previous[15] followed by current[0..14] for adjacent differences.
        static final IntVector PREVIOUS_INDEX = IntVector.zero(S).addIndex(1).add(15);
        static final IntVector END = IntVector.broadcast(S, 15);
        static final IntVector ZERO = IntVector.zero(S);
        // After summing lane pairs, add the sum 1, 2 or 4 pairs back. Index 16 selects ZERO[0]."""
    for distance in (1, 2, 4):
        indices = [2 * (i // 2 - distance) + 1 if i >= 2 * distance else 16 for i in range(16)]
        values = ", ".join(map(str, indices))
        yield f"static final IntVector INDEX{distance} = IntVector.fromArray(S, new int[]{{{values}}}, 0);"
    yield "}"
    yield "}"


def write_class(name, lines):
    (PACKAGE / f"{name}.java").write_text("\n".join(lines) + "\n", encoding="utf-8")


def pack_eight_lanes(bits, mode=PLAIN, *, first_row=0, stop=16):
    """Pack a prefix of the first eight streams, or finish them and pack the next eight."""
    if mode == PLAIN and bits == 32:
        # A full-width block is already in output order. Copy consecutive vectors.
        for index in range(0, 256, 8):
            yield f"IntVector.fromArray(S, in, ip + {index}).reinterpretAsBytes().intoArray(out, op + {4 * index});"
            if index != 248:
                yield LOAD_FENCE
        return

    # Only invert completed output. A carry still contains reversed differences.
    invert = mode == STRICTLY_SORTED
    if invert and stop == 16:
        yield "// current - previous - 1 == ~(previous - current), including wraparound."
        yield "// Pack reversed differences and invert each completed word once."
    result = "acc.not()" if invert else "acc"
    # If the helpers write complete words, use the same explicit shape at
    # every full-word store. With mixed 128- and 256-bit stores, HotSpot 25
    # can otherwise leave a temporary byte[32] after inlining (see 27 and 30
    # bits in docs/performance-lessons.md).
    stored = (f"((ByteVector) {result}.reinterpretShape(ByteVector.SPECIES_256, 0))" if stop < 16 or first_row * bits >= 32
              else f"{result}.reinterpretAsBytes()")
    yield "IntVector x, acc;"
    if first_row:
        # A helper stores completed words and returns any unfinished word.
        args = "in, ip, out, op, initial" if first_row * bits >= 32 else "in, ip, initial"
        lhs = "acc = " if first_row * bits % 32 else ""
        callee = "firstRows" if stop == 16 else f"first{first_row}Rows"
        yield f"{lhs}{callee}{mode}({args});"
    # At 1–3 bits a word holds at least ten deltas. Shorten the OR chain and
    # allow C2 to schedule loads freely. Per-row fences caused spills here.
    balanced = mode != PLAIN and bits <= 3
    lanes = (0, 8) if stop == 16 else (0,)
    for lane in lanes:
        start = first_row if lane == 0 else 0
        terms = ["acc"] if start else []
        for row in range(start, stop):
            word, offset = divmod(row * bits, 32)
            remaining = 32 - offset
            index = 16 * row + lane
            value = f"IntVector.fromArray(S, in, ip + {index})"
            mask = f".and({(1 << bits) - 1})" if needs_mask(row, bits, 16) else ""
            if mode == PLAIN:
                yield f"x = {value}{mask};"
            else:
                # Only the very first lane needs the caller's predecessor.
                previous = (f"IntVector.fromArray(S, in, ip + {index - 1})" if index
                            else "x.rearrange(PREVIOUS).withLane(0, initial)")
                yield f"x = {value};"
                yield f"x = {previous}.sub(x);" if invert else f"x = x.sub({previous});"
                if mask:
                    yield f"x = x{mask};"
            part = "x.add(x)" if offset == 1 else shift("x", offset)
            if balanced:
                if bits >= remaining or row + 1 == stop:
                    yield f"acc = {combine(terms + [part])};"
                    terms = ["acc"] if bits > remaining else []
                else:
                    yield f"IntVector p{index} = {part};"
                    terms.append(f"p{index}")
            else:
                yield "acc = x;" if offset == 0 else f"acc = acc.or({part});"
            if bits >= remaining:
                yield f"{stored}.intoArray(out, op + {64 * word + 4 * lane});"
                if bits > remaining:
                    yield f"acc = {shift('x', -remaining)};"
            if row == 15 and bits % 2:
                # The two eight-lane tails occupy adjacent halves of the last 32 bytes.
                dest = 64 * (bits // 2) + 2 * lane
                yield (f"((ShortVector) {result}.convertShape(I2S, ShortVector.SPECIES_128, 0))"
                       f".reinterpretAsBytes().intoArray(out, op + {dest});")
            # Only plain compression also fences between the two groups.
            if not balanced and (row != 15 or (mode == PLAIN and lane != lanes[-1])):
                yield LOAD_FENCE


def load_eight_lanes(bits, word, lane):
    if word < bits // 2:
        return f"ByteVector.fromArray(B, in, ip + {64 * word + 4 * lane}).reinterpretAsInts()"
    # Odd widths end with two adjacent 16-byte vectors of unsigned shorts.
    return (f"(IntVector) ByteVector.fromArray(ByteVector.SPECIES_128, in, ip + {64 * word + 2 * lane})"
            ".reinterpretAsShorts().convertShape(ZERO_EXTEND_S2I, S, 0)")


def unpack_eight_lanes(bits):
    """Write both halves of each row consecutively, including fields spanning two words."""
    if bits <= 2:
        # All rows share a single word per stream. Reload once per four rows
        # to limit the number of live vectors without spilling on HotSpot 25.
        for start in range(0, 16, 4):
            yield "{"
            for lane in (0, 8):
                yield f"IntVector v{lane} = {load_eight_lanes(bits, 0, lane)};"
            for row in range(start, start + 4):
                for lane in (0, 8):
                    value = shift(f"v{lane}", -row * bits)
                    if needs_mask(row, bits, 16):
                        value += f".and({(1 << bits) - 1})"
                    yield f"{value}.intoArray(out, op + {row * 16 + lane});"
            if start + 4 < 16:
                yield LOAD_FENCE
            yield "}"
        return

    loaded = set()
    for row in range(16):
        first, offset = divmod(row * bits, 32)
        last = ((row + 1) * bits - 1) // 32
        for lane in (0, 8):
            for word in range(first, last + 1):
                if (word, lane) not in loaded:
                    yield f"IntVector v{word}_{lane} = {load_eight_lanes(bits, word, lane)};"
                    loaded.add((word, lane))
            value = shift(f"v{first}_{lane}", -offset)
            if last != first:
                high = f"v{last}_{lane}"
                part = f"{high}.add({high})" if offset == 31 else shift(high, 32 - offset)
                value += f".or({part})"
            if needs_mask(row, bits, 16):
                value += f".and({(1 << bits) - 1})"
            yield f"{value}.intoArray(out, op + {row * 16 + lane});"
        if row != 15:
            yield LOAD_FENCE


SCALAR_MODE = {PLAIN: "PLAIN", SORTED: "SORTED", STRICTLY_SORTED: "STRICTLY_SORTED"}


def fallback_dispatchers():
    for _, method, args, _ in OPERATIONS:
        for mode in MODES:
            yield from dispatch(method, args, mode, fallback=True)


def preferred_packer(bits, mode):
    init = "0" if mode == PLAIN else "initial"
    yield f"if (!USE_PREFERRED) {{ packStreams(in, src, out, dst, {bits}, {SCALAR_MODE[mode]}, {init}); return; }}"
    words = range((bits + 1) // 2)
    groups = (words,)
    # Two shorter loops avoid spills on HotSpot 25 with AVX2. Both load a field spanning the split.
    if bits in (26, 30, 31):
        mid = (len(words) + 1) // 2
        groups = words[:mid], words[mid:]
    # FULL_GROUPS guarantees that LANES divides 16. With < 16, HotSpot 25
    # unrolls both AVX2 groups, duplicating bounds checks and spilling vectors.
    for group in groups:
        if mode != PLAIN and bits in ADVANCE_SORTED_INPUT:
            yield "// ip tracks src + lane. Recomputing it each pass can make HotSpot 25"
            yield "// save src in an XMM register on AVX2. Advancing ip directly avoids"
            yield "// waiting for that value before the second pass can load input."
            yield "for (int lane = 0, ip = src; lane != 16; lane += LANES, ip += LANES) {"
        else:
            yield "for (int lane = 0; lane != 16; lane += LANES) {"
            yield "int ip = src + lane;"
        if bits > 1:
            yield "int op = dst + 4 * lane;"
        yield from pack(bits, 16, mode, preferred=True, words=group)
        yield "}"


def preferred_unpacker(bits):
    yield f"if (!USE_PREFERRED) {{ unpackStreams(in, src, out, dst, {bits}); return; }}"
    yield "for (int lane = 0; lane != 16; lane += LANES) {"
    if bits > 1:
        yield "int ip = src + 4 * lane;"
    yield "int op = dst + lane;"
    yield from unpack(bits, 16, PLAIN, preferred=True)
    yield "}"


def sorted_helper_ends(bits):
    """Exclusive row ends for the helpers in the first group of eight streams."""
    # Large kernels can exhaust C1's virtual registers on HotSpot 25. Keep each
    # helper below FreqInlineSize and nest the calls before any vector work.
    # Three consecutive calls can hit NodeCountInliningCutoff and box the carry.
    # The 16- and 32-bit kernels need less code because no field spans words.
    if bits == 16:
        return ()
    if bits <= 10:
        return (3,)
    if bits <= 14 or bits == 32:
        return (4,)
    return (3, 6, 9)


def first_rows(bits, mode, ends):
    """Generate the part of the first group that C2 inlines into the encoder."""
    for i in reversed(range(len(ends))):
        start = ends[i - 1] if i else 0
        end = ends[i]
        name = "firstRows" if end == ends[-1] else f"first{end}Rows"
        args = PACK_ARGS if end * bits >= 32 else "int[] in, int ip"
        returns = "IntVector" if end * bits % 32 else "void"
        if end * bits < 32:
            yield "// Keep the encoder small enough for C1. C2 inlines this first partial word."
        elif end != ends[-1]:
            yield f"// Write the complete words in the first {end} rows and return the carry."
        elif len(ends) > 1:
            yield "// Nest the calls before the vector operations so C2 can inline all three helpers."
        else:
            yield "// Keep the encoder small enough for C1. C2 inlines these first rows."
        yield f"private static {returns} {name}{mode}({args}, int initial) {{"
        yield from pack_eight_lanes(bits, mode, first_row=start, stop=end)
        if returns != "void":
            yield "return acc;"
        yield "}"


def width_kernel(bits):
    yield """package io.github.sherman.bitpacking;

import static io.github.sherman.bitpacking.Block256Fallback.*;
import static io.github.sherman.bitpacking.KernelConfig.*;
import static io.github.sherman.bitpacking.PreferredVectorSupport.LONG;
import static io.github.sherman.bitpacking.PreferredVectorSupport.head2;
import static io.github.sherman.bitpacking.PreferredVectorSupport.tail2;
import static io.github.sherman.bitpacking.PreferredVectorSupport.restore256;
import static jdk.incubator.vector.VectorOperators.*;

import java.lang.invoke.VarHandle;
import jdk.incubator.vector.*;

// Generated by tools/plain256/generate.py. Keep all 16 streams in the original order.
// On x86-64 AVX2, acquire fences keep C2 from moving loads across a group of stores
// and increasing register pressure. The guard excludes Arm and other species."""
    yield f"final class Block256FallbackWidth{bits} {{"
    yield f"private Block256FallbackWidth{bits}() {{}}"
    for mode in MODES:
        suffix = "" if mode == PLAIN else mode
        extra = ", int initial" if suffix else ""
        args = "in, ip, out, op" + (", initial" if suffix else "")
        generic_args = "int[] in, int src, byte[] out, int dst" + extra
        yield f"static void compress{suffix}({PACK_ARGS}{extra}) {{"
        condition = "USE_EIGHT_LANE_SORTED_PACK" if suffix else "EIGHT_LANES"
        yield f"if (!{condition}) {{ preferred{mode}({args}); return; }}"
        ends = sorted_helper_ends(bits) if suffix else ()
        yield from pack_eight_lanes(bits, mode, first_row=ends[-1] if ends else 0)
        yield "}"
        yield from first_rows(bits, mode, ends)
        yield f"private static void preferred{mode}({generic_args}) {{"
        yield from preferred_packer(bits, mode)
        yield "}"
    # All modes unpack the same fields. Sorted decoders restore prefix sums afterwards.
    yield f"static void decompress({UNPACK_ARGS}) {{"
    yield "if (!EIGHT_LANES) { preferredUnpack(in, ip, out, op); return; }"
    yield from unpack_eight_lanes(bits)
    yield "}"
    yield "private static void preferredUnpack(byte[] in, int src, int[] out, int dst) {"
    yield from preferred_unpacker(bits)
    yield "}"
    for suffix, step in ((SORTED, 0), (STRICTLY_SORTED, 1)):
        yield f"static void decompress{suffix}({UNPACK_ARGS}, int initial) {{"
        yield "decompress(in, ip, out, op);"
        yield f"restore256(out, op, initial, {step});"
        yield "}"
    yield "}"


def generate_fallback():
    source = PACKAGE / "Block256Fallback.java"
    marker = "    // Generated by tools/plain256/generate.py from here to the end of the class.\n"
    header, separator, _ = source.read_text(encoding="utf-8").partition(marker)
    if not separator:
        raise ValueError(f"Missing generation marker in {source}")
    source.write_text(header + marker + "\n".join([*fallback_dispatchers(), "}", ""]), encoding="utf-8")
    for bits in WIDTHS:
        write_class(f"Block256FallbackWidth{bits}", width_kernel(bits))


if __name__ == "__main__":
    write_class("Block256Vector512Support", vector512_support())
    for mode in MODES:
        write_class(f"Block256Vector512{mode}Dispatch", vector512_dispatcher(mode))
    for bits in WIDTHS:
        write_class(f"Block256Vector512Width{bits}", vector512_width(bits))
    generate_fallback()
