from __future__ import annotations

import argparse
import csv
import hashlib
import json
import math
import re
from collections import defaultdict
from dataclasses import asdict, dataclass, field
from datetime import datetime, timedelta, timezone
from pathlib import Path
from statistics import fmean

from .metrics import error_summary, lead_bucket, wind_vector_components

GRIDS = {
    "berlin_public": (52.5, 13.4, "Europe/Berlin", "GMI0000EDDI"),
    "reykjavik_public": (64.1, -21.9, "Atlantic/Reykjavik", "ICM00004838"),
}
VARIANTS = ("delivered", "equal", "ECMWF_IFS", "DWD_ICON", "NOAA_GFS")
SURFACE = ("temperature_c", "pressure_hpa", "wind")
HOUR = timedelta(hours=1)
TOLERANCE = timedelta(minutes=30)
DURATIONS = (5, 15, 180, 360, 540, 720, 900, 1080, 1260, 1440)
TRUTH_COLUMNS = ("grid", "station_id", "kind", "start_at", "end_at",
                 "temperature_c", "pressure_hpa", "wind_speed_mps",
                 "wind_direction_degrees", "precipitation_mm")
SOURCE_SHA = "5d561051dac4b456cc88108db4051ad789998bb3"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def utc(value: str) -> datetime:
    stamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
    require(stamp.utcoffset() == timedelta(0), "Expected explicit UTC timestamp")
    return stamp


def digest(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


def read_bounded_file(path: Path, limit: int) -> bytes:
    with path.open("rb") as stream:
        raw = stream.read(limit + 1)
    require(0 < len(raw) <= limit, "Input file is empty or exceeds its bound")
    return raw


def finite(value):
    require(value is None or (type(value) in (float, int) and math.isfinite(value)),
            "Nonfinite or nonnumeric value")
    return value


def vector(speed, direction):
    speed, direction = finite(speed), finite(direction)
    require(speed is None or speed >= 0, "Negative wind speed")
    return wind_vector_components(speed, direction)


@dataclass(frozen=True)
class Point:
    time: datetime
    temperature: float | None = None
    pressure: float | None = None
    wind: tuple[float, float] | None = None
    precipitation: float | None = None
    interval_start: datetime | None = None

    def surface(self, name):
        return {"temperature_c": self.temperature, "pressure_hpa": self.pressure,
                "wind": self.wind}[name]


def point(row) -> Point:
    t = utc(row["valid_at"])
    p = finite(row["precipitation_mm"])
    pressure = finite(row["pressure_hpa"])
    require(p is None or p >= 0, "Negative precipitation")
    require(pressure is None or pressure > 0, "Invalid pressure")
    start, end = row["precipitation_start"], row["precipitation_end"]
    require((start is None) == (end is None), "Incomplete precipitation interval")
    if start is not None:
        start = utc(start)
        require(p is not None and start < utc(end) == t, "Invalid precipitation interval")
    return Point(t, finite(row["temperature_c"]), pressure,
                 vector(row["wind_speed_mps"], row["wind_direction_degrees"]), p, start)


@dataclass(frozen=True)
class Capture:
    grid: str
    station: str
    issued: datetime
    frozen: datetime
    variants: dict[str, dict[datetime, Point]]
    failed_sources: tuple[str, ...]

    @property
    def times(self):
        return tuple(self.variants["delivered"])

    @property
    def eligible(self):
        return tuple(t for t in self.times if t > self.frozen)


def parse_capture(data, frozen):
    require(data["schema"] == 1 and data["capture_kind"] == "prospective_public_grid_pilot",
            "Wrong capture schema")
    require([r["id"] for r in data["records"]] == list(GRIDS), "Unexpected public grids")
    result = []
    for r in data["records"]:
        key = r["id"]
        require((r["latitude"], r["longitude"], r["time_zone"], r["station_id"]) == GRIDS[key],
                "Public station/grid changed")
        issued = utc(r["issue_completed_at"])
        require(utc(r["generated_at"]) <= issued <= frozen, "Invalid issue/freeze order")
        require(set(r["variants"]) == set(VARIANTS), "Unexpected variant set")
        variants = {}
        for name in VARIANTS:
            rows = r["variants"][name]
            if rows is None:
                require(name not in ("delivered", "equal"), "Missing required forecast")
                variants[name] = {}
                continue
            points = [point(row) for row in rows]
            times = [p.time for p in points]
            require(1 <= len(times) <= 72 and times == sorted(set(times)),
                    "Invalid or duplicate forecast timestamps")
            variants[name] = {p.time: p for p in points}
        horizon = tuple(variants["delivered"])
        require(len(horizon) == 72 and all(b-a == HOUR for a,b in zip(horizon,horizon[1:])),
                "Invalid delivered horizon")
        require(tuple(variants["equal"]) == horizon, "Baseline horizon differs")
        require(all(set(v) <= set(horizon) for v in variants.values()), "Forecast outside horizon")
        capture = Capture(key, r["station_id"], issued, frozen, variants,
                          tuple(r["failed_sources"]))
        require(bool(capture.eligible), "No forecast valid times after artifact freeze")
        result.append(capture)
    return result


def read_capture(path, manifest_path, expected_sha, probe_sha, frozen):
    raw = read_bounded_file(path, 2 * 1024 * 1024)
    require(re.fullmatch(r"[a-f0-9]{64}", expected_sha) is not None
            and digest(raw) == expected_sha, "Capture does not match checkpoint digest")
    manifest = json.loads(read_bounded_file(manifest_path, 64 * 1024))
    require(manifest["capture_sha256"] == expected_sha and manifest["capture_bytes"] == len(raw),
            "Capture manifest mismatch")
    require(manifest["production_sha"] == SOURCE_SHA and manifest["probe_sha"] == probe_sha
            and re.fullmatch(r"[a-f0-9]{40}", probe_sha) is not None, "Source identity mismatch")
    require(manifest["evaluation_status"] == "unscored_future_observations_required",
            "Expected original unscored manifest")
    return parse_capture(json.loads(raw), frozen)


def truth_windows(captures):
    return [(c.grid, c.station, c.frozen, c.times[-1] + TOLERANCE + timedelta(seconds=1))
            for c in captures]


@dataclass
class Truth:
    surface: dict[datetime, Point] = field(default_factory=dict)
    precipitation: dict[tuple[datetime, datetime], float] = field(default_factory=dict)


def read_truth(path, captures):
    raw = read_bounded_file(path, 4 * 1024 * 1024)
    reader = csv.DictReader(raw.decode("utf-8").splitlines(), delimiter="\t")
    require(tuple(reader.fieldnames or ()) == TRUTH_COLUMNS, "Wrong normalized truth schema")
    by_grid = {c.grid: Truth() for c in captures}
    windows = {g: (s, a, b) for g,s,a,b in truth_windows(captures)}

    def number(row, field):
        value = row[field]
        return finite(float(value)) if value else None

    for row in reader:
        require(None not in row and all(v is not None for v in row.values()), "Malformed truth row")
        grid = row["grid"]
        require(grid in windows, "Unexpected truth grid")
        station, lower, upper = windows[grid]
        require(row["station_id"] == station, "Truth station changed")
        end = utc(row["end_at"])
        require(lower <= end < upper, "Truth outside declared window")
        truth = by_grid[grid]
        if row["kind"] == "surface":
            require(not row["start_at"] and not row["precipitation_mm"], "Invalid surface row")
            require(end not in truth.surface, "Duplicate normalized surface timestamp")
            pressure = number(row, "pressure_hpa")
            require(pressure is None or pressure > 0, "Invalid observed pressure")
            truth.surface[end] = Point(end, number(row, "temperature_c"), pressure,
                                      vector(number(row, "wind_speed_mps"),
                                             number(row, "wind_direction_degrees")))
        elif row["kind"] == "precipitation":
            require(not any(row[k] for k in ("temperature_c", "pressure_hpa", "wind_speed_mps",
                                            "wind_direction_degrees")), "Invalid precipitation row")
            start = utc(row["start_at"])
            amount = number(row, "precipitation_mm")
            require((end-start).total_seconds() / 60 in DURATIONS and amount is not None and amount >= 0,
                    "Invalid explicit observed accumulation")
            require((start, end) not in truth.precipitation, "Duplicate normalized interval")
            truth.precipitation[start, end] = amount
        else:
            raise ValueError("Unknown observation type")
    return by_grid, digest(raw)


def nearest(truth, valid, name, frozen):
    candidates = [(abs(t-valid), t, p.surface(name)) for t,p in truth.surface.items()
                  if t > frozen and abs(t-valid) <= TOLERANCE and p.surface(name) is not None]
    return min(candidates, default=None, key=lambda x: (x[0], x[1]))


def exact_amount(points, start, end):
    p = points.get(end)
    return p.precipitation if p is not None and p.interval_start == start else None


def sum_complete_hours(points, start, end):
    duration = end - start
    if duration < 2*HOUR or duration > 72*HOUR or duration % HOUR:
        return None
    values = []
    for offset in range(1, duration // HOUR + 1):
        right = start + offset*HOUR
        value = exact_amount(points, right-HOUR, right)
        if value is None:
            return None
        values.append(value)
    return math.fsum(values)


@dataclass
class Cell:
    possible: int = 0
    observed: int = 0
    prediction: dict[str, int] = field(default_factory=lambda: dict.fromkeys(VARIANTS, 0))
    matched: dict[str, int] = field(default_factory=lambda: dict.fromkeys(VARIANTS, 0))
    pairs: list = field(default_factory=list)

    def add(self, observed, predicted):
        self.possible += 1
        self.observed += observed is not None
        for name in VARIANTS:
            self.prediction[name] += predicted[name] is not None
            self.matched[name] += observed is not None and predicted[name] is not None
        if observed is not None and all(predicted[n] is not None for n in VARIANTS):
            self.pairs.append((observed, predicted))

    def result(self, parameter):
        metrics = {}
        for name in VARIANTS:
            obs = [o for o,_ in self.pairs]
            pred = [p[name] for _,p in self.pairs]
            if parameter == "wind":
                metrics[name] = ({"count": len(obs),
                                  "mean_vector_error_mps": fmean(math.hypot(p[0]-o[0], p[1]-o[1])
                                                                 for p,o in zip(pred,obs,strict=True)),
                                  "u_bias_mps": fmean(p[0]-o[0] for p,o in zip(pred,obs,strict=True)),
                                  "v_bias_mps": fmean(p[1]-o[1] for p,o in zip(pred,obs,strict=True))}
                                 if obs else None)
            else:
                summary = error_summary(pred, obs)
                metrics[name] = asdict(summary) if summary is not None else None
        return {"possible": self.possible, "observed": self.observed,
                "prediction_available": self.prediction, "matched_available": self.matched,
                "common_paired_count": len(self.pairs), "metrics": metrics}


def score(capture, truth):
    cells = defaultdict(Cell)
    for t in capture.eligible:
        bucket = lead_bucket((t-capture.issued).total_seconds()/3600)
        if bucket is None:
            continue
        for parameter in SURFACE:
            match = nearest(truth, t, parameter, capture.frozen)
            predictions = {name: p[t].surface(parameter) if t in p else None
                           for name,p in capture.variants.items()}
            cells[parameter,bucket,"instant",0].add(match[2] if match else None, predictions)
        for minutes in DURATIONS:
            start = t - timedelta(minutes=minutes)
            if start < capture.frozen:
                continue
            observed = truth.precipitation.get((start,t))
            predictions = {name: exact_amount(p,start,t) for name,p in capture.variants.items()}
            cells["precipitation_mm",bucket,"exact_interval",minutes].add(observed,predictions)
            if minutes >= 120 and minutes % 60 == 0:
                predictions = {name: sum_complete_hours(p,start,t) for name,p in capture.variants.items()}
                cells["precipitation_mm",bucket,"complete_hour_sum_research_only",minutes].add(observed,predictions)
    return {"grid": capture.grid, "station_id": capture.station, "issue_completed_at": capture.issued.isoformat(),
            "artifact_frozen_at": capture.frozen.isoformat(), "future_valid_times": len(capture.eligible),
            "failed_sources": capture.failed_sources,
            "surface_observations": len(truth.surface), "precipitation_observations": len(truth.precipitation),
            "cells": [{"parameter": p, "lead_bucket": b, "method": m, "duration_minutes": d,
                       **cell.result(p)} for (p,b,m,d),cell in sorted(cells.items())]}


def main():
    parser = argparse.ArgumentParser(description="Score the predeclared public-grid prospective pilot")
    parser.add_argument("--capture", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--capture-sha256", required=True, help="Trusted digest from GitHub checkpoint")
    parser.add_argument("--probe-sha", required=True)
    parser.add_argument("--artifact-id", type=int, required=True)
    parser.add_argument("--artifact-created-at", required=True, help="Verified GitHub artifact UTC timestamp")
    parser.add_argument("--truth", type=Path, required=True, help="Production-normalized public truth TSV")
    parser.add_argument("--truth-sha256", required=True, help="Digest of retained normalized truth")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    require(args.artifact_id > 0, "Invalid artifact identity")
    frozen = utc(args.artifact_created_at)
    captures = read_capture(args.capture,args.manifest,args.capture_sha256,args.probe_sha,frozen)
    require(datetime.now(timezone.utc) >= max(w[3] for w in truth_windows(captures)),
            "Future verification window has not ended")
    truth, truth_sha = read_truth(args.truth,captures)
    require(truth_sha == args.truth_sha256, "Normalized truth digest mismatch")
    output = {"schema": 1, "claim": "two_public_grids_one_issue_pipeline_pilot_only",
              "capture_sha256": args.capture_sha256, "probe_sha": args.probe_sha,
              "production_sha": SOURCE_SHA, "artifact_id": args.artifact_id,
              "truth_sha256": truth_sha, "records": [score(c,truth[c.grid]) for c in captures]}
    with args.out.open("x", encoding="utf-8") as stream:
        json.dump(output,stream,indent=2,sort_keys=True,allow_nan=False)
        stream.write("\n")


if __name__ == "__main__":
    main()
