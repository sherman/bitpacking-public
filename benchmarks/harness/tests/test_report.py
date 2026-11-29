"""Replay the committed adaptive study with only its three summary files."""
from html.parser import HTMLParser
import json
from pathlib import Path
from shutil import copyfile
import subprocess
import sys
import tempfile
import unittest

from harness.report import generate_report


ARCHIVE = Path(__file__).resolve().parents[2] / "results" / "fd16b42-encode-5-7" / "run"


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
        for name in ("results.json", "ab-plan.json", "pilot-plan.json"):
            copyfile(ARCHIVE / name, self.run_dir / name)

    def test_report_command_replays_all_cases_and_links_without_jars_or_forks(self):
        completed = subprocess.run([sys.executable, "-B", "-m", "benchmarks.harness.report", str(self.run_dir)],
                                   cwd=ARCHIVE.parents[3], capture_output=True, text=True, check=True)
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
