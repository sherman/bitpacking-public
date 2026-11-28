#!/bin/bash
set -eu
out=$1
jdk=$2
src=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$src" rev-parse --show-toplevel)
jar="$root/benchmarks/results/f61c04c-plain/data/builds/baseline.jar"
mkdir -p "$out/affinity" "$out/counters"
cp "$root/target/generated-sources/annotations/io/github/sherman/bitpacking/jmh_generated/VectorCodecBenchmark_decompress_jmhTest.java" "$out/"
patch -d "$out" -p0 -i "$src/worker-counters.patch"
"$jdk/bin/javac" -proc:none -cp "$jar" -d "$out/affinity" "$src/VectorCodecBenchmark_jmhType.java"
"$jdk/bin/javac" -proc:none -cp "$jar" -d "$out/counters" "$src/WorkerCounters.java" "$out/VectorCodecBenchmark_decompress_jmhTest.java"
cc -O2 -shared -fPIC -I"$jdk/include" -I"$jdk/include/linux" -o "$out/counters.so" "$src/counters.c"
