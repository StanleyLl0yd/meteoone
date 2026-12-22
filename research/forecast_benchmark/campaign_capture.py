"""Preflight and manifest for one declared, unscored native issue."""
from __future__ import annotations

import argparse
import json
from datetime import date, datetime, timezone
from pathlib import Path

from .campaign import CAPTURE_LIMIT, hex_digest, parse_issue, read_plan
from .prospective import digest, read_bounded_file, require, utc


def scheduled_slot(plan, created_at, now):
    """Reject delayed, expired, or out-of-calendar runs without backfilling."""
    require(now.utcoffset() == created_at.utcoffset() == timezone.utc.utcoffset(None),
            "Calendar requires UTC timestamps")
    slot = created_at.date()
    if slot not in plan.slots:
        return None
    lower, upper = plan.window(slot)
    if not lower <= created_at <= now < upper:
        return None
    return slot


def prepare_manifest(path, plan, slot, probe_sha, observed_at):
    raw = read_bounded_file(path, CAPTURE_LIMIT)
    issues = parse_issue(json.loads(raw), plan, slot, observed_at)
    return {
        "capture_sha256": digest(raw),
        "capture_bytes": len(raw),
        "production_sha": plan.production_sha,
        "probe_sha": hex_digest(probe_sha, 40),
        "plan_sha256": plan.plan_sha256,
        "catalog_sha256": plan.catalog_sha256,
        "slot_date": slot.isoformat(),
        "evaluation_status": "unscored_future_observations_required",
        "publication_counts": {issue.grid: len(issue.publications) for issue in issues},
        "outcomes": {issue.grid: issue.outcome for issue in issues},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plan", type=Path, required=True)
    parser.add_argument("--plan-sha256", required=True)
    parser.add_argument("--approved-at", required=True)
    sub = parser.add_subparsers(dest="command", required=True)
    slot_parser = sub.add_parser("slot")
    slot_parser.add_argument("--run-created-at", required=True)
    seal_parser = sub.add_parser("seal")
    seal_parser.add_argument("--slot-date", required=True)
    seal_parser.add_argument("--capture", type=Path, required=True)
    seal_parser.add_argument("--manifest", type=Path, required=True)
    seal_parser.add_argument("--probe-sha", required=True)
    args = parser.parse_args()
    plan = read_plan(args.plan, args.plan_sha256, utc(args.approved_at))
    now = datetime.now(timezone.utc)
    if args.command == "slot":
        slot = scheduled_slot(plan, utc(args.run_created_at), now)
        print(slot.isoformat() if slot else "")
        return
    slot = date.fromisoformat(args.slot_date)
    manifest = prepare_manifest(args.capture, plan, slot, args.probe_sha, now)
    with args.manifest.open("x", encoding="utf-8") as output:
        json.dump(manifest, output, indent=2, sort_keys=True, allow_nan=False)
        output.write("\n")
    print(json.dumps(manifest, sort_keys=True))


if __name__ == "__main__":
    main()
