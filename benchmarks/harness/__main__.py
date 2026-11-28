"""Run one JMH fork using the paired harness's CPU and GC settings."""
import argparse
import json
from pathlib import Path
import sys
import tempfile

from .cpu_policy import start_run
from .runner import ForkSettings, GC_OPTIONS, measure_fork, utc


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("benchmark", help="Fully qualified JMH benchmark method")
    parser.add_argument("-p", metavar="NAME=VALUE", action="append", default=[])
    parser.add_argument("--cpu", type=int, default=2, help="Logical CPU for the benchmark worker (default 2)")
    parser.add_argument("--gc", choices=GC_OPTIONS, default="g1", help="HotSpot garbage collector (default g1)")
    parser.add_argument("--profile", action="store_true", help="Collect fork-wide perfnorm and gc metrics")
    args = parser.parse_args()
    params = {}
    for assignment in args.p:
        key, sep, value = assignment.partition("=")
        if not sep or not key or not value or "," in value:
            parser.error(f"Expected one value per -p NAME=VALUE, got {assignment!r}")
        params[key] = value
    start_run(args.cpu)
    settings = ForkSettings(args.cpu, "java", ("--add-modules=jdk.incubator.vector",),
                            5, "1s", 3, "1s", gc=args.gc)
    with tempfile.TemporaryDirectory(prefix="jmh-fork-") as tmp:
        row = measure_fork(settings, args.jar, args.benchmark, params, args.profile,
                           Path(tmp) / "jmh.json", sys.stderr, utc())
    print(json.dumps(row, indent=2))


if __name__ == "__main__":
    main()
