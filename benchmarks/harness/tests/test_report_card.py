from pathlib import Path
import tempfile
import unittest

from harness.report_card import write_timing_card

TIMING = dict(blocks=12, forks=48, effect_pct=-9.5, p=0.00048828125, verdict="IMPROVED",
              timing_ci=dict(confidence=0.95, lower_pct=-12.0, upper_pct=-7.0, method="exact_sign_flip"))
COUNTER = dict(change=-8.0, unit="%", p=0.0078125, p_holm=0.0234375, direction="decrease",
               ci=dict(confidence=0.95, lower=-8.1, upper=-7.9, method="exact_sign_flip"))
PROFILE = dict(blocks=8, forks=32, counters={"cycles": COUNTER, "instructions": COUNTER,
                                             "gc.alloc.rate.norm": dict(COUNTER, unit="B/op", direction=None)})


class ReportCardTest(unittest.TestCase):
    def render(self, profiled):
        with tempfile.TemporaryDirectory() as tmp:
            card = Path(tmp) / "cards" / "case.html"
            card.parent.mkdir()
            write_timing_card(TIMING, profiled, 3.2, Path(tmp) / "results.json", card,
                              title="Benchmark", context="Case", cpu=2, detection_verdict="REGRESSED")
            return card.read_text()

    def test_profiled_case_lists_all_three_counters(self):
        html = self.render(PROFILE)
        for name in ("Cycles/op", "Instructions/op", "Allocated heap B/op"):
            self.assertIn(name, html)
        self.assertIn("8 / 32", html)
        self.assertNotIn("Not profiled", html)

    def test_timing_only_case_says_it_was_not_profiled(self):
        html = self.render(None)
        self.assertIn("Not profiled", html)
        self.assertIn("<dd>—</dd>", html)
        self.assertIn("12 / 48", html)
        self.assertIn("IMPROVED", html)
        self.assertNotIn("Cycles/op", html)


if __name__ == "__main__":
    unittest.main()
