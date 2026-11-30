"""Select per-case A/B budgets from independent baseline-only pilots and run the frozen plan."""
import argparse
from collections import defaultdict
from dataclasses import asdict, dataclass
from decimal import Decimal
import hashlib
import json
import math
from pathlib import Path
import random

from .analysis import COUNTERS, paired_change, profile_sensitivity, profile_summary, timing_power, timing_summary
from .cpu_policy import start_run
from .runner import ForkSettings, GC_OPTIONS, benchmark_methods, collect_block, fork_recorder, stage_schedule, utc

PILOT_STAGE = {"timing": "calibration", "profile": "profile_aa"}
POWER_SEED = {"timing": 405811, "profile": 405813}
RECHECK_BAND = 0.02


@dataclass(frozen=True)
class BudgetPolicy:
    targets: dict
    target_power: float
    min_blocks: int
    max_blocks: int
    calibration_blocks: int
    power_margin: float = 0

    @property
    def threshold(self):
        # Keep an exact decimal cutoff such as 0.80 + 0.05 inclusive at 0.85.
        return float(Decimal(str(self.target_power)) + Decimal(str(self.power_margin)))

    def validate(self, stage):
        if stage not in PILOT_STAGE:
            raise ValueError(f"Unknown budget stage: {stage}")
        keys = {"time"} if stage == "timing" else set(COUNTERS)
        if not isinstance(self.targets, dict) or not self.targets or not self.targets.keys() <= keys:
            raise ValueError(f"{stage} targets must be drawn from {sorted(keys)}")
        if not all(type(s) in (int, float) and math.isfinite(s) and s > 0 for s in self.targets.values()):
            raise ValueError("Target increases must be positive and finite")
        if not (type(self.target_power) in (int, float) and type(self.power_margin) in (int, float)
                and 0 < self.target_power <= 1 and 0 <= self.power_margin < 1 and self.threshold <= 1):
            raise ValueError("Expected positive target_power and a nonnegative power_margin with sum <= 1")
        if (any(type(n) is not int for n in (self.calibration_blocks, self.min_blocks, self.max_blocks))
                or self.calibration_blocks < 1 or not 1 <= self.min_blocks <= self.max_blocks <= 20):
            raise ValueError("Expected positive calibration_blocks and 1 <= min_blocks <= max_blocks <= 20")


def validate_draws(draws, recheck_draws):
    if not (type(draws) is int and type(recheck_draws) is int and 1 <= draws <= recheck_draws):
        raise ValueError("Expected integer draw counts with 1 <= draws <= recheck_draws")


def select_budget(stage, groups, policy, *, draws=2000, recheck_draws=50000):
    """Find the first eligible exact-test budget. Only complete A/A groups belong here."""
    policy.validate(stage)
    if len(groups) != policy.calibration_blocks:
        raise ValueError("Expected the prespecified number of A/A blocks")
    if any(row["stage"] != PILOT_STAGE[stage] or row["build"] != "A" for group in groups for row in group):
        raise ValueError(f"Budget selection requires baseline-only {PILOT_STAGE[stage]} rows")
    validate_draws(draws, recheck_draws)
    seed = POWER_SEED[stage]
    threshold = policy.threshold
    if stage == "timing":
        noise = [abs(paired_change(group, "time")) for group in groups]
    else:
        grid = {key: [policy.targets[key]] if key in policy.targets else [] for key in COUNTERS}

    def estimate(blocks, trials):
        if stage == "timing":
            return {"time": timing_power(noise, blocks, policy.targets["time"], draws=trials, seed=seed)}
        detection = profile_sensitivity(groups, blocks, grid, draws=trials, seed=seed)["detection"]
        return {key: detection[key][str(shift)] for key, shift in policy.targets.items()}

    candidates = []
    for blocks in range(policy.min_blocks, policy.max_blocks + 1):
        power = estimate(blocks, draws)
        candidate = dict(blocks=blocks, draws=draws, power=power)
        if threshold - RECHECK_BAND <= min(power.values()) <= threshold + RECHECK_BAND and recheck_draws > draws:
            candidate["initial_power"] = power
            candidate["initial_draws"] = draws
            power = estimate(blocks, recheck_draws)
            candidate.update(draws=recheck_draws, power=power)
        candidates.append(candidate)
        passed = min(power.values()) >= threshold
        if passed:
            break
    return dict(policy=asdict(policy), seed=seed, selection_threshold=threshold, selected_blocks=blocks,
                estimated_power=power, target_met=min(power.values()) >= policy.target_power,
                selection_threshold_met=passed, fallback=None if passed else "run_at_max",
                candidates=candidates)


def read_cases(study):
    cases, policies = {}, {}
    for case in study["cases"]:
        name, benchmark, params = case["name"], case.get("benchmark"), case.get("params", {})
        if not isinstance(name, str) or not name or name in cases:
            raise ValueError("Every case needs a unique name")
        if not isinstance(params, dict) or not all(isinstance(v, str) and v and "," not in v for v in params.values()):
            raise ValueError("Each JMH parameter must have a single string value")
        benchmark_methods(benchmark)  # Validate every case before starting the first pilot.
        cases[name] = dict(benchmark=benchmark, params=params)
        policies[name] = {}
        for stage in PILOT_STAGE:
            base = study.get(stage)
            override = case.get(stage, {})
            if stage == "profile" and (override is None or (base is None and not override)):
                continue
            try:
                policy = BudgetPolicy(**{**(base or {}), **override})
                policy.validate(stage)
            except (TypeError, ValueError) as exc:
                raise ValueError(f"Invalid {stage} policy for {name}: {exc}") from exc
            policies[name][stage] = policy
    if not cases:
        raise ValueError("At least one case is required")
    return cases, policies


def save_json(path, value):
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(value, indent=2, allow_nan=False) + "\n")
    temporary.replace(path)


def run_adaptive_schedule(output, study, jars, settings):
    """Collect both pilots, freeze every case budget and order, then execute A/B."""
    cases, policies = read_cases(study)
    draws, recheck_draws = study.get("draws", 2000), study.get("recheck_draws", 50000)
    seed = study["seed"]
    if type(seed) is not int:
        raise ValueError("Expected an integer schedule seed")
    validate_draws(draws, recheck_draws)
    rng = random.Random(seed)
    pilots = []
    for stage, pilot in PILOT_STAGE.items():
        budgets = [({"name": name}, stages[stage].calibration_blocks) for name, stages in policies.items() if stage in stages]
        pilots.extend(stage_schedule(pilot, budgets, rng, len(pilots)))
    inputs = {side: dict(path=str(jars[side]), sha256=hashlib.sha256(Path(jars[side]).read_bytes()).hexdigest())
              for side in ("A", "B")}
    output.mkdir(parents=True, exist_ok=True)
    if any(output.iterdir()):
        raise FileExistsError(f"Expected a fresh output directory: {output}")

    def collect(entries, record_block):
        groups = defaultdict(list)
        for entry in entries:
            name = entry["name"]
            rows = collect_block(record_block, entry, jars, settings, **cases[name])
            groups[name, entry["stage"]].append(rows)
        return groups

    with fork_recorder(output) as record_block:
        pilot_plan = dict(frozen=utc(), study=study, jars=inputs, settings=asdict(settings), power_seeds=POWER_SEED,
                          draws=draws, recheck_draws=recheck_draws, recheck_band=RECHECK_BAND,
                          fallback="run_at_max", schedule=pilots)
        save_json(output / "pilot-plan.json", pilot_plan)
        aa = collect(pilots, record_block)
        decisions = {name: {} for name in cases}
        schedule = []
        for stage, pilot in PILOT_STAGE.items():
            budgets = []
            for name, stages in policies.items():
                if stage in stages:
                    decision = select_budget(stage, aa[name, pilot], stages[stage],
                                             draws=draws, recheck_draws=recheck_draws)
                    decisions[name][stage] = decision
                    budgets.append(({"name": name}, decision["selected_blocks"]))
            schedule.extend(stage_schedule(stage, budgets, rng, len(pilots) + len(schedule)))
        save_json(output / "ab-plan.json", dict(frozen=utc(), schedule_seed=seed, cases=decisions, schedule=schedule))
        for name, stages in decisions.items():
            for stage, decision in stages.items():
                status = "met" if decision["selection_threshold_met"] else "unmet at cap"
                power = ", ".join(f"{k} {p:.2%}" for k, p in decision["estimated_power"].items())
                print(f"{name} {stage} uses {decision['selected_blocks']} A/B block(s). Estimated power {power}. "
                      f"Selection threshold {decision['selection_threshold']:.2%} {status}.", flush=True)
        measured = collect(schedule, record_block)
    summaries = {}
    for name, stages in decisions.items():
        summaries[name] = {}
        for stage, decision in stages.items():
            summarize = timing_summary if stage == "timing" else profile_summary
            result = summarize(measured[name, stage])
            result["budget"] = {key: decision[key] for key in ("policy", "estimated_power", "target_met",
                                                                "selection_threshold_met", "fallback")}
            summaries[name][stage] = result
    save_json(output / "results.json", dict(budget_plan="ab-plan.json", cases=summaries))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path, help="Baseline JMH JAR")
    parser.add_argument("candidate", type=Path, nargs="?", help="Candidate JMH JAR (default: baseline JAR)")
    parser.add_argument("study", type=Path, help="JSON case list and budget policies")
    parser.add_argument("--output", type=Path, required=True, help="Fresh results directory")
    parser.add_argument("--cpu", type=int, default=2)
    parser.add_argument("--gc", choices=GC_OPTIONS, default="g1")
    args = parser.parse_intermixed_args()
    start_run(args.cpu)
    settings = ForkSettings(args.cpu, "java", ("--add-modules=jdk.incubator.vector",), 5, "1s", 3, "1s", gc=args.gc)
    run_adaptive_schedule(args.output, json.loads(args.study.read_text()),
                          {"A": args.baseline, "B": args.candidate or args.baseline}, settings)


if __name__ == "__main__":
    main()
