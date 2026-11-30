"""Render paired JMH timing results, counters and calibration."""

from html import escape
import math
import os
from pathlib import Path
from string import Template
from urllib.parse import quote


def signed_pct(value, digits=2):
    return f"{value:+.{digits}f}%".replace("-", "−")


def card_context(context):
    if isinstance(context, str):
        return f'<p class="context">{escape(context)}</p>'
    rows = []
    for label, value in context.items():
        value = escape(value).replace(".", ".<wbr>")
        rows.append(f'<dt>{escape(label)}</dt><dd>{value}</dd>')
    return ('<dl class="context" style="display: grid; grid-template-columns: max-content minmax(0, 1fr); '
            f'align-items: baseline; gap: 3px 8px; overflow-wrap: anywhere">{"".join(rows)}</dl>')


def counter_rows(profiled):
    if profiled is None:
        return '<tr><th scope="row">Not profiled</th><td colspan="4">This case ran timing forks only.</td></tr>'
    names = {"cycles": "Cycles/op", "instructions": "Instructions/op", "gc.alloc.rate.norm": "Allocated heap B/op"}
    rows = []
    for key, name in names.items():
        metric = profiled["counters"][key]
        def display(value):
            return signed_pct(value) if metric["unit"] == "%" else f"{value:+.4g}".replace("-", "−")
        interval = "Unavailable"
        if "ci" in metric:
            ci = metric["ci"]
            interval = ("All possible changes" if ci["lower"] is None else
                        f'{display(ci["lower"])} to {display(ci["upper"])}')
        estimate = display(metric["change"])
        if metric.get("direction"):
            estimate = f'<strong>{estimate} <small>{metric["direction"]}</small></strong>'
        p, adjusted = (f"{metric[k]:.4g}" if k in metric else "—" for k in ("p", "p_holm"))
        rows.append(f'<tr><th scope="row">{name}</th><td>{estimate}</td><td>{interval}</td>'
                    f'<td>{p}</td><td>{adjusted}</td></tr>')
    return "\n".join(rows)


def budget_status(decision):
    if decision["selection_threshold_met"]:
        return "Threshold met"
    if decision["target_met"]:
        return "Target met, margin unmet at cap"
    return "Target unmet at cap"


def adaptive_forecast_rows(decisions):
    labels = {"time": "time/op", "cycles": "cycles/op", "instructions": "instructions/op",
              "gc.alloc.rate.norm": "allocated heap"}
    rows = []
    for stage, label in (("timing", "Timing"), ("profile", "Profiling")):
        if stage not in decisions:
            continue
        decision = decisions[stage]
        policy = decision["policy"]
        lines = []
        for metric, effect in policy["targets"].items():
            unit = " B/op" if metric == "gc.alloc.rate.norm" else "%"
            power = decision["estimated_power"][metric]
            lines.append(f'+{effect:g}{unit} {labels[metric]} · {power:.2%} estimated power')
        threshold = f'{policy["target_power"]:.2%} target'
        if policy["power_margin"]:
            threshold += f' · {decision["selection_threshold"]:.2%} with margin'
        lines.append(f'{threshold} · {budget_status(decision)}')
        rows.append(f'<div class="row"><dt>{label} A/A forecast<br>{policy["calibration_blocks"]} pilot blocks</dt>'
                    f'<dd>{"<br>".join(lines)}</dd></div>')
    return "\n".join(rows)


def write_timing_card(timing, profiled, mde, source, destination, *, title, context, cpu, detection_verdict=None,
                      adaptive_plan=None):
    ci = timing["timing_ci"]
    low, high = ci["lower_pct"], ci["upper_pct"]
    effect = timing["effect_pct"]
    verdict = timing["verdict"]
    accent, tint = {"IMPROVED": ("#78d9ab", "#233b2e"), "REGRESSED": ("#ffac9f", "#45302f"),
                    "INCONCLUSIVE": ("#f0ce85", "#3e3625")}[verdict]

    extent = max(abs(v) for v in (low, high, effect) if v is not None)
    limit = max(2, 2 * math.ceil(extent / 2))

    def position(value):
        return 50 + 50 * value / limit

    bounds, interval_bar = "All possible timing changes", ""
    if low is not None and high is not None:
        bounds = f"{signed_pct(low)} to {signed_pct(high)}"
        interval_bar = (f'<div class="interval" style="left: {position(low):.6f}%; '
                        f'width: {position(high) - position(low):.6f}%"></div>')

    template = Template(Path(__file__).with_name("report_card.html.template").read_text())
    if adaptive_plan is not None:
        calibration_rows = adaptive_forecast_rows(adaptive_plan)
    else:
        if mde is None:
            mde_label = "Unattainable at this budget"
        elif detection_verdict:
            mde_label = f"{mde:g}% slowdown called {escape(detection_verdict)} in ≥80% of simulations"
        else:
            mde_label = f"{mde:g}% at 80% power"
        calibration_rows = f'<div class="row"><dt>A/A-calibrated slowdown MDE</dt><dd>{mde_label}</dd></div>'
    html = template.substitute(
        title=escape(title), context=card_context(context), cpu=escape(str(cpu)),
        verdict=verdict, accent=accent, tint=tint, estimate=signed_pct(effect),
        confidence=f'{100 * ci["confidence"]:g}', bounds=bounds, interval_bar=interval_bar,
        estimate_position=f"{position(effect):.6f}", left_tick=signed_pct(-limit, 0),
        left_half_tick=signed_pct(-limit / 2, 0), right_half_tick=signed_pct(limit / 2, 0),
        right_tick=signed_pct(limit, 0), p_value=f'{timing["p"]:.4g}',
        counter_rows=counter_rows(profiled),
        timing_counts=f'{timing["blocks"]} / {timing["forks"]}',
        profile_counts="—" if profiled is None else f'{profiled["blocks"]} / {profiled["forks"]}',
        calibration_rows=calibration_rows, budget_kind="Frozen" if adaptive_plan is not None else "Fixed",
        back_link='<a href="../index.html">All cases</a>' if adaptive_plan is not None else "",
        blocks=timing["blocks"], source=escape(quote(os.path.relpath(source, destination.parent))),
    )
    destination.write_text(html)
