"""Determine fixed truth collection/evaluation dates and verify maturity without scores."""
from __future__ import annotations

import argparse
import json
from datetime import date, datetime, timedelta, timezone
from pathlib import Path

from .campaign import read_issue, read_plan
from .campaign_truth import verify_bundle
from .prospective import read_bounded_file, utc

# Issue horizon is 72 hours; 7/16 days after issue allow archive publication,
# while evaluation on day 18 is beyond the per-window 14-day grace period.
ATTEMPT_DAYS = (7, 16)
FINAL_DAY = 18


def tasks(plan, day):
    return [{"slot": slot.isoformat(), "phase": phase}
            for slot in plan.slots
            for offset, phase in ((ATTEMPT_DAYS[0], "first"), (ATTEMPT_DAYS[1], "last"),
                                  (FINAL_DAY, "finalize"))
            if day == slot + timedelta(days=offset)]


def maturity_report(directory, issues, plan, slot, capture_sha):
    bundle = verify_bundle(directory, issues, plan, slot, capture_sha)
    return {
        "schema": 1, "slot_date": slot.isoformat(), "capture_sha256": capture_sha,
        "plan_sha256": plan.plan_sha256,
        "fully_mature": len(bundle["mature"]) == bundle["window_count"],
        "mature_grids": sorted(bundle["mature"]),
        "published_grid_count": bundle["window_count"],
        "maturity_deadline": bundle["deadline"].isoformat(),
        "source_manifest_sha256": bundle["source_manifest_sha256"],
        "normalized_truth_sha256": bundle["truth_digest"],
        "coverage_sha256": bundle["coverage_sha256"],
        "kind": "unscored_maturity_only",
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plan", type=Path, required=True)
    parser.add_argument("--plan-sha256", required=True)
    parser.add_argument("--approved-at", required=True)
    sub = parser.add_subparsers(dest="command", required=True)
    calendar = sub.add_parser("calendar")
    calendar.add_argument("--run-created-at", required=True)
    report = sub.add_parser("report")
    report.add_argument("--capture-dir", type=Path, required=True)
    report.add_argument("--truth-dir", type=Path, required=True)
    report.add_argument("--slot-date", required=True)
    report.add_argument("--probe-sha", required=True)
    args = parser.parse_args()
    plan = read_plan(args.plan, args.plan_sha256, utc(args.approved_at))
    if args.command == "calendar":
        created = utc(args.run_created_at)
        now = datetime.now(timezone.utc)
        rows = tasks(plan, created.date()) if created.date() == now.date() else []
        print(json.dumps({"include": rows}, separators=(",", ":")))
        return
    slot = date.fromisoformat(args.slot_date)
    proof = json.loads(read_bounded_file(args.capture_dir / "independent-proof.json", 4096))
    issues = read_issue(args.capture_dir / "prospective-capture.json",
                        args.capture_dir / "prospective-manifest.json", plan, slot,
                        proof["capture_sha256"], args.probe_sha, utc(proof["artifact_created_at"]))
    result = maturity_report(args.truth_dir, issues, plan, slot, proof["capture_sha256"])
    with (args.truth_dir / "maturity.json").open("x", encoding="utf-8") as fp:
        json.dump(result, fp, indent=2, sort_keys=True, allow_nan=False)
        fp.write("\n")


if __name__ == "__main__":
    main()
