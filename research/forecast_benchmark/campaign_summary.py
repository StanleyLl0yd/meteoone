"""Descriptive final-forecast blocked comparison; not an independence test."""
from __future__ import annotations

from collections import defaultdict
from statistics import fmean

from .campaign import GRIDS, hex_digest
from .prospective import VARIANTS, finite, require

MISSING = frozenset(("no_capture", "no_publication", "truth_unavailable"))


def summarize(plan, slots):
    """Require exactly the declared slots, including explicit terminal missingness.

    The caller must verify each scored artifact digest against its checkpoint, and
    each missing outcome against the recorded capture/maturity window. This routine
    aggregates verified results; it is not an artifact authenticator.
    """
    require([slot["slot_date"] for slot in slots] == [date.isoformat() for date in plan.slots],
            "Missing, duplicate or reordered declared slots")
    blocks = defaultdict(list)
    availability = defaultdict(lambda: {"possible": 0, "observed": 0, "common_paired": 0,
                                        "grid_issues": 0, "paired_grid_issues": 0,
                                        "prediction_available": dict.fromkeys(VARIANTS, 0),
                                        "matched_available": dict.fromkeys(VARIANTS, 0)})
    status = []
    artifacts = set()
    for slot in slots:
        day = slot["slot_date"]
        outcome = slot["outcome"]
        if outcome in MISSING:
            require(slot.get("evaluation") is None and bool(slot.get("reason")),
                    "Missing slot requires an explicit reason and no evaluation")
            status.append({"slot_date": day, "outcome": outcome, "reason": slot["reason"]})
            continue
        require(outcome == "evaluated", "Unknown slot outcome")
        evaluation = slot["evaluation"]
        require(evaluation["kind"] == "m6_public_grid_slot_evaluation"
                and evaluation["schema"] == 1
                and evaluation["slot_date"] == day
                and evaluation["plan_sha256"] == plan.plan_sha256
                and evaluation["production_sha"] == plan.production_sha,
                "Evaluation identity differs from campaign")
        artifact = evaluation["artifact_id"]
        require(type(artifact) is int and artifact > 0 and artifact not in artifacts,
                "Duplicate or invalid capture artifact")
        artifacts.add(artifact)
        hex_digest(evaluation["capture_sha256"], 64)
        require([grid["grid"] for grid in evaluation["grids"]] == list(GRIDS),
                "Unexpected evaluated grid records")
        grid_status = []
        for grid in evaluation["grids"]:
            final = grid["final"]
            grid_status.append({"grid": grid["grid"], "outcome": grid["outcome"],
                                "final_scored": final is not None,
                                "final_publication_present": grid["final_publication_present"],
                                "truth_status": grid["truth_status"],
                                "observed_preliminary_count": grid["observed_preliminary_count"]})
            if final is None:
                continue
            require(final["grid"] == grid["grid"], "Final grid identity mismatch")
            seen_cells = set()
            for cell in final["cells"]:
                key = (cell["parameter"], cell["lead_bucket"], cell["method"], cell["duration_minutes"])
                require(key not in seen_cells, "Duplicate cell in final publication")
                seen_cells.add(key)
                possible, observed, paired = (cell[k] for k in ("possible", "observed", "common_paired_count"))
                require(all(type(n) is int for n in (possible, observed, paired))
                        and 0 <= paired <= observed <= possible, "Invalid coverage")
                require(set(cell["metrics"]) == set(VARIANTS), "Invalid comparison variants")
                metrics = cell["metrics"]
                for variant in VARIANTS:
                    predicted = cell["prediction_available"][variant]
                    matched = cell["matched_available"][variant]
                    require(type(predicted) is int and type(matched) is int
                            and paired <= matched <= min(observed, predicted) <= possible
                            and predicted <= possible, "Invalid per-variant coverage")
                    require((metrics[variant] is None and paired == 0)
                            or (metrics[variant] is not None and metrics[variant]["count"] == paired > 0),
                            "Metric count differs from common paired evidence")
                for region in (grid["grid"], "all_grids"):
                    group = (region, *key)
                    count = availability[group]
                    count["possible"] += possible
                    count["observed"] += observed
                    count["common_paired"] += paired
                    count["grid_issues"] += 1
                    count["paired_grid_issues"] += int(paired > 0)
                    for variant in VARIANTS:
                        count["prediction_available"][variant] += cell["prediction_available"][variant]
                        count["matched_available"][variant] += cell["matched_available"][variant]
                    if paired:
                        metric = "mean_vector_error_mps" if key[0] == "wind" else "mae"
                        errors = {v: finite(float(metrics[v][metric])) for v in VARIANTS}
                        require(all(value >= 0 for value in errors.values()), "Negative absolute error")
                        blocks[group].append((day, errors))
        status.append({"slot_date": day, "outcome": outcome, "grids": grid_status})
    cells = []
    for group, counts in sorted(availability.items()):
        region, parameter, lead, method, duration = group
        day_blocks = defaultdict(list)
        for day, values in blocks[group]:
            day_blocks[day].append(values)
        # Average per-grid issue errors within each day, then weight issue days equally.
        # Forecast windows overlap, so neither issue days nor grid-issues imply independence.
        differences = {}
        for baseline in VARIANTS[1:]:
            daily = [fmean(row["delivered"] - row[baseline] for row in rows)
                     for rows in day_blocks.values()]
            differences[baseline] = ({"mean_daily_delta": fmean(daily),
                                      "min_daily_delta": min(daily), "max_daily_delta": max(daily)}
                                     if daily else None)
        cells.append({"region": region, "parameter": parameter, "lead_bucket": lead,
                      "method": method, "duration_minutes": duration, **counts,
                      "paired_issue_days": len(day_blocks), "delivered_minus_baseline": differences})
    return {"plan_sha256": plan.plan_sha256, "slots": status, "cells": cells,
            "interpretation": "descriptive_only_overlapping_forecast_windows_no_independence_claim"}
