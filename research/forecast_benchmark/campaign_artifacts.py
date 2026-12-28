"""Verify independently retrieved GitHub metadata and safely unpack campaign evidence."""
from __future__ import annotations

import io
import json
import zipfile
from pathlib import Path

from .campaign import CAPTURE_LIMIT, hex_digest, read_issue
from .prospective import digest, read_bounded_file, require, utc

CATALOG_ARTIFACT_ID = 17544251601
CATALOG_ARCHIVE_SHA = "75c6a5c0f0bfd2d34f1f00830c87611139ba543183a77ec14137b46cb178dda7"
CATALOG_PROBE_SHA = "2837a1a8e9df3ce95f8e527e77431cce1a059e05"
CATALOG_RUN_ID = 51051179749


def verified_members(archive, metadata, limits, *, zip_limit, optional=()):
    raw = read_bounded_file(archive, zip_limit)
    require(metadata["expired"] is False
            and metadata["size_in_bytes"] == len(raw)
            and metadata["digest"] == "sha256:" + digest(raw),
            "GitHub artifact size, digest or retention mismatch")
    with zipfile.ZipFile(io.BytesIO(raw)) as zipped:
        members = zipped.infolist()
        names = {m.filename for m in members}
        require(len(members) == len(names) and set(limits) - set(optional) <= names <= set(limits),
                "Artifact members differ from declared evidence")
        result = {}
        for member in members:
            limit = limits[member.filename]
            require(0 < member.file_size <= limit and not member.is_dir(),
                    "Artifact member exceeds bound or is not a file")
            # Never extract provider filenames to disk; read only exact allowlisted entries.
            with zipped.open(member) as stream:
                value = stream.read(limit + 1)
            require(len(value) == member.file_size, "Artifact member length mismatch")
            result[member.filename] = value
        return result


def retain(directory, members):
    directory.mkdir(parents=True, exist_ok=False)
    for name, value in members.items():
        with (directory / name).open("xb") as fp:
            fp.write(value)


def extract_catalog(archive, metadata, plan, directory):
    require(metadata["id"] == CATALOG_ARTIFACT_ID
            and metadata["name"] == "m6-fixed-catalog"
            and metadata["digest"] == "sha256:" + CATALOG_ARCHIVE_SHA
            and metadata["workflow_run"]["id"] == CATALOG_RUN_ID
            and metadata["workflow_run"]["head_sha"] == CATALOG_PROBE_SHA,
            "Pinned catalogue artifact identity mismatch")
    files = verified_members(archive, metadata,
                             {"ghcnh-station-list.txt": 8 * 1024 * 1024,
                              "catalog-metadata.json": 4096, "qualification.xml": 64 * 1024},
                             zip_limit=9 * 1024 * 1024)
    require(digest(files["ghcnh-station-list.txt"]) == plan.catalog_sha256,
            "Pinned catalogue bytes changed")
    retain(directory, files)


def extract_capture(archive, metadata, run, workflow_id, plan, slot, probe_sha, directory):
    expected_name = "m6-capture-" + slot.isoformat()
    created = utc(metadata["created_at"])
    lower, upper = plan.window(slot)
    require(lower <= created < upper and metadata["name"] == expected_name,
            "Capture artifact outside declared slot or wrong name")
    require(type(metadata["id"]) is int and metadata["id"] > 0
            and run["id"] == metadata["workflow_run"]["id"]
            and run["head_sha"] == metadata["workflow_run"]["head_sha"]
            and run["head_branch"] == metadata["workflow_run"]["head_branch"] == "main"
            and run["workflow_id"] == workflow_id and run["event"] == "schedule"
            and run["run_attempt"] == 1 and run["conclusion"] == "success"
            and lower <= utc(run["created_at"]) <= created,
            "Capture is not from the original successful scheduled run")
    hex_digest(run["head_sha"], 40)
    files = verified_members(archive, metadata,
                             {"prospective-capture.json": CAPTURE_LIMIT,
                              "prospective-manifest.json": 64 * 1024},
                             zip_limit=CAPTURE_LIMIT + 128 * 1024)
    capture_sha = digest(files["prospective-capture.json"])
    retain(directory, files)
    # Independent artifact creation time, not the pre-upload clock, determines eligibility.
    issues = read_issue(directory / "prospective-capture.json",
                        directory / "prospective-manifest.json", plan, slot,
                        capture_sha, probe_sha, created)
    return issues, {"artifact_id": metadata["id"], "artifact_created_at": created.isoformat(),
                    "capture_sha256": capture_sha, "archive_sha256": metadata["digest"][7:],
                    "workflow_run_id": run["id"], "workflow_head_sha": run["head_sha"]}


def main():
    import argparse
    from datetime import date

    from .campaign import read_plan

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plan", type=Path, required=True)
    parser.add_argument("--plan-sha256", required=True)
    parser.add_argument("--approved-at", required=True)
    parser.add_argument("--archive", type=Path, required=True)
    parser.add_argument("--metadata", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("catalog")
    capture = sub.add_parser("capture")
    capture.add_argument("--run", type=Path, required=True)
    capture.add_argument("--workflow-id", type=int, required=True)
    capture.add_argument("--slot-date", required=True)
    capture.add_argument("--probe-sha", required=True)
    args = parser.parse_args()
    plan = read_plan(args.plan, args.plan_sha256, utc(args.approved_at))
    metadata = json.loads(read_bounded_file(args.metadata, 64 * 1024))
    if args.command == "catalog":
        extract_catalog(args.archive, metadata, plan, args.out_dir)
        return
    run = json.loads(read_bounded_file(args.run, 128 * 1024))
    _, proof = extract_capture(args.archive, metadata, run, args.workflow_id, plan,
                               date.fromisoformat(args.slot_date), args.probe_sha, args.out_dir)
    with (args.out_dir / "independent-proof.json").open("x", encoding="utf-8") as stream:
        json.dump(proof, stream, indent=2, sort_keys=True)
        stream.write("\n")


if __name__ == "__main__":
    main()
