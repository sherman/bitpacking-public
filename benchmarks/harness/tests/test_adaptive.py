from collections import Counter
from contextlib import redirect_stdout
from dataclasses import replace
import io
import json
import math
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

from harness.adaptive import BudgetPolicy, main, read_cases, run_adaptive_schedule, select_budget
from harness.analysis import COUNTERS
from harness.report import generate_report
from harness.runner import ForkSettings


def pilot(stage, effect=0):
    rows = []
    for label in "ABBA":
        time = 100 * math.exp(effect if label == "B" else 0)
        metrics = {k: {"score": 0 if k == "gc.alloc.rate.norm" else 100} for k in COUNTERS}
        rows.append(dict(label=label, stage=stage, build="A",
                         jmh=dict(primaryMetric={"score": time}, secondaryMetrics=metrics)))
    return rows


class BudgetTests(unittest.TestCase):
    def test_smallest_stable_noisy_and_capped_timing_budgets(self):
        policy = BudgetPolicy({"time": 5}, 0.8, 4, 10, 2)

        def choose(noise, policy=policy):
            rows = [pilot("calibration", effect) for effect in noise]
            return select_budget("timing", rows, policy, draws=200, recheck_draws=200)

        self.assertEqual(choose([0, 0])["selected_blocks"], 6)
        self.assertEqual(choose([0, 0], replace(policy, min_blocks=8))["selected_blocks"], 8)
        noisy = choose([0, 0.07])
        self.assertEqual(noisy["selected_blocks"], 9)
        self.assertEqual([c["blocks"] for c in noisy["candidates"]], list(range(4, 10)))
        self.assertEqual(noisy["estimated_power"], {"time": 0.81})
        self.assertTrue(noisy["target_met"])
        self.assertIsNone(noisy["fallback"])
        capped = choose([0.7, 0.7], replace(policy, max_blocks=8))
        self.assertEqual(capped["selected_blocks"], 8)
        self.assertFalse(capped["target_met"])
        self.assertEqual(capped["fallback"], "run_at_max")

    def test_profile_uses_all_three_holm_tests_for_one_or_multiple_targets(self):
        for targets in ({"cycles": 0.37}, {"instructions": 0.12, "gc.alloc.rate.norm": 0.0003}):
            policy = BudgetPolicy(targets, 0.8, 6, 10, 1)
            decision = select_budget("profile", [pilot("profile_aa")], policy, draws=40, recheck_draws=40)
            self.assertEqual(decision["selected_blocks"], 7)
            self.assertEqual(decision["candidates"][0]["power"], dict.fromkeys(targets, 0))
            self.assertEqual(decision["estimated_power"], dict.fromkeys(targets, 1))

    def test_noisy_target_limits_a_multi_counter_plan(self):
        rows = pilot("profile_aa")
        for row in rows:
            if row["label"] == "B":
                row["jmh"]["secondaryMetrics"]["gc.alloc.rate.norm"]["score"] = 40
        policy = BudgetPolicy({"cycles": 5, "gc.alloc.rate.norm": 0.5}, 0.8, 7, 8, 1)
        choice = select_budget("profile", [rows], policy, draws=200, recheck_draws=200)
        self.assertEqual(choice["estimated_power"]["cycles"], 1)
        self.assertLess(choice["estimated_power"]["gc.alloc.rate.norm"], 0.8)
        self.assertEqual(choice["fallback"], "run_at_max")

    def test_times_two_distinct_target_effects_below_the_mde_grid_resolution(self):
        groups = [pilot("calibration", 0.0002)]
        for pct, passes in ((0.01, False), (0.03, True)):
            policy = BudgetPolicy({"time": pct}, 0.8, 6, 6, 1)
            choice = select_budget("timing", groups, policy, draws=200, recheck_draws=200)
            self.assertEqual(choice["target_met"], passes)

    def test_refines_both_sides_of_threshold_before_deciding(self):
        # Six blocks initially pass and then fail. Seven initially fail and then pass.
        policy = BudgetPolicy({"time": 0.37}, 0.8, 6, 8, 1, power_margin=0.05)
        with patch("harness.adaptive.timing_power", side_effect=[0.86, 0.84, 0.84, 0.86]) as estimate:
            choice = select_budget("timing", [pilot("calibration")], policy)
        self.assertEqual(choice["selected_blocks"], 7)
        self.assertEqual([call.kwargs["draws"] for call in estimate.call_args_list], [2000, 50000] * 2)
        self.assertEqual([c["initial_power"]["time"] for c in choice["candidates"]], [0.86, 0.84])
        self.assertEqual([c["power"]["time"] for c in choice["candidates"]], [0.84, 0.86])
        with patch("harness.adaptive.timing_power", return_value=0.81):
            choice = select_budget("timing", [pilot("calibration")], replace(policy, max_blocks=6))
        self.assertTrue(choice["target_met"])
        self.assertFalse(choice["selection_threshold_met"])
        self.assertEqual(choice["fallback"], "run_at_max")
        with patch("harness.adaptive.timing_power", return_value=0.85):
            choice = select_budget("timing", [pilot("calibration")], policy)
        self.assertEqual(choice["selected_blocks"], 6)
        self.assertTrue(choice["selection_threshold_met"])

    def test_requires_complete_matching_baseline_pilots_and_valid_limits(self):
        policy = BudgetPolicy({"time": 5}, 0.8, 6, 12, 1)
        wrong_build = pilot("calibration")
        wrong_build[1]["build"] = "B"
        for groups in ([], [pilot("profile_aa")], [wrong_build], [pilot("calibration")[:-1]]):
            with self.assertRaises(ValueError):
                select_budget("timing", groups, policy)
        for change in (dict(min_blocks=0), dict(min_blocks=13), dict(max_blocks=21), dict(targets={"cycles": 5}),
                       dict(targets={"time": math.nan}), dict(target_power=0), dict(power_margin=0.21)):
            with self.assertRaises(ValueError):
                replace(policy, **change).validate("timing")


class AdaptiveCollectionTest(unittest.TestCase):
    def test_cli_routes_methods_and_jars_in_timing_and_profiling(self):
        policy = dict(calibration_blocks=1, min_blocks=1, max_blocks=1, target_power=0.8)
        methods = {"A": "example.Encode.old", "B": "example.Encode.new"}
        params = {"size": "1024"}

        def measure(settings, jar, method, params, profiled, result_path, console, start):
            metrics = {key: {"score": 1} for key in COUNTERS} if profiled else {}
            return dict(jar=str(jar), jmh=dict(benchmark=method, params=params,
                                               primaryMetric={"score": 100}, secondaryMetrics=metrics))

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            baseline, candidate = root / "old.jar", root / "new.jar"
            baseline.write_bytes(b"baseline")
            candidate.write_bytes(b"candidate")
            study = root / "study.json"
            for mode, jar_args, benchmark in (("methods", [baseline], methods),
                                              ("revisions", [baseline, candidate], methods["A"])):
                with self.subTest(mode=mode):
                    out = root / mode
                    study.write_text(json.dumps(dict(
                        seed=92, draws=10, recheck_draws=10, timing={**policy, "targets": {"time": 5}},
                        profile={**policy, "targets": {"cycles": 5}},
                        cases=[dict(name="encode", benchmark=benchmark, params=params)])))

                    argv = ["adaptive", *map(str, jar_args), str(study), "--output", str(out)]
                    with patch.object(sys, "argv", argv), patch("harness.adaptive.start_run"), \
                            patch("harness.runner.measure_fork", side_effect=measure), redirect_stdout(io.StringIO()):
                        main()
                    rows = [json.loads(line) for line in (out / "forks.jsonl").read_text().splitlines()]
                    self.assertEqual(Counter(row["stage"] for row in rows),
                                     {"calibration": 4, "profile_aa": 4, "timing": 4, "profile": 4})
                    for row in rows:
                        side = "A" if row["stage"] in ("calibration", "profile_aa") else row["label"]
                        self.assertEqual(row["build"], side)
                        self.assertEqual(row["jmh"]["benchmark"], methods[side] if mode == "methods" else benchmark)
                        self.assertEqual(row["jmh"]["params"], params)
                        self.assertEqual(row["jar"], str(baseline if side == "A" else jar_args[-1]))
                    card = (generate_report(out).parent / "cards" / "case-1.html").read_text()
                    if mode == "methods":
                        card = card.replace("<wbr>", "")
                        self.assertIn(f'<dt>Baseline (A)</dt><dd>{methods["A"]}</dd>', card)
                        self.assertIn(f'<dt>Candidate (B)</dt><dd>{methods["B"]}</dd>', card)
                        self.assertIn('<dt>Parameters</dt><dd>size=1024</dd>', card)
                    else:
                        self.assertIn(benchmark, card)

    def test_rejects_incomplete_or_invalid_method_pairs(self):
        for benchmark in ({"A": "old"}, {"B": "new"}, {"A": "old", "B": ""},
                          {"A": "old", "B": ["new"]}, {"A": "old", "B": "new", "C": "other"}):
            with self.subTest(benchmark=benchmark), self.assertRaisesRegex(ValueError, "benchmark"):
                read_cases({"cases": [dict(name="encode", benchmark=benchmark)]})

    def test_all_budgets_are_frozen_before_ab_and_ignore_candidate_measurements(self):
        policy = dict(calibration_blocks=2, min_blocks=6, max_blocks=10, target_power=0.8)
        study = dict(seed=91, draws=200, recheck_draws=200, timing={**policy, "targets": {"time": 5}},
                     profile={**policy, "targets": {"cycles": 3}},
                     cases=[dict(name="stable", benchmark="decode", profile={"max_blocks": 6}),
                            dict(name="noisy", benchmark="encode", profile=None)])
        settings = ForkSettings(2, "java", (), 1, "1s", 1, "1s")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            jars = {side: root / (side + ".jar") for side in "AB"}
            for side, jar in jars.items():
                jar.write_bytes(side.encode())

            def collect(candidate_score):
                out = root / str(candidate_score)
                calls = 0
                frozen = None

                def measure(settings, jar, benchmark, params, profiled, result_path, console, start):
                    nonlocal calls, frozen
                    pilots = json.loads((out / "pilot-plan.json").read_text())["schedule"]
                    index, slot = divmod(calls, 4)
                    calls += 1
                    fresh_plan = out / "ab-plan.json"
                    self.assertEqual(fresh_plan.exists(), index >= len(pilots))
                    if index < len(pilots):
                        entry = pilots[index]
                        self.assertEqual(jar, jars["A"])
                    else:
                        content = fresh_plan.read_bytes()
                        if frozen is None:
                            frozen = content
                        self.assertEqual(frozen, content)
                        entry = json.loads(content)["schedule"][index - len(pilots)]
                        self.assertEqual(jar, jars[entry["order"][slot]])
                    self.assertEqual(profiled, entry["stage"] in ("profile", "profile_aa"))
                    self.assertEqual(benchmark, "decode" if entry["name"] == "stable" else "encode")
                    time = candidate_score if jar == jars["B"] else 100
                    if (entry["stage"], entry["name"], entry["block"], entry["order"][slot]) == ("calibration", "noisy", 2, "B"):
                        time *= math.exp(0.07)
                    metrics = {k: {"score": 1} for k in COUNTERS} if profiled else {}
                    return dict(jmh=dict(primaryMetric={"score": time}, secondaryMetrics=metrics))

                with patch("harness.runner.measure_fork", side_effect=measure), redirect_stdout(io.StringIO()):
                    run_adaptive_schedule(out, study, jars, settings)
                plan = json.loads(frozen)
                cases = plan["cases"]
                self.assertEqual(cases["stable"]["timing"]["selected_blocks"], 6)
                self.assertEqual(cases["stable"]["profile"]["fallback"], "run_at_max")
                self.assertEqual(set(cases["noisy"]), {"timing"})
                self.assertEqual(cases["noisy"]["timing"]["selected_blocks"], 9)
                pilots = json.loads((out / "pilot-plan.json").read_text())["schedule"]
                entries = pilots + plan["schedule"]
                self.assertEqual([e["sequence"] for e in entries], list(range(1, len(entries) + 1)))
                rows = [json.loads(line) for line in (out / "forks.jsonl").read_text().splitlines()]
                self.assertEqual(Counter(row["sequence"] for row in rows), {e["sequence"]: 4 for e in entries})
                for i, entry in enumerate(entries):
                    self.assertEqual("".join(r["label"] for r in rows[4*i:4*i+4]), entry["order"])
                result = json.loads((out / "results.json").read_text())["cases"]
                for name, stages in cases.items():
                    for stage, decision in stages.items():
                        self.assertEqual(result[name][stage]["blocks"], decision["selected_blocks"])
                        self.assertEqual(result[name][stage]["budget"]["target_met"], decision["target_met"])
                        self.assertEqual(result[name][stage]["budget"]["fallback"], decision["fallback"])
                return plan["cases"], plan["schedule"], result["stable"]["timing"]["verdict"]

            fast = collect(50)
            slow = collect(200)
            self.assertEqual(fast[:2], slow[:2])
            self.assertEqual((fast[2], slow[2]), ("IMPROVED", "REGRESSED"))
