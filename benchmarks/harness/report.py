"""Generate an HTML report from a completed adaptive benchmark run."""
import argparse
from html import escape
import json
from pathlib import Path
from string import Template
from tempfile import TemporaryDirectory

from .report_card import budget_status, signed_pct, write_timing_card


def power_cell(decision):
    if decision is None:
        return "Not profiled"
    power = min(decision["estimated_power"].values())
    return (f'{power:.2%} / {decision["selection_threshold"]:.2%}'
            f'<small>{budget_status(decision)} · {decision["selected_blocks"]} blocks</small>')


def case_row(name, href, timing, decisions):
    ci = timing["timing_ci"]
    interval = "Unbounded" if ci["lower_pct"] is None else f'{signed_pct(ci["lower_pct"])} to {signed_pct(ci["upper_pct"])}'
    verdict = escape(timing["verdict"])
    return (f'<tr><th scope="row"><a href="{href}">{escape(name)}</a></th>'
            f'<td>{timing["baseline_ns_per_op"]:.2f}</td><td>{timing["candidate_ns_per_op"]:.2f}</td>'
            f'<td>{signed_pct(timing["effect_pct"])}<small>{ci["confidence"]:.0%} CI · {interval}</small></td>'
            f'<td class="{verdict.lower()}">{verdict}</td>'
            f'<td>{power_cell(decisions["timing"])}</td><td>{power_cell(decisions.get("profile"))}</td></tr>')


def generate_report(run):
    source = run / "results.json"
    results = json.loads(source.read_text())["cases"]
    plans = json.loads((run / "ab-plan.json").read_text())["cases"]
    pilot = json.loads((run / "pilot-plan.json").read_text())
    cases = {case["name"]: case for case in pilot["study"]["cases"]}
    if not results or results.keys() != cases.keys() or results.keys() != plans.keys():
        raise ValueError("The results and frozen plans must describe the same cases")

    report = run / "report"
    # Render beside the destination so relative links have their final depth.
    # A failed render leaves the previous report available.
    with TemporaryDirectory(dir=run) as tmp:
        staged = Path(tmp)
        (staged / "cards").mkdir()
        rows = []
        for number, (name, measured) in enumerate(results.items(), 1):
            decisions = plans[name]
            if measured.keys() != decisions.keys() or any(measured[s]["blocks"] != d["selected_blocks"]
                                                          for s, d in decisions.items()):
                raise ValueError(f"Measured stages or block counts disagree with the frozen plan for {name}")
            case = cases[name]
            params = ", ".join(f"{k}={v}" for k, v in case.get("params", {}).items())
            benchmark = case["benchmark"]
            if isinstance(benchmark, dict):
                context = {"Baseline (A)": benchmark["A"], "Candidate (B)": benchmark["B"]}
                if params:
                    context["Parameters"] = params
            else:
                context = " · ".join(filter(None, (benchmark, params)))
            # Case names are arbitrary study text. Keep them out of filesystem paths.
            href = f"cards/case-{number}.html"
            timing = measured["timing"]
            write_timing_card(timing, measured.get("profile"), None, source, staged / href, title=name,
                              context=context, cpu=pilot["settings"]["cpu"], adaptive_plan=decisions)
            rows.append(case_row(name, href, timing, decisions))

        template = Template(Path(__file__).with_name("report.html.template").read_text())
        builds = {}
        for side, label in (("A", "baseline"), ("B", "candidate")):
            jar = pilot["jars"][side]
            builds[label] = escape(f'{Path(jar["path"]).name} ({jar["sha256"][:12]})')
        (staged / "index.html").write_text(template.substitute(rows="\n".join(rows), **builds))
        (report / "cards").mkdir(parents=True, exist_ok=True)
        for card in (staged / "cards").iterdir():
            card.replace(report / "cards" / card.name)
        (staged / "index.html").replace(report / "index.html")
    return report / "index.html"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run", type=Path, help="Adaptive run directory containing results.json and both frozen plans")
    args = parser.parse_args()
    try:
        index = generate_report(args.run)
    except (OSError, ValueError, KeyError) as exc:
        parser.exit(1, f"Could not generate the report: {exc}\n")
    print(index)


if __name__ == "__main__":
    main()
