"""Acquire bounded public GHCNh inputs for one prospectively frozen issue."""
from __future__ import annotations

import argparse
import json
from urllib.error import HTTPError, URLError
from datetime import date, datetime, timezone
from pathlib import Path

from .campaign import read_issue, read_plan
from .campaign_truth import CATALOG, collection_period, expected_files, truth_captures
from .prospective import TRUTH_ROOT, digest, read_bounded_file, require, truth_windows, utc
from .prospective_truth import fetch

CATALOG_LIMIT = 8 * 1024 * 1024


def fetch_catalog(path):
    """Create the exact catalogue snapshot before plan approval; never replace it."""
    raw, metadata = fetch(TRUTH_ROOT + "/doc/" + CATALOG, CATALOG_LIMIT)
    with path.open("xb") as fp:
        fp.write(raw)
    return metadata


def prepare(issues, plan, slot, capture_sha, catalog, directory, *, clock=None):
    clock = clock or (lambda: datetime.now(timezone.utc))
    captures = truth_captures(issues)
    lower, upper = plan.window(slot)
    require(all(lower <= capture.frozen < upper for capture in captures),
            "Capture outside declared slot")
    earliest, deadline = collection_period(captures)
    require(earliest <= clock() < deadline, "Outside declared truth acquisition period")
    raw_catalog = read_bounded_file(catalog, CATALOG_LIMIT)
    require(digest(raw_catalog) == plan.catalog_sha256, "Predeclared station catalogue changed")
    directory.mkdir(parents=True, exist_ok=False)
    windows = "".join(f"{grid}\t{station}\t{start.isoformat()}\t{end.isoformat()}\n"
                      for grid, station, start, end in truth_windows(captures)).encode()
    sources = {}
    for name, (url, limit) in expected_files(captures).items():
        if name == CATALOG:
            raw = raw_catalog
            metadata = {"url": url, "bytes": len(raw), "sha256": digest(raw)}
        else:
            try:
                raw, metadata = fetch(url, limit)
            except HTTPError as error:
                error.close()
                if error.code not in (403, 404, 410, 429) and not 500 <= error.code <= 599:
                    raise
                sources[name] = {"url": url, "unavailable": "HTTP", "http_status": error.code}
                continue
            except (URLError, TimeoutError):
                sources[name] = {"url": url, "unavailable": "TRANSPORT"}
                continue
        (directory / name).write_bytes(raw)
        sources[name] = metadata
    collected = clock()
    require(earliest <= collected < deadline, "Collection completed outside declared truth period")
    (directory / "windows.tsv").write_bytes(windows)
    # A manifest is written last. Explicit unavailable archives cannot supply truth.
    manifest = {
        "capture_sha256": capture_sha,
        "plan_sha256": plan.plan_sha256,
        "slot_date": slot.isoformat(),
        "collected_at": collected.isoformat(),
        "windows_sha256": digest(windows),
        "files": sources,
    }
    (directory / "source-manifest.json").write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    catalog = sub.add_parser("catalog")
    catalog.add_argument("--out", type=Path, required=True)
    truth = sub.add_parser("truth")
    for name in ("plan", "capture", "manifest", "catalog", "out-dir"):
        truth.add_argument("--" + name, type=Path, required=True)
    for name in ("plan-sha256", "approved-at", "slot-date", "capture-sha256",
                 "probe-sha", "artifact-created-at"):
        truth.add_argument("--" + name, required=True)
    args = parser.parse_args()
    if args.command == "catalog":
        print(json.dumps(fetch_catalog(args.out), sort_keys=True))
        return
    plan = read_plan(args.plan, args.plan_sha256, utc(args.approved_at))
    slot = date.fromisoformat(args.slot_date)
    issues = read_issue(args.capture, args.manifest, plan, slot, args.capture_sha256,
                        args.probe_sha, utc(args.artifact_created_at))
    prepare(issues, plan, slot, args.capture_sha256, args.catalog, args.out_dir)


if __name__ == "__main__":
    main()
