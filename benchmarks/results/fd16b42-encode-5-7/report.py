"""Check the saved forks against results.json and render the HTML report.

Run from the repository root: python3 -B benchmarks/results/fd16b42-encode-5-7/report.py
"""

import hashlib
import itertools
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1]))
from harness.analysis import minimum_detectable_effects, paired_change, profile_summary, timing_summary
from harness.report_card import signed_pct, write_timing_card

RUN = HERE / "run"
CASES = ("encode-5", "encode-6", "encode-7")
CONTEXT = {"encode-5": "5-bit plain encode · control, inlined before and after",
           "encode-6": "6-bit plain encode · now inlined into pack0",
           "encode-7": "7-bit plain encode · now inlined into pack0"}
JARS = {"A": HERE / "jars/baseline-fd16b42.jar", "B": HERE / "jars/candidate.jar"}


def load_groups():
    pilot = json.loads((RUN / "pilot-plan.json").read_text())
    ab = json.loads((RUN / "ab-plan.json").read_text())
    for side, jar in JARS.items():
        assert hashlib.sha256(jar.read_bytes()).hexdigest() == pilot["jars"][side]["sha256"], side
    schedule = pilot["schedule"] + ab["schedule"]
    groups = {}
    with (RUN / "forks.jsonl").open() as raw:
        blocks = itertools.groupby(map(json.loads, raw), key=lambda row: row["sequence"])
        for entry, (sequence, rows) in zip(schedule, blocks, strict=True):
            rows = list(rows)
            assert sequence == entry["sequence"] and [row["slot"] for row in rows] == [1, 2, 3, 4]
            for row, label in zip(rows, entry["order"], strict=True):
                assert all(row[key] == value for key, value in entry.items())
                assert row["label"] == label and row["before"] == row["after"] == "performance"
            groups.setdefault((entry["name"], entry["stage"]), []).append(rows)
    return groups, ab


def analyse():
    groups, ab = load_groups()
    saved = json.loads((RUN / "results.json").read_text())["cases"]
    cases = {}
    for name in CASES:
        timing = timing_summary(groups[name, "timing"])
        for key, value in timing.items():
            assert saved[name]["timing"][key] == value, (name, key)
        noise = [abs(paired_change(group, "time")) for group in groups[name, "calibration"]]
        forecast = minimum_detectable_effects(noise, [timing["blocks"]])[timing["blocks"]]
        profile = None
        if (name, "profile") in groups:
            profile = profile_summary(groups[name, "profile"])
            for key, value in profile.items():
                assert saved[name]["profile"][key] == value, (name, key)
        assert ab["cases"][name]["timing"]["selected_blocks"] == timing["blocks"]
        cases[name] = dict(timing=timing, profile=profile, calibration=forecast)
    return cases


def index_html(cases):
    rows = []
    for name in CASES:
        t, p = cases[name]["timing"], cases[name]["profile"]
        ci = t["timing_ci"]
        counters = ("–", "–") if p is None else tuple(
            signed_pct(p["counters"][key]["change"]) for key in ("cycles", "instructions"))
        rows.append(f'<tr><td><a href="cards/{name}.html">{name}</a></td><td>{t["baseline_ns_per_op"]:.2f}</td>'
                    f'<td>{t["candidate_ns_per_op"]:.2f}</td><td>{signed_pct(t["effect_pct"])}</td>'
                    f'<td>{signed_pct(ci["lower_pct"])} to {signed_pct(ci["upper_pct"])}</td><td>{t["p"]:.4g}</td>'
                    f'<td class="{t["verdict"].lower()}">{t["verdict"]}</td><td>{counters[0]}</td><td>{counters[1]}</td>'
                    f'<td>{cases[name]["calibration"]["mde_slowdown_pct"]:g}%</td></tr>')
    return '''<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Inlinable 5–7-bit plain encoders · fd16b42</title><style>
:root{color-scheme:dark;font:16px/1.5 Inter,system-ui,sans-serif;background:#111312;color:#edf1ee}
body{max-width:1280px;margin:36px auto;padding:0 20px}h1{line-height:1.15}h2{font-size:1.25rem;margin:28px 0 8px}
p{max-width:85ch}a{color:#a1d7c6}.scroll{overflow-x:auto}table{border-collapse:collapse;width:100%;background:#202321}
th,td{text-align:right;padding:8px 12px;border-bottom:1px solid #424943;white-space:nowrap;font-variant-numeric:tabular-nums}
th:first-child,td:first-child{text-align:left}th{font-size:.85rem;color:#d1d8d2}.improved{color:#77d6a9}.regressed{color:#ffac9f}.inconclusive{color:#efd097}
code{color:#d4dfd7}footer{margin:26px 0;color:#c1cbc4}</style><main>
<h1>Inlinable 5–7-bit plain encoders</h1>
<p><code>fd16b42</code> → working tree · <code>VectorCodecBenchmark.compress</code>, mode 0 · CPU 2 · Performance governor · G1</p>
<p>The candidate drops the redundant <code>v7</code> mask in <code>pack0_5</code>, <code>pack0_6</code> and <code>pack0_7</code>
and folds their loads into the declarations, so C2 now inlines the 6- and 7-bit encoders into <code>pack0</code>.
Each operation encodes 16 codec blocks of 128 integers. Times are geometric means in ns/op; negative changes mean faster.
Each case opens a report card with its confidence interval, counters and A/A-calibrated sensitivity.</p>
<div class="scroll"><table><thead><tr><th>Case</th><th>Baseline ns/op</th><th>Candidate ns/op</th><th>Time change</th>
<th>95% CI</th><th>p</th><th>Verdict</th><th>Cycles/op</th><th>Instructions/op</th><th>Slowdown MDE</th></tr></thead><tbody>
''' + "\n".join(rows) + '''
</tbody></table></div>
<p>Encode-5 was already inlined and is a timing-only control. The MDE is the smallest slowdown called REGRESSED in at least
80% of 2,000 resamples of the eight A/A pilot blocks at the 12-block timing budget.</p>
<footer><a href="README.md">Study notes</a> · <a href="run/results.json">results.json</a> · <a href="run/forks.jsonl">Raw forks</a></footer>
</main></html>
'''


def main():
    cases = analyse()
    (HERE / "cards").mkdir(exist_ok=True)
    for name in CASES:
        case = cases[name]
        write_timing_card(case["timing"], case["profile"], case["calibration"]["mde_slowdown_pct"],
                          RUN / "results.json", HERE / "cards" / f"{name}.html",
                          detection_verdict=case["calibration"]["detection_verdict"], cpu=2,
                          title="VectorCodecBenchmark.compress", context=f"{CONTEXT[name]} · fd16b42 → working tree")
    (HERE / "analysis.json").write_text(json.dumps(cases, indent=2) + "\n")
    (HERE / "index.html").write_text(index_html(cases))
    print("Verified 368 fork records against the frozen plans and results.json; wrote index.html and three cards.")


if __name__ == "__main__":
    main()
