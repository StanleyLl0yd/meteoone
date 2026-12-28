"""Read frozen M6 public-grid campaign evidence without changing the consumed pilot."""
from __future__ import annotations

import json
import re
from dataclasses import dataclass
from datetime import date, datetime, time, timedelta, timezone
from pathlib import Path

from .prospective import Capture, HOUR, VARIANTS, digest, point, read_bounded_file, require, utc

GRIDS = {
    "berlin_public": (52.5, 13.4, "Europe/Berlin", "GMI0000EDDI"),
    "reykjavik_public": (64.1, -21.9, "Atlantic/Reykjavik", "ICM00004838"),
    "chicago_public": (41.9, -87.6, "America/Chicago", "USL000OKSI2"),
    "omsk_public": (55.0, 73.3, "Asia/Omsk", "RSI0000UNOO"),
}
FAMILIES = frozenset(VARIANTS[2:])
SOURCE_IDENTITIES = frozenset(
    [(f"OPEN_METEO/{family}") for family in FAMILIES]
    + ["NOAA_NOMADS/NOAA_GFS", "ECMWF_OPEN_DATA/ECMWF_IFS", "DWD_OPEN_DATA/DWD_ICON"]
)
SLOT_COUNT = 6
CAPTURE_LIMIT = 8 * 1024 * 1024


def hex_digest(value, length):
    require(isinstance(value, str) and re.fullmatch(rf"[a-f0-9]{{{length}}}", value) is not None,
            "Invalid evidence identity")
    return value


@dataclass(frozen=True)
class CampaignPlan:
    anchor: date
    production_sha: str
    catalog_sha256: str
    approved_at: datetime
    plan_sha256: str

    @property
    def slots(self):
        return tuple(self.anchor + timedelta(days=index) for index in range(SLOT_COUNT))

    def window(self, slot):
        require(slot in self.slots, "Slot was not predeclared")
        return (datetime.combine(slot, time(8), timezone.utc),
                datetime.combine(slot, time(12), timezone.utc))


def read_plan(path: Path, expected_digest: str, approved_at: datetime):
    raw = read_bounded_file(path, 64 * 1024)
    require(digest(raw) == hex_digest(expected_digest, 64), "Plan digest mismatch")
    data = json.loads(raw)
    require(data["schema"] == 1 and data["kind"] == "m6_public_grid_campaign",
            "Wrong campaign plan schema")
    require(data["grids"] == {key: list(value) for key, value in GRIDS.items()},
            "Fixed grids or stations changed")
    require(data["slot_count"] == SLOT_COUNT and data["issue_utc_hour"] == 9
            and data["window_utc_hours"] == [8, 12], "Campaign schedule changed")
    plan = CampaignPlan(date.fromisoformat(data["anchor_date"]),
                        hex_digest(data["production_sha"], 40),
                        hex_digest(data["catalog_sha256"], 64),
                        approved_at, expected_digest)
    require(approved_at.utcoffset() == timedelta(0)
            and approved_at < plan.window(plan.anchor)[0], "Plan not approved before the first slot")
    return plan


@dataclass(frozen=True)
class Publication:
    sequence: int
    preliminary: bool
    capture: Capture


@dataclass(frozen=True)
class GridIssue:
    grid: str
    outcome: str
    publications: tuple[Publication, ...]

    @property
    def final(self):
        return next((revision for revision in self.publications if not revision.preliminary), None)


def parse_publication(value, grid, frozen, lower, upper):
    sequence = value["publication_sequence"]
    preliminary = value["preliminary"]
    require(type(sequence) is int and sequence > 0 and type(preliminary) is bool,
            "Invalid publication identity or stage")
    issued = utc(value["published_at"])
    generated = utc(value["generated_at"])
    require(lower <= generated <= issued <= frozen < upper, "Invalid generation/publication/freeze order")
    values = value["variants"]
    require(set(values) == set(VARIANTS), "Unexpected comparison variants")
    variants = {}
    for name in VARIANTS:
        rows = values[name]
        if rows is None:
            require(name in FAMILIES, "Missing delivered or equal-family forecast")
            variants[name] = {}
            continue
        points = [point(row) for row in rows]
        times = [p.time for p in points]
        require(1 <= len(times) <= 72 and times == sorted(set(times)),
                "Duplicate or unordered forecast timestamps")
        variants[name] = {p.time: p for p in points}
    horizon = tuple(variants["delivered"])
    require(len(horizon) == 72 and all(b - a == HOUR for a, b in zip(horizon, horizon[1:])),
            "Invalid delivered horizon")
    require(tuple(variants["equal"]) == horizon, "Equal-family horizon differs")
    require(all(set(v) <= set(horizon) for v in variants.values()), "Forecast outside horizon")

    identities = set()
    for source in value["source_forecasts"]:
        identity = f'{source["provider"]}/{source["model_family"]}'
        require(identity in SOURCE_IDENTITIES and identity not in identities,
                "Invalid or duplicate source identity")
        identities.add(identity)
        source_generated = utc(source["generated_at"])
        require(lower <= source_generated <= issued, "Source generated outside issue")
        require(source["provider"] == "OPEN_METEO" or source["model_run"] is not None,
                "Missing official model run provenance")
        if source["model_run"] is not None:
            require(utc(source["model_run"]) <= source_generated, "Model run after source generation")
        points = [point(row) for row in source["hourly"]]
        times = [p.time for p in points]
        require(1 <= len(times) <= 72 and times == sorted(set(times)) and set(times) <= set(horizon),
                "Invalid source forecast horizon")
    failed = value["failed_sources"]
    require(identities and isinstance(failed, list) and len(failed) == len(set(failed))
            and set(failed) <= SOURCE_IDENTITIES - identities, "Invalid failed source identities")
    for family in FAMILIES:
        require(bool(variants[family]) == any(identity.endswith("/" + family) for identity in identities),
                "Family availability differs from accepted inputs")
    capture = Capture(grid, GRIDS[grid][3], issued, frozen, variants, tuple(failed))
    require(bool(capture.eligible), "No forecast times after artifact freeze")
    return Publication(sequence, preliminary, capture)


def parse_issue(data, plan, slot, frozen):
    lower, upper = plan.window(slot)
    require(lower <= frozen < upper, "Artifact freeze outside declared slot")
    require(data["schema"] == 1 and data["capture_kind"] == "prospective_public_grid_campaign"
            and data["slot_date"] == slot.isoformat(), "Wrong capture kind or slot")
    return parse_records(data["records"], frozen, lower, upper)


def parse_probe(data, started, finished):
    """Validate acquisition plumbing only; a probe is never accepted by read_issue."""
    require(started.utcoffset() == finished.utcoffset() == timedelta(0)
            and timedelta(0) < finished - started <= timedelta(hours=1),
            "Invalid isolated probe timing")
    require(data["schema"] == 1 and data["capture_kind"] == "prospective_public_grid_campaign_probe"
            and data["slot_date"] == started.date().isoformat(), "Wrong isolated probe schema")
    return parse_records(data["records"], finished, started, finished + timedelta(seconds=1))


def parse_records(records, frozen, lower, upper):
    require([record["id"] for record in records] == list(GRIDS), "Unexpected grid order or missing grid record")
    issues = []
    for record in records:
        grid = record["id"]
        require((record["latitude"], record["longitude"], record["time_zone"], record["station_id"]) == GRIDS[grid],
                "Public station/grid changed")
        outcome = record["outcome"]
        require(outcome in ("UPDATED", "UPDATED_WITH_DEGRADATION", "UNAVAILABLE", "FAILED"),
                "Unknown refresh outcome")
        rows = record["publications"]
        require(isinstance(rows, list) and len(rows) <= 7, "Too many publications")
        revisions = tuple(parse_publication(row, grid, frozen, lower, upper) for row in rows)
        sequences = [revision.sequence for revision in revisions]
        issued = [revision.capture.issued for revision in revisions]
        require(sequences == sorted(set(sequences)) and issued == sorted(issued),
                "Duplicate or nonmonotone publications")
        finals = [revision for revision in revisions if not revision.preliminary]
        success = outcome in ("UPDATED", "UPDATED_WITH_DEGRADATION")
        require(len(finals) == int(success) and (not finals or finals[0] == revisions[-1]),
                "Final publication does not match refresh outcome or order")
        issues.append(GridIssue(grid, outcome, revisions))
    return tuple(issues)


def read_issue(path: Path, manifest_path: Path, plan: CampaignPlan, slot: date,
               expected_capture_sha: str, expected_probe_sha: str, frozen: datetime):
    raw = read_bounded_file(path, CAPTURE_LIMIT)
    require(digest(raw) == hex_digest(expected_capture_sha, 64), "Capture digest mismatch")
    manifest = json.loads(read_bounded_file(manifest_path, 64 * 1024))
    require(manifest["capture_sha256"] == expected_capture_sha and manifest["capture_bytes"] == len(raw)
            and manifest["production_sha"] == plan.production_sha
            and manifest["probe_sha"] == hex_digest(expected_probe_sha, 40)
            and manifest["plan_sha256"] == plan.plan_sha256
            and manifest["catalog_sha256"] == plan.catalog_sha256
            and manifest["slot_date"] == slot.isoformat()
            and manifest["evaluation_status"] == "unscored_future_observations_required",
            "Capture manifest identity mismatch")
    return parse_issue(json.loads(raw), plan, slot, frozen)
