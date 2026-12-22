"""Evaluate one frozen M6 slot using a verified, production-normalized truth bundle."""
from __future__ import annotations

import argparse
import json
from datetime import date
from pathlib import Path

from .campaign import hex_digest, read_issue, read_plan
from .campaign_truth import verify_and_score
from .prospective import digest, read_bounded_file, require, utc


def evaluate(args):
    plan = read_plan(args.plan, args.plan_sha256, utc(args.approved_at))
    slot = date.fromisoformat(args.slot_date)
    frozen = utc(args.artifact_created_at)
    require(args.artifact_id > 0, "Invalid capture artifact identity")
    evaluation_sha = hex_digest(args.evaluation_sha, 40)
    issues = read_issue(args.capture, args.manifest, plan, slot, args.capture_sha256,
                        args.probe_sha, frozen)
    truth_digest = digest(read_bounded_file(args.truth / "truth.tsv", 4 * 1024 * 1024))
    require(truth_digest == hex_digest(args.truth_sha256, 64), "Normalized truth digest mismatch")
    result = verify_and_score(args.truth, issues, plan, slot, args.capture_sha256)
    return {
        "schema": 1,
        "kind": "m6_public_grid_slot_evaluation",
        "plan_sha256": plan.plan_sha256,
        "production_sha": plan.production_sha,
        "probe_sha": args.probe_sha,
        "evaluation_sha": evaluation_sha,
        "artifact_id": args.artifact_id,
        "artifact_created_at": frozen.isoformat(),
        **result,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("plan", "capture", "manifest", "truth", "out"):
        parser.add_argument("--" + name, type=Path, required=True)
    for name in ("plan-sha256", "approved-at", "slot-date", "capture-sha256",
                 "probe-sha", "artifact-created-at", "evaluation-sha", "truth-sha256"):
        parser.add_argument("--" + name, required=True)
    parser.add_argument("--artifact-id", type=int, required=True)
    args = parser.parse_args()
    result = evaluate(args)
    with args.out.open("x", encoding="utf-8") as fp:
        json.dump(result, fp, indent=2, sort_keys=True, allow_nan=False)
        fp.write("\n")


if __name__ == "__main__":
    main()
