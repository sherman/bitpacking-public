import gzip
import io
import json
from contextlib import redirect_stdout
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from harness.runner import ForkSettings, make_schedule, measure_fork, run_schedule


class CollectorTest(unittest.TestCase):
    def test_successful_jmh_score_needs_fresh_worker_confirmation(self):
        settings = ForkSettings(2, "java", (), 1, "1s", 1, "1s", gc="serial")
        benchmark = "example.Codec.decode"
        with tempfile.TemporaryDirectory() as directory:
            result = Path(directory) / "jmh.json"
            result.with_suffix(".affinity").write_text("123\t0-23\t2\t0-23\tUseSerialGC\n")

            def launch(cmd, console, cpu):
                self.assertIn("-XX:+UseSerialGC", cmd)
                result.write_text(json.dumps([dict(benchmark=benchmark, threads=1, forks=1, secondaryMetrics={},
                                                   primaryMetric=dict(score=20, scoreUnit="ns/op", rawData=[[20]]))]))
                return ({"scaling_governor": "performance"},) * 2

            with patch("harness.runner.run_checked_fork", side_effect=launch), \
                    patch("harness.runner.worker_executor", return_value="/tmp/classes"), \
                    patch("harness.runner.os.sched_getaffinity", return_value={2}):
                with self.assertRaisesRegex(ValueError, "did not confirm worker affinity"):
                    measure_fork(settings, "baseline.jar", benchmark, {}, False, result, io.StringIO(), "")

    def test_guard_rejection_keeps_completed_forks_and_stops_collection(self):
        plan = make_schedule([{"name": "decode"}], seed=91, calibration_blocks=1, timing_blocks=1, profile_blocks=1)
        settings = ForkSettings(2, "java", (), 1, "1s", 1, "1s")
        benchmark = "example.Codec.decode"
        jars = {"A": "baseline.jar", "B": "candidate.jar"}
        attempts = []

        def case(entry):
            return entry["name"], benchmark, {}

        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory)

            def launch(cmd, console, cpu):
                self.assertEqual(cmd[0], "java")
                self.assertIn("-XX:+UseG1GC", cmd)
                self.assertIn(f"-Dharness.workerCpu={cpu}", cmd)
                self.assertEqual((out / "calibration.json").exists(), len(attempts) >= 4)
                attempts.append(cmd[cmd.index("-cp") + 1].split(":")[-1])
                if "-prof" in cmd:
                    console.write("Fork rejected: governor changed\n")
                    raise RuntimeError("governor changed")
                jmh = {"benchmark": benchmark, "threads": 1, "forks": 1, "secondaryMetrics": {},
                       "primaryMetric": {"score": 20, "scoreUnit": "ns/op", "rawData": [[20]]}}
                Path(cmd[cmd.index("-rff") + 1]).write_text(json.dumps([jmh]))
                proof = next(a.split("=", 1)[1] for a in cmd if a.startswith("-Dharness.affinityFile="))
                Path(proof).write_text("123\t0-23\t2\t0-23\tUseG1GC\n124\t2\t2\t0-23\tUseG1GC\n")
                return ({"scaling_governor": "performance"},) * 2

            with patch("harness.runner.run_checked_fork", side_effect=launch), patch("harness.runner.worker_executor", return_value="/tmp/classes"), \
                    patch("harness.runner.os.sched_getaffinity", return_value={2}), redirect_stdout(io.StringIO()):
                with self.assertRaisesRegex(RuntimeError, "governor changed"):
                    run_schedule(out, plan, jars, settings, case)

            rows = list(map(json.loads, (out / "forks.jsonl").read_text().splitlines()))
            expected = "AAAA" + plan[1]["order"]
            self.assertEqual(attempts, [jars[side] for side in expected + plan[2]["order"][0]])
            self.assertEqual("".join(row["build"] for row in rows), expected)
            for row in rows:
                self.assertEqual(row["gc"], "g1")
                self.assertEqual([w["worker_cpus"] for w in row["affinity"]["workers"]], ["2", "2"])
            self.assertEqual([row["stage"] for row in rows], ["calibration"] * 4 + ["timing"] * 4)
            with gzip.open(out / "console.txt.gz", "rt") as log:
                self.assertIn("Fork rejected: governor changed", log.read())

    def test_profile_forecast_is_frozen_before_profile_ab(self):
        plan = make_schedule([{"name": "decode"}], seed=3, calibration_blocks=1, timing_blocks=1,
                             profile_calibration_blocks=1, profile_blocks=8)
        with tempfile.TemporaryDirectory() as temp:
            out = Path(temp)
            def record(entry, settings, forks, *, profiled):
                stage = entry["stage"]
                self.assertEqual((out / "profile-calibration.json").exists(), stage == "profile")
                self.assertEqual(profiled, stage in ("profile", "profile_aa"))
                builds = "".join(f[0] for f in forks)
                self.assertEqual(builds, "AAAA" if stage in ("profile_aa", "calibration") else entry["order"])
                metrics = {k: {"score": 1} for k in ("cycles", "instructions", "gc.alloc.rate.norm")}
                return [dict(label=s, jmh={"primaryMetric": {"score": 1}, "secondaryMetrics": metrics})
                        for s in entry["order"]]
            with patch("harness.runner.fork_recorder") as recorder, redirect_stdout(io.StringIO()):
                recorder.return_value.__enter__.return_value = record
                run_schedule(out, plan, {"A": "a.jar", "B": "b.jar"}, None, lambda e: ("key", "test", {}),
                             profile_grid={k: [1] for k in ("cycles", "instructions", "gc.alloc.rate.norm")})
            forecast = json.loads((out / "profile-calibration.json").read_text())["cases"]["key"]
            self.assertEqual(forecast["blocks"], 8)
            self.assertEqual(forecast["detection"]["cycles"], {"1": 1.0})
