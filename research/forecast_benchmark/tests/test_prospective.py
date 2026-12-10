from datetime import datetime, timedelta, timezone
import tempfile
import json
import unittest
from pathlib import Path

from research.forecast_benchmark.prospective import (
    Capture, Point, Truth, VARIANTS, HOUR, TRUTH_COLUMNS, nearest, score,
    exact_amount, sum_complete_hours, read_truth, read_capture, utc,
    parse_capture, GRIDS, digest, truth_windows, TRUTH_ROOT, COVERAGE_COLUMNS, verify_truth_bundle,
)

ISSUE = datetime(2026, 12, 10, 9, tzinfo=timezone.utc)
FREEZE = ISSUE + timedelta(minutes=15)
T = ISSUE + HOUR


def capture(missing_family=False):
    variants = {name: {T: Point(T, 10 + i, 1000, (0, 0), 0.1, ISSUE)}
                for i,name in enumerate(VARIANTS)}
    if missing_family:
        variants["DWD_ICON"] = {}
    return Capture("berlin_public", "GMI0000EDDI", ISSUE, FREEZE, variants, ())


class ProspectiveTest(unittest.TestCase):
    def test_paired_errors_use_identical_truth_and_missing_family_is_not_zero(self):
        truth = Truth({T: Point(T, 12, 1000, (0, 0))})
        cell = next(c for c in score(capture(),truth)["cells"] if c["parameter"] == "temperature_c")
        self.assertEqual(cell["possible"], 1)
        self.assertEqual(cell["common_paired_count"], 1)
        self.assertEqual(cell["metrics"]["delivered"]["mae"], 2)
        self.assertEqual(cell["metrics"]["ECMWF_IFS"]["mae"], 0)
        missing = next(c for c in score(capture(True),truth)["cells"] if c["parameter"] == "temperature_c")
        self.assertEqual(missing["matched_available"]["delivered"], 1)
        self.assertEqual(missing["matched_available"]["DWD_ICON"], 0)
        self.assertEqual(missing["common_paired_count"], 0)
        self.assertIsNone(missing["metrics"]["delivered"])

    def test_matching_excludes_past_and_selects_nearest_usable_earlier_tie(self):
        early, late = T-timedelta(minutes=10), T+timedelta(minutes=10)
        truth = Truth({FREEZE: Point(FREEZE,99), T: Point(T,None,1001),
                       early: Point(early,7), late: Point(late,8)})
        self.assertEqual(nearest(truth,T,"temperature_c",FREEZE)[1:], (early,7))
        self.assertEqual(nearest(truth,T,"pressure_hpa",FREEZE)[1:], (T,1001))
        self.assertIsNone(nearest(truth,FREEZE,"temperature_c",FREEZE))

    def test_full_hour_sums_and_exact_intervals_never_invent_truth(self):
        start = ISSUE + HOUR
        points = {start+i*HOUR: Point(start+i*HOUR, precipitation=0.1*i,
                                      interval_start=start+(i-1)*HOUR) for i in range(1,4)}
        end = start+3*HOUR
        self.assertAlmostEqual(sum_complete_hours(points,start,end),0.6)
        self.assertIsNone(exact_amount(points,start,end))
        self.assertIsNone(sum_complete_hours(points,start+timedelta(minutes=15),end))
        del points[start+2*HOUR]
        self.assertIsNone(sum_complete_hours(points,start,end))
        points[end] = Point(end,precipitation=0.7,interval_start=start)
        self.assertEqual(exact_amount(points,start,end),0.7)
        self.assertIsNone(sum_complete_hours(points,start,end))

    def test_research_precipitation_is_separate_and_preissue_interval_excluded(self):
        start = ISSUE+HOUR
        times = [start+i*HOUR for i in range(1,4)]
        variants = {name:{t:Point(t,precipitation=1,interval_start=t-HOUR) for t in times}
                    for name in VARIANTS}
        c = Capture("berlin_public","GMI0000EDDI",ISSUE,FREEZE,variants,())
        truth = Truth(precipitation={(start,times[-1]):2, (ISSUE,times[1]):3})
        cells = score(c,truth)["cells"]
        exact = next(x for x in cells if x["method"] == "exact_interval" and x["duration_minutes"] == 180)
        aggregate = next(x for x in cells if x["method"] == "complete_hour_sum_research_only"
                         and x["duration_minutes"] == 180)
        self.assertEqual(exact["observed"],1)
        self.assertEqual(exact["common_paired_count"],0)
        self.assertEqual(aggregate["common_paired_count"],1)
        self.assertEqual(aggregate["metrics"]["delivered"]["mae"],1)

    def test_truth_rejects_wrong_station_duplicates_and_nonfinite(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root)/"truth.tsv"
            header = "\t".join(TRUTH_COLUMNS)+"\n"
            valid = ["berlin_public","GMI0000EDDI","surface","",T.isoformat(),"10","","","",""]
            for rows in ([valid,valid], [valid[:1]+["WRONG"]+valid[2:]],
                         [valid[:5]+["nan"]+valid[6:]]):
                path.write_text(header+"\n".join("\t".join(r) for r in rows)+"\n")
                with self.assertRaises(ValueError):
                    read_truth(path,[capture()])
            path.write_text(header+"\t".join(valid)+"\n")
            truth,_ = read_truth(path,[capture()])
            self.assertEqual(truth["berlin_public"].surface[T].temperature,10)

    def test_capture_excludes_times_before_independent_artifact_freeze(self):
        rows = [{"valid_at": (ISSUE+i*HOUR).isoformat(),
                 "temperature_c": 10, "pressure_hpa": 1000, "wind_speed_mps": 0,
                 "wind_direction_degrees": None, "precipitation_mm": None,
                 "precipitation_start": None, "precipitation_end": None} for i in range(72)]
        records = [{"id": name, "latitude": lat, "longitude": lon, "time_zone": zone,
                    "station_id": station, "issue_completed_at": ISSUE.isoformat(),
                    "generated_at": ISSUE.isoformat(), "failed_sources": [],
                    "variants": {variant: rows for variant in VARIANTS}}
                   for name,(lat,lon,zone,station) in GRIDS.items()]
        data = {"schema":1,"capture_kind":"prospective_public_grid_pilot","records":records}
        result = parse_capture(data,FREEZE)
        self.assertEqual(len(result[0].eligible),71)
        self.assertEqual(result[0].eligible[0],T)
        records[0]["station_id"] = "OTHER"
        with self.assertRaises(ValueError):
            parse_capture(data,FREEZE)

    def test_raw_bundle_hash_and_publication_maturity(self):
        c = capture()
        truth = {c.grid: Truth({T: Point(T,10)})}
        with tempfile.TemporaryDirectory() as root:
            directory = Path(root)
            grid,station,lower,upper = truth_windows([c])[0]
            plan = f"{grid}\\t{station}\\t{lower.isoformat()}\\t{upper.isoformat()}\\n".encode()
            (directory/"windows.tsv").write_bytes(plan)
            filename = f"GHCNh_{station}_2026.psv"
            files = {"ghcnh-station-list.txt": TRUTH_ROOT+"/doc/ghcnh-station-list.txt",
                     filename: f"{TRUTH_ROOT}/access/by-year/2026/psv/{filename}"}
            metadata = {}
            for name,url in files.items():
                raw = b"synthetic test input"
                (directory/name).write_bytes(raw)
                metadata[name] = {"url":url,"bytes":len(raw),"sha256":digest(raw)}
            (directory/"source-manifest.json").write_text(json.dumps({
                "capture_sha256":"a"*64,"windows_sha256":digest(plan),"files":metadata,
                "collected_at":upper.isoformat()}))
            def coverage(latest):
                row = [grid,station,"5.0",latest.isoformat(),"1","1","0"]
                (directory/"coverage.tsv").write_text("\\t".join(COVERAGE_COLUMNS)+"\\n"+
                                                       "\\t".join(row)+"\\n")
            coverage(T)
            with self.assertRaisesRegex(ValueError,"not yet progressed"):
                verify_truth_bundle(directory,[c],"a"*64,truth)
            coverage(upper)
            self.assertEqual(verify_truth_bundle(directory,[c],"a"*64,truth)["source_payloads"],metadata)
            (directory/filename).write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError,"hash mismatch"):
                verify_truth_bundle(directory,[c],"a"*64,truth)

    def test_capture_checkpoint_digest_and_explicit_utc_required(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root)/"capture.json"
            path.write_bytes(b"{}")
            with self.assertRaises(ValueError):
                read_capture(path,path,"0"*64,"a"*40,FREEZE)
        with self.assertRaises(ValueError):
            utc("2026-12-10T09:00:00")


if __name__ == "__main__":
    unittest.main()
