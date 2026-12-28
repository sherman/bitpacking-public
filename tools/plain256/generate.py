"""Regenerate the 256-value kernels, then run mvn spotless:apply from the repository root."""

from pathlib import Path


PACKAGE = Path(__file__).resolve().parents[2] / "src/main/java/io/github/sherman/bitpacking"
PLAIN = "Plain"
SORTED = "Sorted"
STRICTLY_SORTED = "StrictlySorted"

# Both sorted modes specialize the same widths. Other widths go directly to
# the shared preferred-width kernels without a second width switch.
SORTED_EIGHT_LANE_BITS = (4, 8, *range(11, 16), *range(17, 33))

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
                    if row:
                        previous = f"IntVector.fromArray(S, in, ip + {16 * row - 1})"
                    else:
                        previous = ("lane == 0 ? x0.rearrange(PREVIOUS).withLane(0, initial)"
                                    " : IntVector.fromArray(S, in, ip - 1)")
                    # The step is zero for sorted (mode 1), one for strictly sorted (mode 2).
                    value = f"(mode == PLAIN ? x{row} : x{row}.sub({previous}).sub(mode - 1))"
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


def dispatch(direction, args, initial="", extra="", fallback_mode=None):
    # Split the switch to keep both halves below HotSpot's hot inlining limit.
    call = f"(in, ip, out, op, bits{extra});"
    yield f"static void {direction}({args}, int bits{initial}) {{"
    yield f"if (bits <= 16) {{ {direction}Low{call} }} else {{ {direction}High{call} }}"
    yield "}"
    for suffix, start in (("Low", 1), ("High", 17)):
        yield f"private static void {direction}{suffix}({args}, int bits{initial}) {{"
        yield "switch (bits) {"
        for bits in range(start, start + 16):
            if fallback_mode and bits not in SORTED_EIGHT_LANE_BITS:
                yield f"case {bits} -> Fallback256.pack{bits}(in, ip, out, op, KernelConfig.{fallback_mode}, initial);"
            else:
                yield f"case {bits} -> {direction}{bits}(in, ip, out, op{extra});"
        yield 'default -> throw new IllegalArgumentException("Invalid width");'
        yield "}"
        yield "}"


def methods(direction, args, kernel, mode):
    sorted_mode = mode != PLAIN
    initial = ", int initial" if sorted_mode else ""
    extra = ", initial" if sorted_mode else ""
    yield from dispatch(direction, args, initial, extra)
    for bits in range(1, 33):
        # Sorted decoding scans all 16 rows before propagating the carry.
        rows = 16 if sorted_mode and direction == "unpack" else ROWS[direction].get(bits, 16)
        yield f"private static void {direction}{bits}({args}{initial}) {{"
        if sorted_mode:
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


def sorted_constants(mode):
    if mode == STRICTLY_SORTED:
        yield "private static final IntVector ONE = IntVector.broadcast(S, 1);"
    yield "// Select previous[15] followed by current[0..14] for adjacent differences."
    yield "static final IntVector PREVIOUS_INDEX = IntVector.zero(S).addIndex(1).add(15);"
    yield "private static final IntVector END = IntVector.broadcast(S, 15);"
    yield "private static final IntVector ZERO = IntVector.zero(S);"
    yield "// After summing lane pairs, add the sum 1, 2 or 4 pairs back. Index 16 selects ZERO[0]."
    for distance in (1, 2, 4):
        indices = [2 * (i // 2 - distance) + 1 if i >= 2 * distance else 16 for i in range(16)]
        values = ", ".join(map(str, indices))
        yield f"private static final IntVector INDEX{distance} = IntVector.fromArray(S, new int[]{{{values}}}, 0);"


def generate(mode):
    name = f"{mode}256Kernels"
    header = f"""package io.github.sherman.bitpacking;

import static jdk.incubator.vector.VectorOperators.*;

import jdk.incubator.vector.*;

// Generated by generate.py. One logical block is 16 rows of 16 integers.
final class {name} {{
    private static final VectorSpecies<Integer> S = IntVector.SPECIES_512;
    private static final VectorSpecies<Byte> B = ByteVector.SPECIES_512;
    private static final VectorSpecies<Byte> HALF = ByteVector.SPECIES_256;
    private static final VectorSpecies<Short> SHORTS = ShortVector.SPECIES_256;"""
    constants = sorted_constants(mode) if mode != PLAIN else ()
    encoding = methods("pack", "int[] in, int ip, byte[] out, int op", pack, mode)
    decoding = methods("unpack", "byte[] in, int ip, int[] out, int op", unpack, mode)
    lines = [header, *constants, f"private {name}() {{}}", *encoding, *decoding, "}", ""]
    (PACKAGE / f"{name}.java").write_text("\n".join(lines), encoding="utf-8")


def pack_eight_lanes(bits, mode=PLAIN, lanes=(0, 8)):
    """Unroll one or both halves of a 16-stream block, carrying split fields once."""
    if mode == PLAIN and bits == 32:
        # A full-width block is already in output order. Copy consecutive vectors.
        for index in range(0, 256, 8):
            yield f"IntVector.fromArray(S, in, ip + {index}).reinterpretAsBytes().intoArray(out, op + {4 * index});"
            if index != 248:
                yield LOAD_FENCE
        return

    yield "IntVector x, acc;"
    for lane in lanes:
        for row in range(16):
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
                step = ".sub(1)" if mode == STRICTLY_SORTED else ""
                yield f"x = {value};"
                yield f"x = x.sub({previous}){step};"
                if mask:
                    yield f"x = x{mask};"
            if offset == 0:
                yield "acc = x;"
            else:
                part = "x.add(x)" if offset == 1 else shift("x", offset)
                yield f"acc = acc.or({part});"
            if bits >= remaining:
                yield f"acc.reinterpretAsBytes().intoArray(out, op + {64 * word + 4 * lane});"
                if bits > remaining:
                    yield f"acc = {shift('x', -remaining)};"
            if row == 15 and bits % 2:
                # The two eight-lane tails occupy adjacent halves of the last 32 bytes.
                dest = 64 * (bits // 2) + 2 * lane
                yield (f"((ShortVector) acc.convertShape(I2S, ShortVector.SPECIES_128, 0))"
                       f".reinterpretAsBytes().intoArray(out, op + {dest});")
            # Separate consecutive rows within each helper. Only plain packing puts both halves in one helper.
            if row != 15 or lane != lanes[-1]:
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


def write_eight_lane_class(name, fields, methods):
    header = f"""package io.github.sherman.bitpacking;

import static jdk.incubator.vector.VectorOperators.*;

import java.lang.invoke.VarHandle;
import jdk.incubator.vector.*;

// Generated by tools/plain256/generate.py. Keep all 16 streams, eight lanes at a time.
// On HotSpot 25 with AVX2, acquire fences limit how many loads the compiler
// schedules ahead of the stores. This avoids vector spills without hardware fences.
final class {name} {{
    private static final VectorSpecies<Integer> S = IntVector.SPECIES_PREFERRED;
    {fields}
    private {name}() {{}}"""
    (PACKAGE / f"{name}.java").write_text("\n".join([header, *methods, "}", ""]), encoding="utf-8")


def eight_lane_methods(direction, args, kernel):
    yield from dispatch(direction, args)
    for bits in range(1, 33):
        yield f"private static void {direction}{bits}({args}) {{"
        yield from kernel(bits)
        yield "}"


def sorted_eight_lane_packers(mode):
    args = "int[] in, int ip, byte[] out, int op"
    fallback = "SORTED" if mode == SORTED else "STRICTLY_SORTED"
    yield from dispatch("pack", args, ", int initial", ", initial", fallback)
    for bits in SORTED_EIGHT_LANE_BITS:
        # Keep each group of eight streams in a separate method to limit register pressure.
        yield f"private static void pack{bits}({args}, int initial) {{"
        yield f"left{bits}(in, ip, out, op, initial);"
        yield f"right{bits}(in, ip, out, op, initial);"
        yield "}"
        for side, lane in (("left", 0), ("right", 8)):
            yield f"private static void {side}{bits}({args}, int initial) {{"
            yield from pack_eight_lanes(bits, mode, (lane,))
            yield "}"


def generate_eight_lane():
    packers = eight_lane_methods("pack", "int[] in, int ip, byte[] out, int op", pack_eight_lanes)
    write_eight_lane_class("Plain256EightLaneKernels", "", packers)
    previous = "private static final VectorShuffle<Integer> PREVIOUS = VectorShuffle.fromOp(S, i -> Math.max(i - 1, 0));"
    for mode in (SORTED, STRICTLY_SORTED):
        write_eight_lane_class(f"{mode}256EightLaneKernels", previous, sorted_eight_lane_packers(mode))

    # All three modes unpack the same fields. Sorted decoders restore prefix sums afterwards.
    unpackers = eight_lane_methods("unpack", "byte[] in, int ip, int[] out, int op", unpack_eight_lanes)
    write_eight_lane_class("EightLane256Unpacker", "private static final VectorSpecies<Byte> B = ByteVector.SPECIES_PREFERRED;", unpackers)


def preferred_methods(direction, kernel):
    # One set of shifts for all modes. Deltas are computed on load and restored after extraction.
    packing = direction == "pack"
    arrays = "int[] in, int src, byte[] out, int dst" if packing else "byte[] in, int src, int[] out, int dst"
    params = ", int mode, int initial" if packing else ""
    extra = ", mode, initial" if packing else ""
    # Keep both pack switches below the default HotSpot hot inlining limit.
    if packing:
        call = "(in, src, out, dst, bits, mode, initial);"
        yield f"private static void packPreferred({arrays}, int bits{params}) {{"
        yield f"if (bits <= 16) {{ packLow{call} }} else {{ packHigh{call} }}"
        yield "}"
        switches = (("packLow", 1, 16), ("packHigh", 17, 32))
    else:
        switches = (("unpackPreferred", 1, 32),)
    for name, first, last in switches:
        yield f"private static void {name}({arrays}, int bits{params}) {{"
        yield "switch (bits) {"
        for bits in range(first, last + 1):
            yield f"case {bits} -> {direction}{bits}(in, src, out, dst{extra});"
        yield 'default -> throw new IllegalArgumentException("Invalid width");'
        yield "}"
        yield "}"
    for bits in range(1, 33):
        # Only the packers reused by the two eight-lane dispatchers need package access.
        visibility = "" if packing and bits not in SORTED_EIGHT_LANE_BITS else "private "
        yield f"{visibility}static void {direction}{bits}({arrays}{params}) {{"
        # Two shorter loops avoid vector spills at these widths on HotSpot 25 with AVX2.
        # A field spanning the split is loaded by both loops.
        if packing and bits in (26, 30, 31):
            words = range((bits + 1) // 2)
            middle = (len(words) + 1) // 2
            for group in (words[:middle], words[middle:]):
                body = pack(bits, 16, PLAIN, preferred=True, words=group)
                yield from preferred_group(bits, packing, body)
        else:
            yield from preferred_group(bits, packing, kernel(bits, 16, PLAIN, preferred=True))
        yield "}"


def preferred_group(bits, packing, body):
    # FULL_GROUPS guarantees that LANES divides 16. With < 16, HotSpot 25
    # unrolls both AVX2 groups, duplicating bounds checks and spilling vectors.
    yield "for (int lane = 0; lane != 16; lane += LANES) {"
    if packing:
        yield "int ip = src + lane;"
        if bits > 1:
            yield "int op = dst + 4 * lane;"
    else:
        if bits > 1:
            yield "int ip = src + 4 * lane;"
        yield "int op = dst + lane;"
    yield from body
    yield "}"


def generate_fallback():
    source = PACKAGE / "Fallback256.java"
    marker = "    // Generated by tools/plain256/generate.py from here to the end of the class.\n"
    header, separator, _ = source.read_text(encoding="utf-8").partition(marker)
    if not separator:
        raise ValueError(f"Missing generation marker in {source}")
    lines = [*preferred_methods("pack", pack), *preferred_methods("unpack", unpack), "}", ""]
    source.write_text(header + marker + "\n".join(lines), encoding="utf-8")


if __name__ == "__main__":
    for mode in (PLAIN, SORTED, STRICTLY_SORTED):
        generate(mode)
    generate_eight_lane()
    generate_fallback()
