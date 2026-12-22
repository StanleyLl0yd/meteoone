"""Orchestrate bounded truth collection from independently frozen GitHub artifacts."""
from __future__ import annotations

import argparse
import json
import os
import subprocess
from datetime import date, datetime, timezone
from pathlib import Path

from .campaign import read_issue, read_plan
from .campaign_artifacts import (
    CATALOG_ARTIFACT_ID, extract_capture, extract_catalog, retain, verified_members,
)
from .campaign_download import prepare
from .campaign_maturity import maturity_report, tasks
from .campaign_truth import expected_files, truth_captures, verify_and_score, verify_bundle
from .prospective import read_bounded_file, require, utc

PROBE_SHA = "1c58d5bc9aca2f14d7f74b9ee6b73d20c122f36e"
CAPTURE_WORKFLOW = "m6-public-grid-campaign.yml"
TRUTH_WORKFLOW = "m6-public-grid-truth.yml"


def gh_bytes(endpoint, limit):
    """Bound authenticated API responses; no shell expansion or arbitrary URL."""
    with subprocess.Popen(["gh", "api", endpoint], stdout=subprocess.PIPE) as proc:
        try:
            raw = proc.stdout.read(limit + 1)
            require(0 < len(raw) <= limit, "GitHub API response out of bounds")
            require(proc.wait(timeout=30) == 0, "GitHub API request failed")
            return raw
        finally:
            if proc.poll() is None:
                proc.kill()


class GitHub:
    def __init__(self, repository):
        require(repository == "StanleyLl0yd/meteoone", "Unexpected campaign repository")
        self.base = "repos/" + repository + "/actions/"

    def json(self, suffix):
        return json.loads(gh_bytes(self.base + suffix, 2 * 1024 * 1024))

    def workflow(self, name):
        return self.json("workflows/" + name)["id"]

    def artifact(self, name):
        data = self.json("artifacts?name=" + name + "&per_page=100")
        require(data["total_count"] == len(data["artifacts"]) <= 1, "Nonunique named artifact")
        if not data["artifacts"]:
            return None
        artifact = data["artifacts"][0]
        require(artifact["name"] == name, "Artifact name differs from query")
        return artifact

    def zip(self, meta, directory, limit):
        require(type(meta["id"]) is int and meta["id"] > 0
                and 0 < meta["size_in_bytes"] <= limit, "Artifact exceeds compressed bound")
        path = directory / (str(meta["id"]) + ".zip")
        with path.open("xb") as fp:
            fp.write(gh_bytes(self.base + f'artifacts/{meta["id"]}/zip', limit))
        return path

    def run(self, meta):
        return self.json(f'runs/{int(meta["workflow_run"]["id"])}')

    def evidence_job(self, run_id, slot, phase):
        data = self.json(f"runs/{int(run_id)}/attempts/1/jobs?per_page=100")
        require(data["total_count"] == len(data["jobs"]), "Incomplete truth job listing")
        name = f"M6 evidence {slot.isoformat()} {phase}"
        jobs = [job for job in data["jobs"] if job["name"] == name]
        require(len(jobs) == 1, "Truth evidence job is not unique")
        return jobs[0]


def verify_evidence_job(api, run, slot, phase, artifact_created):
    # A failed sibling matrix job must not erase an independently successful slot.
    require(run["status"] == "completed", "Truth workflow has not completed")
    job = api.evidence_job(run["id"], slot, phase)
    require(job["conclusion"] == "success"
            and utc(job["started_at"]) <= artifact_created <= utc(job["completed_at"]),
            "Artifact does not belong to a successful original evidence job")


def read_capture(root, plan, slot):
    proof = json.loads(read_bounded_file(root / "capture" / "independent-proof.json", 4096))
    issues = read_issue(root / "capture" / "prospective-capture.json",
                        root / "capture" / "prospective-manifest.json", plan, slot,
                        proof["capture_sha256"], PROBE_SHA, utc(proof["artifact_created_at"]))
    return proof, issues


def get_capture(api, root, plan, slot):
    meta = api.artifact("m6-capture-" + slot.isoformat())
    if meta is None:
        return None, None
    run = api.run(meta)
    archive = api.zip(meta, root, 9 * 1024 * 1024)
    issues, proof = extract_capture(archive, meta, run, api.workflow(CAPTURE_WORKFLOW),
                                    plan, slot, PROBE_SHA, root / "capture")
    (root / "capture" / "independent-proof.json").write_text(json.dumps(proof), encoding="utf-8")
    return proof, issues


def read_attempt(api, root, plan, slot, proof, issues, phase):
    meta = api.artifact(f"m6-truth-{slot.isoformat()}-{phase}")
    if meta is None:
        return None
    run = api.run(meta)
    created = utc(meta["created_at"])
    run_created = utc(run["created_at"])
    require(meta["name"] == f"m6-truth-{slot.isoformat()}-{phase}"
            and run["workflow_id"] == api.workflow(TRUTH_WORKFLOW)
            and run["id"] == meta["workflow_run"]["id"]
            and run["head_sha"] == meta["workflow_run"]["head_sha"]
            and run["head_branch"] == meta["workflow_run"]["head_branch"] == "main"
            and run["event"] == "schedule" and run["run_attempt"] == 1
            and {"slot": slot.isoformat(), "phase": phase} in tasks(plan, run_created.date())
            and run_created <= created, "Unexpected truth attempt identity")
    verify_evidence_job(api, run, slot, phase, created)
    limits = {name: limit for name, (_, limit) in expected_files(truth_captures(issues)).items()}
    optional = {name for name in limits if name.endswith(".psv")}
    limits.update({"source-manifest.json": 64 * 1024, "windows.tsv": 4096,
                   "truth.tsv": 4 * 1024 * 1024, "coverage.tsv": 4096, "maturity.json": 64 * 1024})
    limit = sum(limits.values()) + 64 * 1024
    files = verified_members(api.zip(meta, root, limit), meta, limits, zip_limit=limit, optional=optional)
    directory = root / phase
    retain(directory, files)
    bundle = verify_bundle(directory, issues, plan, slot, proof["capture_sha256"], as_of=created)
    require(created < bundle["deadline"], "Truth artifact frozen after maturity deadline")
    report = json.loads(files["maturity.json"])
    require(report["kind"] == "unscored_maturity_only"
            and report["capture_sha256"] == proof["capture_sha256"]
            and report["plan_sha256"] == plan.plan_sha256
            and report["slot_date"] == slot.isoformat()
            and report["source_manifest_sha256"] == bundle["source_manifest_sha256"]
            and report["normalized_truth_sha256"] == bundle["truth_digest"]
            and report["coverage_sha256"] == bundle["coverage_sha256"]
            and report["fully_mature"] == (len(bundle["mature"]) == bundle["window_count"]),
            "Truth maturity report differs from independently verified bundle")
    return directory, report["fully_mature"], meta["id"], meta["digest"]


def select_attempt(first, last):
    """No forecast scoring can enter the selection decision."""
    if first is not None and first[1]:
        return first
    return last if last is not None else first


def write_json(path, data):
    with path.open("x", encoding="utf-8") as fp:
        json.dump(data, fp, indent=2, sort_keys=True, allow_nan=False)
        fp.write("\n")


def fetch_job(api, root, plan, slot, phase):
    root.mkdir(parents=True, exist_ok=False)
    proof, issues = get_capture(api, root, plan, slot)
    action = {"slot_date": slot.isoformat(), "phase": phase, "action": "skip"}
    if proof is None:
        action["reason"] = "no_capture"
    elif not truth_captures(issues):
        action["reason"] = "no_publication"
    else:
        first = read_attempt(api, root, plan, slot, proof, issues, "first") if phase != "first" else None
        if phase == "last" and first is not None and first[1]:
            action["reason"] = "first_fully_mature"
        elif phase == "finalize":
            last = (read_attempt(api, root, plan, slot, proof, issues, "last")
                    if first is None or not first[1] else None)
            choice = select_attempt(first, last)
            if choice is None:
                action["reason"] = "truth_unavailable"
            else:
                action.update(action="evaluate", selected=choice[0].name,
                              truth_artifact_id=choice[2], truth_archive_digest=choice[3])
        else:
            meta = api.json("artifacts/" + str(CATALOG_ARTIFACT_ID))
            extract_catalog(api.zip(meta, root, 9 * 1024 * 1024), meta, plan, root / "catalog")
            action["action"] = "collect"
    write_json(root / "action.json", action)
    return action["action"]


def complete(root, plan, slot, phase, evaluation_sha):
    action = json.loads(read_bounded_file(root / "action.json", 4096))
    require(action["phase"] == phase and action["slot_date"] == slot.isoformat(), "Wrong job action")
    if phase == "finalize":
        output = root / "terminal"
        output.mkdir(exist_ok=False)
        if action["action"] == "skip":
            write_json(output / "terminal.json", {"slot_date": slot.isoformat(),
                       "plan_sha256": plan.plan_sha256,
                       "outcome": action["reason"], "reason": action["reason"]})
            return
        require(action["action"] == "evaluate" and action["selected"] in ("first", "last"),
                "Invalid truth selection")
        proof, issues = read_capture(root, plan, slot)
        result = verify_and_score(root / action["selected"], issues, plan, slot, proof["capture_sha256"])
        evaluation = {"schema": 1, "kind": "m6_public_grid_slot_evaluation",
                      "plan_sha256": plan.plan_sha256, "production_sha": plan.production_sha,
                      "probe_sha": PROBE_SHA, "evaluation_sha": evaluation_sha,
                      "artifact_id": proof["artifact_id"], "artifact_created_at": proof["artifact_created_at"],
                      "truth_artifact_id": action["truth_artifact_id"],
                      "truth_archive_digest": action["truth_archive_digest"], **result}
        write_json(output / "terminal.json", {"slot_date": slot.isoformat(), "outcome": "evaluated",
                                               "evaluation": evaluation})
    elif action["action"] == "collect":
        proof, issues = read_capture(root, plan, slot)
        write_json(root / "truth" / "maturity.json",
                   maturity_report(root / "truth", issues, plan, slot, proof["capture_sha256"]))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plan", type=Path, required=True)
    parser.add_argument("--plan-sha256", required=True)
    parser.add_argument("--approved-at", required=True)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--slot", required=True)
    parser.add_argument("--phase", choices=("first", "last", "finalize"), required=True)
    parser.add_argument("command", choices=("fetch", "collect", "complete"))
    args = parser.parse_args()
    plan = read_plan(args.plan, args.plan_sha256, utc(args.approved_at))
    slot = date.fromisoformat(args.slot)
    require({"slot": args.slot, "phase": args.phase} in tasks(plan, datetime.now(timezone.utc).date()),
            "Truth job outside fixed calendar")
    if args.command == "fetch":
        print(fetch_job(GitHub(os.environ["GITHUB_REPOSITORY"]), args.root, plan, slot, args.phase))
    elif args.command == "collect":
        proof, issues = read_capture(args.root, plan, slot)
        prepare(issues, plan, slot, proof["capture_sha256"],
                args.root / "catalog" / "ghcnh-station-list.txt", args.root / "truth")
    else:
        complete(args.root, plan, slot, args.phase, os.environ["GITHUB_SHA"])


if __name__ == "__main__":
    main()
