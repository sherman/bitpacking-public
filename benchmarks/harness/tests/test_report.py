"""Exercise report replay with self-contained timing and profiling cases."""
from html.parser import HTMLParser
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from harness.analysis import profile_summary, timing_summary
from harness.report import generate_report


ROOT = Path(__file__).resolve().parents[3]


def write_report_inputs(directory):
    def budget(metric, blocks, power):
        return dict(selected_blocks=blocks, estimated_power={metric: power},
                    policy=dict(targets={metric: 5}, target_power=0.8, power_margin=0, calibration_blocks=8),
                    selection_threshold=0.8, selection_threshold_met=power >= 0.8, target_met=power >= 0.8)

    def fork(label, score):
        counters = {"cycles": {"score": 5 * score}, "instructions": {"score": 320},
                    "gc.alloc.rate.norm": {"score": 0}}
        return dict(label=label, jmh=dict(primaryMetric={"score": score}, secondaryMetrics=counters))

    cases, plans, results = [], {}, {}
    for bits, candidate in ((5, 100), (6, 105), (7, 90.38)):
        name = f"encode-{bits}"
        cases.append(dict(name=name, benchmark="example.Codec.encode", params={"bits": str(bits)}))
        group = [fork(label, 100 if label == "A" else candidate) for label in "ABBA"]
        plans[name] = dict(timing=budget("time", 12, 0.95))
        results[name] = dict(timing=timing_summary([group] * 12))
        if bits != 5:
            plans[name]["profile"] = budget("cycles", 8, 0.605)
            results[name]["profile"] = profile_summary([group] * 8)

    jars = {side: dict(path=f"{side}.jar", sha256=side * 64) for side in "AB"}
    pilot = dict(study=dict(cases=cases), settings=dict(cpu=2), jars=jars)
    (directory / "pilot-plan.json").write_text(json.dumps(pilot))
    (directory / "ab-plan.json").write_text(json.dumps(dict(cases=plans)))
    (directory / "results.json").write_text(json.dumps(dict(cases=results)))


class Page(HTMLParser):
    def __init__(self, path):
        super().__init__()
        self.links = []
        self.feed(path.read_text())

    def handle_starttag(self, tag, attrs):
        if tag == "a":
            self.links.append(dict(attrs)["href"])


class AdaptiveReportTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.run_dir = Path(tmp.name)
        write_report_inputs(self.run_dir)

    def test_report_command_replays_all_cases_and_links_without_jars_or_forks(self):
        completed = subprocess.run([sys.executable, "-B", "-m", "benchmarks.harness.report", str(self.run_dir)],
                                   cwd=ROOT, capture_output=True, text=True, check=True)
        index = Path(completed.stdout.strip())
        self.assertEqual(index, self.run_dir / "report" / "index.html")
        cards = [index.parent / href for href in Page(index).links if href.endswith(".html")]
        self.assertEqual(len(cards), 3)
        self.assertIn("Not profiled", cards[0].read_text())
        seven = cards[2].read_text()
        for expected in ("encode-7", "bits=7", "IMPROVED", "−9.62%", "Cycles/op", "+5% cycles/op",
                         "60.50% estimated power", "Target unmet at cap", "12 / 48", "8 / 32"):
            self.assertIn(expected, seven)
        self.assertNotIn("MDE", seven)
        pages = [index, *cards]
        before = [p.read_bytes() for p in pages]
        for page in pages:
            for href in Page(page).links:
                self.assertTrue((page.parent / href).is_file(), href)
        generate_report(self.run_dir)
        self.assertEqual(before, [p.read_bytes() for p in pages])

    def test_arbitrary_case_names_targets_margins_and_unbounded_intervals(self):
        name = '../profile/<case>&"'
        for file in ("results", "ab-plan", "pilot-plan"):
            path = self.run_dir / (file + ".json")
            data = json.loads(path.read_text())
            if file == "pilot-plan":
                data["study"]["cases"][-1]["name"] = name
            else:
                case = data["cases"].pop("encode-7")
                data["cases"][name] = case
                if file == "results":
                    case["timing"]["timing_ci"].update(lower_pct=None, upper_pct=None)
                else:
                    profile = case["profile"]
                    profile["policy"].update(targets={"cycles": 5, "gc.alloc.rate.norm": 0.001}, power_margin=0.05)
                    profile.update(estimated_power={"cycles": 0.89, "gc.alloc.rate.norm": 0.83},
                                   selection_threshold=0.85, target_met=True)
            path.write_text(json.dumps(data))
        index = generate_report(self.run_dir)
        self.assertIn("Unbounded", index.read_text())
        self.assertIn("83.00% / 85.00%", index.read_text())
        card = (index.parent / "cards" / "case-3.html").read_text()
        for expected in ("&lt;case&gt;&amp;&quot;", "+0.001 B/op allocated heap", "All possible timing changes",
                         "Target met, margin unmet at cap", "85.00% with margin"):
            self.assertIn(expected, card)

    def test_failed_regeneration_preserves_the_published_report(self):
        index = generate_report(self.run_dir)
        before = {p: p.read_bytes() for p in index.parent.rglob("*.html")}
        path = self.run_dir / "ab-plan.json"
        data = json.loads(path.read_text())
        data["cases"]["encode-7"]["profile"]["selected_blocks"] += 1
        path.write_text(json.dumps(data))
        with self.assertRaisesRegex(ValueError, "block counts"):
            generate_report(self.run_dir)
        for page, contents in before.items():
            self.assertEqual(page.read_bytes(), contents)
