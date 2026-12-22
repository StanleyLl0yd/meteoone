"""Verify campaign truth identities and score each actual publication separately."""
from __future__ import annotations

import csv
import json
from datetime import datetime, timedelta, timezone
from pathlib import Path

from .campaign import hex_digest
from .prospective import (
    COVERAGE_COLUMNS, DURATIONS, TOLERANCE, TRUTH_ROOT, Truth, digest, finite,
    read_bounded_file, read_truth, require, score, truth_windows, utc,
)

CATALOG = "ghcnh-station-list.txt"
MATURITY_GRACE = timedelta(days=14)


def truth_captures(issues):
    """One union window per grid with a publication, not one truth fetch per revision."""
    return tuple(
        max((p.capture for p in issue.publications), key=lambda c: c.times[-1])
        for issue in issues if issue.publications
    )


def expected_files(captures):
    files = {CATALOG: (TRUTH_ROOT + "/doc/" + CATALOG, 8 * 1024 * 1024)}
    for _, station, start, end in truth_windows(captures):
        last_year = end.year
        for year in range(start.year, last_year + 1):
            name = f"GHCNh_{station}_{year}.psv"
            files[name] = (f"{TRUTH_ROOT}/access/by-year/{year}/psv/{name}", 32 * 1024 * 1024)
    return files


def collection_period(captures):
    windows = truth_windows(captures)
    require(windows, "No actual publication to evaluate")
    end = max(window[3] for window in windows)
    return end, end + MATURITY_GRACE


def verify_bundle(directory: Path, issues, plan, slot, capture_sha, *, as_of=None):
    """Verify provenance and determine maturity without calculating forecast scores."""
    captures = truth_captures(issues)
    require(captures, "No actual publication to evaluate")
    lower, upper = plan.window(slot)
    require(all(lower <= capture.frozen < upper for capture in captures),
            "Publication freeze is outside the declared slot")
    windows = truth_windows(captures)
    window_data = "".join(f"{grid}\t{station}\t{start.isoformat()}\t{end.isoformat()}\n"
                          for grid, station, start, end in windows).encode()
    require(read_bounded_file(directory / "windows.tsv", 4096) == window_data,
            "Truth windows differ from the actual frozen publications")
    raw_manifest = read_bounded_file(directory / "source-manifest.json", 64 * 1024)
    manifest = json.loads(raw_manifest)
    require(manifest["capture_sha256"] == hex_digest(capture_sha, 64)
            and manifest["plan_sha256"] == plan.plan_sha256
            and manifest["slot_date"] == slot.isoformat()
            and manifest["windows_sha256"] == digest(window_data),
            "Truth manifest identity differs from campaign capture")
    as_of = as_of or datetime.now(timezone.utc)
    collected = utc(manifest["collected_at"])
    earliest, deadline = collection_period(captures)
    require(earliest <= collected < deadline and collected <= as_of, "Truth collected outside declared maturity period")
    files = expected_files(captures)
    require(set(manifest["files"]) == set(files), "Unexpected raw truth payload set")
    unavailable_files = set()
    for name, (url, limit) in files.items():
        item = manifest["files"][name]
        if "unavailable" in item:
            reason = item["unavailable"]
            status = item.get("http_status")
            require(name != CATALOG and item["url"] == url and not (directory / name).exists()
                    and ((reason == "HTTP" and type(status) is int
                          and (status in (403, 404, 410, 429) or 500 <= status <= 599)
                          and set(item) == {"url", "unavailable", "http_status"})
                         or (reason == "TRANSPORT" and set(item) == {"url", "unavailable"})),
                    "Invalid unavailable archive evidence")
            unavailable_files.add(name)
            continue
        raw = read_bounded_file(directory / name, limit)
        require(item["url"] == url and item["bytes"] == len(raw) and item["sha256"] == digest(raw),
                "Raw truth payload identity or digest mismatch")
        if name == CATALOG:
            require(digest(raw) == plan.catalog_sha256, "Predeclared station catalogue changed")

    truth, truth_digest = read_truth(directory / "truth.tsv", captures)
    coverage_raw = read_bounded_file(directory / "coverage.tsv", 4096)
    reader = csv.DictReader(coverage_raw.decode("utf-8").splitlines(), delimiter="\t")
    require(tuple(reader.fieldnames or ()) == COVERAGE_COLUMNS, "Wrong coverage schema")
    coverage = list(reader)
    require([row["grid"] for row in coverage] == [window[0] for window in windows],
            "Missing or unexpected coverage grid")
    mature = set()
    unavailable_grids = set()
    for row, (grid, station, start, end) in zip(coverage, windows, strict=True):
        require(None not in row and all(v is not None for v in row.values()), "Malformed coverage row")
        distance = finite(float(row["distance_km"]))
        require(row["station_id"] == station and 0 <= distance <= 75, "Invalid truth station/distance")
        latest = utc(row["latest_raw_at"]) if row["latest_raw_at"] else None
        require(latest is None or latest <= collected, "Raw truth timestamp after collection")
        unavailable = any(f"GHCNh_{station}_{year}.psv" in unavailable_files
                          for year in range(start.year, end.year + 1))
        if unavailable:
            unavailable_grids.add(grid)
        elif latest is not None and latest >= end:
            mature.add(grid)
        retained, surface, precip = (int(row[key]) for key in ("retained_raw", "surface_count", "precipitation_count"))
        require(0 <= surface <= retained and 0 <= precip <= retained * len(DURATIONS), "Invalid coverage counts")
        require(surface == len(truth[grid].surface) and precip == len(truth[grid].precipitation),
                "Normalized truth and coverage counts differ")
        require(latest is not None or retained == 0, "Missing latest raw timestamp with retained observations")
        require(not unavailable or (latest is None and retained == surface == precip == 0),
                "Unavailable annual archive cannot supply partial-window truth")

    return {
        "mature": mature, "unavailable_grids": unavailable_grids, "window_count": len(windows),
        "deadline": deadline, "as_of": as_of,
        "truth": truth, "truth_digest": truth_digest, "coverage": coverage,
        "source_manifest_sha256": digest(raw_manifest), "coverage_sha256": digest(coverage_raw),
    }


def verify_and_score(directory: Path, issues, plan, slot, capture_sha, *, as_of=None):
    """Fail closed until mature or the declared finite waiting period ends."""
    bundle = verify_bundle(directory, issues, plan, slot, capture_sha, as_of=as_of)
    mature, deadline, as_of = bundle["mature"], bundle["deadline"], bundle["as_of"]
    require(len(mature) == bundle["window_count"] or as_of >= deadline,
            "GHCNh archive has not progressed beyond the declared verification window")
    truth = bundle["truth"]
    results = []
    for issue in issues:
        final = None
        previews = []
        for revision in issue.publications if issue.grid in mature else ():
            capture = revision.capture
            end = capture.times[-1] + TOLERANCE + timedelta(seconds=1)
            grid_truth = truth[issue.grid]
            subset = Truth(
                surface={t: p for t, p in grid_truth.surface.items() if capture.frozen <= t < end},
                precipitation={interval: value for interval, value in grid_truth.precipitation.items()
                               if capture.frozen <= interval[1] < end},
            )
            result = {"publication_sequence": revision.sequence, **score(capture, subset)}
            if revision.preliminary:
                previews.append(result)
            else:
                final = result
        status = ("MATURE" if issue.grid in mature else
                  "ARCHIVE_UNAVAILABLE_AT_DEADLINE" if issue.grid in bundle["unavailable_grids"] else
                  "ARCHIVE_IMMATURE_AT_DEADLINE" if issue.publications else "NO_PUBLICATION")
        results.append({"grid": issue.grid, "outcome": issue.outcome, "truth_status": status,
                        "final_publication_present": issue.final is not None,
                        "observed_preliminary_count": sum(revision.preliminary for revision in issue.publications),
                        "final": final, "preliminary_revisions": previews})
    return {"slot_date": slot.isoformat(), "capture_sha256": capture_sha,
            "source_manifest_sha256": bundle["source_manifest_sha256"], "normalized_truth_sha256": bundle["truth_digest"],
            "coverage_sha256": bundle["coverage_sha256"], "coverage": bundle["coverage"],
            "maturity_deadline": deadline.isoformat(), "evaluated_at": as_of.isoformat(),
            "grids": results}
