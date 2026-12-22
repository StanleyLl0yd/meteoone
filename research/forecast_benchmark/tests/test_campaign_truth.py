import csv
import json
import unittest
from unittest.mock import patch
from dataclasses import replace
from datetime import datetime, timedelta, timezone

from research.forecast_benchmark.campaign import GRIDS, parse_issue
from research.forecast_benchmark.campaign_truth import CATALOG, collection_period, expected_files, truth_captures, verify_and_score
from research.forecast_benchmark.campaign_download import prepare
from research.forecast_benchmark.prospective import (
    COVERAGE_COLUMNS, TRUTH_COLUMNS, Capture, Point, digest, truth_windows,
)
from research.forecast_benchmark.tests import test_campaign as fixtures

ANCHOR, FROZEN, GENERATED = fixtures.ANCHOR, fixtures.FROZEN, fixtures.GENERATED


class CampaignTruthTest(unittest.TestCase):
    def setUp(self):
        helper = fixtures.CampaignTest()
        helper.setUp()
        self.addCleanup(helper.doCleanups)
        self.directory = helper.directory
        self.plan = replace(helper.plan, catalog_sha256=digest(b"fixed synthetic catalogue"))
        data = fixtures.issue()
        for record in data["records"][1:]:
            record["outcome"] = "UNAVAILABLE"
            record["publications"] = []
        for publication in data["records"][0]["publications"]:
            gfs = publication["source_forecasts"][0]
            for family in ("ECMWF_IFS", "DWD_ICON"):
                publication["source_forecasts"].append({**gfs, "model_family": family})
                publication["variants"][family] = publication["variants"]["NOAA_GFS"]
        self.issues = parse_issue(data, self.plan, ANCHOR, FROZEN)
        self.captures = truth_captures(self.issues)
        self.windows = truth_windows(self.captures)
        grid, station, start, end = self.windows[0]
        self.end = end
        windows = f"{grid}\t{station}\t{start.isoformat()}\t{end.isoformat()}\n".encode()
        (self.directory / "windows.tsv").write_bytes(windows)
        self.manifest = {
            "capture_sha256": "c" * 64, "plan_sha256": self.plan.plan_sha256,
            "slot_date": ANCHOR.isoformat(), "windows_sha256": digest(windows),
            "collected_at": (end + timedelta(hours=1)).isoformat(), "files": {},
        }
        for filename, (url, _) in expected_files(self.captures).items():
            raw = b"fixed synthetic catalogue" if filename == CATALOG else b"synthetic raw observations"
            (self.directory / filename).write_bytes(raw)
            self.manifest["files"][filename] = {"url": url, "bytes": len(raw), "sha256": digest(raw)}
        self.write_manifest()
        with (self.directory / "truth.tsv").open("w", newline="") as fp:
            writer = csv.DictWriter(fp, fieldnames=TRUTH_COLUMNS, delimiter="\t")
            writer.writeheader()
            writer.writerow({"grid": grid, "station_id": station, "kind": "surface",
                             "end_at": (GENERATED + timedelta(hours=1)).isoformat(),
                             "temperature_c": "1", "pressure_hpa": "1014",
                             "wind_speed_mps": "2", "wind_direction_degrees": "90"})
        self.coverage = {"grid": grid, "station_id": station, "distance_km": "3",
                         "latest_raw_at": end.isoformat(), "retained_raw": "1",
                         "surface_count": "1", "precipitation_count": "0"}
        self.write_coverage()

    def write_manifest(self):
        (self.directory / "source-manifest.json").write_text(json.dumps(self.manifest))

    def write_coverage(self):
        with (self.directory / "coverage.tsv").open("w", newline="") as fp:
            writer = csv.DictWriter(fp, fieldnames=COVERAGE_COLUMNS, delimiter="\t")
            writer.writeheader()
            writer.writerow(self.coverage)

    def evaluate(self, as_of=None):
        return verify_and_score(self.directory, self.issues, self.plan, ANCHOR, "c" * 64,
                                as_of=as_of or self.end + timedelta(hours=1))

    def test_final_and_preliminary_separate_missing_grids_preserved(self):
        result = self.evaluate()
        self.assertEqual(len(result["grids"]), 4)
        berlin = result["grids"][0]
        self.assertEqual(berlin["final"]["publication_sequence"], 2)
        self.assertEqual(berlin["preliminary_revisions"][0]["publication_sequence"], 1)
        self.assertEqual(sum(c["common_paired_count"] for c in berlin["final"]["cells"]
                             if c["parameter"] == "temperature_c"), 1)
        for missing in result["grids"][1:]:
            self.assertIsNone(missing["final"])
            self.assertEqual(missing["preliminary_revisions"], [])

    def test_rejects_immature_source(self):
        self.coverage["latest_raw_at"] = (self.end - timedelta(seconds=1)).isoformat()
        self.write_coverage()
        with self.assertRaises(ValueError):
            self.evaluate()

    def test_immature_grid_remains_explicit_after_deadline(self):
        self.coverage["latest_raw_at"] = (self.end - timedelta(seconds=1)).isoformat()
        self.write_coverage()
        _, deadline = collection_period(self.captures)
        result = self.evaluate(as_of=deadline)
        berlin = result["grids"][0]
        self.assertEqual(berlin["truth_status"], "ARCHIVE_IMMATURE_AT_DEADLINE")
        self.assertTrue(berlin["final_publication_present"])
        self.assertIsNone(berlin["final"])
        self.assertEqual(berlin["observed_preliminary_count"], 1)
        self.assertEqual(berlin["preliminary_revisions"], [])
        self.assertEqual(result["grids"][1]["truth_status"], "NO_PUBLICATION")

    def test_mature_grid_scored_even_when_other_grid_is_stale(self):
        # Add a real publication record for the second grid but no eligible truth.
        other = parse_issue(fixtures.issue(), self.plan, ANCHOR, FROZEN)[1]
        self.issues = (self.issues[0], other, *self.issues[2:])
        captures = truth_captures(self.issues)
        windows = truth_windows(captures)
        data = "".join(f"{g}\t{s}\t{a.isoformat()}\t{b.isoformat()}\n"
                       for g, s, a, b in windows).encode()
        (self.directory / "windows.tsv").write_bytes(data)
        self.manifest["windows_sha256"] = digest(data)
        for name, (url, _) in expected_files(captures).items():
            if name not in self.manifest["files"]:
                raw = b"other archive"
                (self.directory / name).write_bytes(raw)
                self.manifest["files"][name] = {"url": url, "bytes": len(raw), "sha256": digest(raw)}
        self.write_manifest()
        with (self.directory / "coverage.tsv").open("a", newline="") as fp:
            writer = csv.DictWriter(fp, fieldnames=COVERAGE_COLUMNS, delimiter="\t")
            writer.writerow({"grid": other.grid, "station_id": GRIDS[other.grid][3],
                             "distance_km": "4", "latest_raw_at": (FROZEN - timedelta(days=1)).isoformat(),
                             "retained_raw": 0, "surface_count": 0, "precipitation_count": 0})
        with self.assertRaisesRegex(ValueError, "progressed"):
            self.evaluate()
        _, deadline = collection_period(captures)
        result = self.evaluate(as_of=deadline)
        self.assertIsNotNone(result["grids"][0]["final"])
        self.assertIsNone(result["grids"][1]["final"])
        self.assertEqual(result["grids"][1]["truth_status"], "ARCHIVE_IMMATURE_AT_DEADLINE")

    def test_rejects_catalogue_replacement_even_with_updated_manifest(self):
        raw = b"replacement catalogue"
        (self.directory / CATALOG).write_bytes(raw)
        self.manifest["files"][CATALOG]["bytes"] = len(raw)
        self.manifest["files"][CATALOG]["sha256"] = digest(raw)
        self.write_manifest()
        with self.assertRaises(ValueError):
            self.evaluate()

    def test_unavailable_annual_archive_is_explicit_and_never_scored(self):
        from urllib.error import HTTPError
        out = self.directory / "unavailable-attempt"
        def missing_fetch(url, limit):
            raise HTTPError(url, 404, "Not Found", {}, None)
        with patch("research.forecast_benchmark.campaign_download.fetch", side_effect=missing_fetch):
            prepare(self.issues, self.plan, ANCHOR, "c" * 64, self.directory / CATALOG, out,
                    clock=lambda: self.end + timedelta(hours=1))
        manifest = json.loads((out / "source-manifest.json").read_text())
        archive = next(name for name in manifest["files"] if name.endswith(".psv"))
        self.assertEqual(manifest["files"][archive]["http_status"], 404)
        self.assertFalse((out / archive).exists())
        (out / "truth.tsv").write_text("\t".join(TRUTH_COLUMNS) + "\n")
        coverage = {**self.coverage, "latest_raw_at": "", "retained_raw": 0,
                    "surface_count": 0, "precipitation_count": 0}
        with (out / "coverage.tsv").open("w", newline="") as fp:
            writer = csv.DictWriter(fp, fieldnames=COVERAGE_COLUMNS, delimiter="\t")
            writer.writeheader()
            writer.writerow(coverage)
        _, deadline = collection_period(self.captures)
        result = verify_and_score(out, self.issues, self.plan, ANCHOR, "c" * 64, as_of=deadline)
        self.assertEqual(result["grids"][0]["truth_status"], "ARCHIVE_UNAVAILABLE_AT_DEADLINE")
        self.assertIsNone(result["grids"][0]["final"])
        (out / archive).write_bytes(b"unexpected archive")
        with self.assertRaisesRegex(ValueError, "unavailable archive"):
            verify_and_score(out, self.issues, self.plan, ANCHOR, "c" * 64, as_of=deadline)

    def test_collection_deadline_is_exclusive(self):
        _, deadline = collection_period(self.captures)
        self.manifest["collected_at"] = deadline.isoformat()
        self.write_manifest()
        with self.assertRaisesRegex(ValueError, "maturity period"):
            self.evaluate()

    def test_collection_uses_pinned_catalogue_and_refuses_overwrite(self):
        out = self.directory / "attempt"
        catalogue = self.directory / CATALOG
        def fake_fetch(url, limit):
            raw = b"station file"
            return raw, {"url": url, "bytes": len(raw), "sha256": digest(raw)}
        with patch("research.forecast_benchmark.campaign_download.fetch", side_effect=fake_fetch) as fetch:
            prepare(self.issues, self.plan, ANCHOR, "c" * 64, catalogue, out,
                    clock=lambda: self.end + timedelta(hours=1))
            self.assertEqual(fetch.call_count, 1)
            self.assertEqual((out / CATALOG).read_bytes(), catalogue.read_bytes())
            self.assertEqual(json.loads((out / "source-manifest.json").read_text())["plan_sha256"],
                             self.plan.plan_sha256)
            with self.assertRaises(FileExistsError):
                prepare(self.issues, self.plan, ANCHOR, "c" * 64, catalogue, out,
                        clock=lambda: self.end + timedelta(hours=1))
            self.assertEqual(fetch.call_count, 1)

    def test_collection_rejects_future_or_late_attempt_before_network(self):
        _, deadline = collection_period(self.captures)
        for now in (self.end - timedelta(seconds=1), deadline):
            with patch("research.forecast_benchmark.campaign_download.fetch") as fetch:
                with self.assertRaisesRegex(ValueError, "acquisition period"):
                    prepare(self.issues, self.plan, ANCHOR, "c" * 64, self.directory / CATALOG,
                            self.directory / "attempt", clock=lambda: now)
                fetch.assert_not_called()

    def test_exact_new_year_end_includes_maturity_file(self):
        freeze = datetime(2026, 12, 31, 21, tzinfo=timezone.utc)
        from research.forecast_benchmark.prospective import TOLERANCE
        valid = datetime(2027, 1, 1, tzinfo=timezone.utc) - TOLERANCE - timedelta(seconds=1)
        capture = Capture("berlin_public", GRIDS["berlin_public"][3], freeze, freeze,
                          {"delivered": {valid: Point(valid)}}, ())
        self.assertIn("GHCNh_GMI0000EDDI_2027.psv", expected_files((capture,)))

    def test_annual_files_across_year_boundary(self):
        freeze = datetime(2026, 12, 31, 23, tzinfo=timezone.utc)
        valid = freeze + timedelta(hours=2)
        capture = Capture("berlin_public", GRIDS["berlin_public"][3], freeze, freeze,
                          {"delivered": {valid: Point(valid)}}, ())
        files = expected_files((capture,))
        self.assertEqual(set(files), {CATALOG, "GHCNh_GMI0000EDDI_2026.psv", "GHCNh_GMI0000EDDI_2027.psv"})


if __name__ == "__main__":
    unittest.main()
