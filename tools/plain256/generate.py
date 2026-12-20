"""Regenerate the 256-value kernels, then run mvn spotless:apply from the repository root."""

from pathlib import Path


PACKAGE = Path(__file__).resolve().parents[2] / "src/main/java/io/github/sherman/bitpacking"
PLAIN = "Plain"
SORTED = "Sorted"
STRICTLY_SORTED = "StrictlySorted"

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


def pack(bits, rows, mode):
    loaded = set()
    for start in range(0, rows * bits, 32):
        stop = min(start + 32, rows * bits)
        word = start // 32
        terms = []
        # A field crossing a word boundary contributes to both adjacent words.
        for row in range(start // bits, (stop - 1) // bits + 1):
            if row not in loaded:
                value = f"IntVector.fromArray(S, in, ip + {16 * row})"
                if mode != PLAIN:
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


def unpack(bits, rows, mode):
    loaded = set()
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


def methods(direction, args, kernel, mode):
    sorted_mode = mode != PLAIN
    initial = ", int initial" if sorted_mode else ""
    extra = ", initial" if sorted_mode else ""
    call = f"(in, ip, out, op, bits{extra});"
    yield f"static void {direction}({args}, int bits{initial}) {{"
    yield f"if (bits <= 16) {{ {direction}Low{call} }} else {{ {direction}High{call} }}"
    yield "}"
    for suffix, start in (("Low", 1), ("High", 17)):
        yield f"private static void {direction}{suffix}({args}, int bits{initial}) {{"
        yield "switch (bits) {"
        for bits in range(start, start + 16):
            yield f"case {bits} -> {direction}{bits}(in, ip, out, op{extra});"
        yield 'default -> throw new IllegalArgumentException("Invalid width");'
        yield "}"
        yield "}"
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


if __name__ == "__main__":
    for mode in (PLAIN, SORTED, STRICTLY_SORTED):
        generate(mode)
