import copy
import json
import tempfile
import unittest
from datetime import date, datetime, timedelta, timezone
from pathlib import Path

from research.forecast_benchmark.campaign import GRIDS, parse_issue, parse_probe, read_issue, read_plan
from research.forecast_benchmark.prospective import digest


UTC = timezone.utc
ANCHOR = date(2027, 1, 1)
APPROVED = datetime(2026, 12, 31, 12, tzinfo=UTC)
GENERATED = datetime(2027, 1, 1, 9, tzinfo=UTC)
FROZEN = GENERATED + timedelta(minutes=5)


def forecast_point(at):
    return {
        "valid_at": at.isoformat(), "temperature_c": 1.0, "pressure_hpa": 1014.0,
        "wind_speed_mps": 2.0, "wind_direction_degrees": 90.0,
        "precipitation_mm": None, "precipitation_start": None, "precipitation_end": None,
    }


def revision(sequence, preliminary):
    rows = [forecast_point(GENERATED + timedelta(hours=hour)) for hour in range(1, 73)]
    return {
        "publication_sequence": sequence, "preliminary": preliminary,
        "generated_at": GENERATED.isoformat(),
        "published_at": (GENERATED + timedelta(seconds=sequence)).isoformat(),
        "source_forecasts": [{
            "provider": "OPEN_METEO", "model_family": "NOAA_GFS", "model_run": None,
            "generated_at": GENERATED.isoformat(), "hourly": rows,
        }],
        "failed_sources": ["ECMWF_OPEN_DATA/ECMWF_IFS"] if not preliminary else [],
        "variants": {"delivered": rows, "equal": rows, "NOAA_GFS": rows,
                     "ECMWF_IFS": None, "DWD_ICON": None},
    }


def issue():
    return {
        "schema": 1, "capture_kind": "prospective_public_grid_campaign", "slot_date": ANCHOR.isoformat(),
        "records": [
            {"id": key, "latitude": grid[0], "longitude": grid[1], "time_zone": grid[2],
             "station_id": grid[3], "outcome": "UPDATED_WITH_DEGRADATION",
             "publications": [revision(1, True), revision(2, False)]}
            for key, grid in GRIDS.items()
        ],
    }


class CampaignTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.plan_path = self.directory / "plan.json"
        self.plan_path.write_text(json.dumps({
            "schema": 1, "kind": "m6_public_grid_campaign", "anchor_date": ANCHOR.isoformat(),
            "production_sha": "a" * 40, "catalog_sha256": "b" * 64, "grids": GRIDS,
            "slot_count": 6, "issue_utc_hour": 9, "window_utc_hours": [8, 12],
        }))
        self.plan_digest = digest(self.plan_path.read_bytes())
        self.plan = read_plan(self.plan_path, self.plan_digest, APPROVED)

    def test_fixed_plan_before_first_slot(self):
        self.assertEqual(self.plan.slots, tuple(ANCHOR + timedelta(days=index) for index in range(6)))
        with self.assertRaises(ValueError):
            read_plan(self.plan_path, self.plan_digest, GENERATED)
        changed = json.loads(self.plan_path.read_text())
        changed["grids"]["berlin_public"][3] = "OTHER"
        self.plan_path.write_text(json.dumps(changed))
        with self.assertRaises(ValueError):
            read_plan(self.plan_path, digest(self.plan_path.read_bytes()), APPROVED)

    def test_publications_are_separated_and_failed_grid_remains_missing(self):
        data = issue()
        data["records"][1]["outcome"] = "FAILED"
        data["records"][1]["publications"].pop()
        data["records"][2]["outcome"] = "UNAVAILABLE"
        data["records"][2]["publications"] = []
        results = parse_issue(data, self.plan, ANCHOR, FROZEN)
        self.assertEqual(tuple(result.grid for result in results), tuple(GRIDS))
        self.assertEqual(results[0].final.sequence, 2)
        self.assertTrue(results[0].publications[0].preliminary)
        self.assertIsNone(results[1].final)
        self.assertEqual(len(results[1].publications), 1)
        self.assertIsNone(results[2].final)
        self.assertEqual(len(results[0].final.capture.eligible), 72)

    def test_rejects_replaced_slot_and_outside_freeze(self):
        with self.assertRaises(ValueError):
            parse_issue(issue(), self.plan, ANCHOR + timedelta(days=6), FROZEN)
        with self.assertRaises(ValueError):
            parse_issue(issue(), self.plan, ANCHOR, GENERATED.replace(hour=12))
        with self.assertRaises(ValueError):
            parse_issue(issue(), self.plan, ANCHOR, GENERATED)

    def test_isolated_probe_can_validate_but_never_count_as_campaign(self):
        data = issue()
        data["capture_kind"] = "prospective_public_grid_campaign_probe"
        self.assertEqual(len(parse_probe(data, GENERATED, FROZEN)), 4)
        with self.assertRaises(ValueError):
            parse_issue(data, self.plan, ANCHOR, FROZEN)
        with self.assertRaises(ValueError):
            parse_probe(issue(), GENERATED, FROZEN)

    def test_rejects_dropped_grid_and_duplicate_revision(self):
        data = issue()
        data["records"].pop()
        with self.assertRaises(ValueError):
            parse_issue(data, self.plan, ANCHOR, FROZEN)
        data = issue()
        data["records"][0]["publications"][1]["publication_sequence"] = 1
        with self.assertRaises(ValueError):
            parse_issue(data, self.plan, ANCHOR, FROZEN)

    def test_rejects_success_without_final_and_family_without_source(self):
        data = issue()
        data["records"][0]["publications"].pop()
        with self.assertRaises(ValueError):
            parse_issue(data, self.plan, ANCHOR, FROZEN)
        data = issue()
        final = data["records"][0]["publications"][-1]
        final["variants"]["DWD_ICON"] = copy.deepcopy(final["variants"]["NOAA_GFS"])
        with self.assertRaises(ValueError):
            parse_issue(data, self.plan, ANCHOR, FROZEN)

    def test_rejects_official_source_without_model_run(self):
        data = issue()
        data["records"][0]["publications"][0]["source_forecasts"][0]["provider"] = "NOAA_NOMADS"
        with self.assertRaises(ValueError):
            parse_issue(data, self.plan, ANCHOR, FROZEN)

    def test_frozen_manifest_binds_plan_source_slot_and_capture_digest(self):
        capture_path = self.directory / "capture.json"
        manifest_path = self.directory / "manifest.json"
        raw = json.dumps(issue()).encode()
        capture_path.write_bytes(raw)
        sha = digest(raw)
        manifest = {
            "capture_sha256": sha, "capture_bytes": len(raw), "production_sha": self.plan.production_sha,
            "probe_sha": "c" * 40, "plan_sha256": self.plan.plan_sha256,
            "catalog_sha256": self.plan.catalog_sha256, "slot_date": ANCHOR.isoformat(),
            "evaluation_status": "unscored_future_observations_required",
        }
        manifest_path.write_text(json.dumps(manifest))
        results = read_issue(capture_path, manifest_path, self.plan, ANCHOR, sha, "c" * 40, FROZEN)
        self.assertEqual(len(results), 4)
        for key, changed in (("slot_date", "2027-01-02"), ("catalog_sha256", "d" * 64),
                             ("production_sha", "d" * 40), ("probe_sha", "d" * 40),
                             ("plan_sha256", "d" * 64), ("capture_bytes", len(raw) + 1)):
            manifest_path.write_text(json.dumps({**manifest, key: changed}))
            with self.subTest(key=key), self.assertRaises(ValueError):
                read_issue(capture_path, manifest_path, self.plan, ANCHOR, sha, "c" * 40, FROZEN)
        manifest_path.write_text(json.dumps(manifest))
        capture_path.write_bytes(raw + b"\n")
        with self.assertRaises(ValueError):
            read_issue(capture_path, manifest_path, self.plan, ANCHOR, sha, "c" * 40, FROZEN)


if __name__ == "__main__":
    unittest.main()
