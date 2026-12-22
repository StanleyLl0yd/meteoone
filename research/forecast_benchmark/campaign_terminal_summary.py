"""Read verified terminal slot artifacts; report missing terminal evidence without invention."""
from __future__ import annotations

import argparse
import json
import os
from datetime import datetime, timedelta, timezone
from pathlib import Path

from .campaign import read_plan
from .campaign_artifacts import verified_members
from .campaign_maturity import tasks
from .campaign_summary import summarize
from .campaign_truth_job import GitHub, TRUTH_WORKFLOW, verify_evidence_job, write_json
from .prospective import require, utc


def aggregate_day(plan):
    return plan.slots[-1] + timedelta(days=19)


def collect_terminal(api, root, plan):
    slots, sources, missing = [], [], []
    workflow = api.workflow(TRUTH_WORKFLOW)
    for slot in plan.slots:
        name = "m6-terminal-" + slot.isoformat()
        meta = api.artifact(name)
        if meta is None:
            missing.append(slot.isoformat())
            continue
        run = api.run(meta)
        start, created = utc(run["created_at"]), utc(meta["created_at"])
        require(meta["name"] == name and run["workflow_id"] == workflow
                and run["id"] == meta["workflow_run"]["id"]
                and run["head_sha"] == meta["workflow_run"]["head_sha"]
                and run["head_branch"] == meta["workflow_run"]["head_branch"] == "main"
                and run["event"] == "schedule" and run["run_attempt"] == 1
                and {"slot": slot.isoformat(), "phase": "finalize"} in tasks(plan, start.date())
                and start <= created, "Unexpected terminal evidence identity")
        verify_evidence_job(api, run, slot, "finalize", created)
        files = verified_members(api.zip(meta, root, 5 * 1024 * 1024), meta,
                                 {"terminal.json": 4 * 1024 * 1024}, zip_limit=5 * 1024 * 1024)
        item = json.loads(files["terminal.json"])
        require(item["slot_date"] == slot.isoformat(), "Wrong terminal slot")
        if item["outcome"] == "evaluated":
            require(item["evaluation"]["evaluation_sha"] == run["head_sha"],
                    "Evaluation SHA differs from original run")
        else:
            require(item["plan_sha256"] == plan.plan_sha256, "Wrong missing-slot plan")
        slots.append(item)
        sources.append({"slot_date": slot.isoformat(), "artifact_id": meta["id"],
                        "archive_digest": meta["digest"], "workflow_run_id": run["id"]})
    # Missing terminal artifacts are not assumed to be missing observations or forecasts.
    result = summarize(plan, slots) if not missing else None
    return {"schema": 1, "plan_sha256": plan.plan_sha256,
            "terminal_sources": sources, "terminal_artifacts_missing": missing,
            "summary": result}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plan", type=Path, required=True)
    parser.add_argument("--plan-sha256", required=True)
    parser.add_argument("--approved-at", required=True)
    parser.add_argument("--root", type=Path, required=True)
    args = parser.parse_args()
    plan = read_plan(args.plan, args.plan_sha256, utc(args.approved_at))
    require(datetime.now(timezone.utc).date() == aggregate_day(plan),
            "Summary job outside declared terminal date")
    args.root.mkdir(parents=True, exist_ok=False)
    result = collect_terminal(GitHub(os.environ["GITHUB_REPOSITORY"]), args.root, plan)
    write_json(args.root / "campaign-summary.json", result)


if __name__ == "__main__":
    main()
