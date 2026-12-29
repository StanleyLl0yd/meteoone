"""Offline demonstration. Synthetic results are never evidence of weather skill."""
import argparse
from collections import Counter, defaultdict
from datetime import datetime
from zoneinfo import ZoneInfo
import json
from math import sin, sqrt
from random import Random
from time import process_time

from .replay import (DAY, FAMILIES, HOUR, OFFICIAL, VERSION, Issue, Path, Truth,
                     bucket, checkpoint, replay, target)

START = 1704067200
MODELS = ("F", "E", *FAMILIES, "B", "L", "N")


def synthetic(days=42, reverse=False):
    rng = Random(2317)
    for n in range(days * 4):
        run = START + n * 6 * HOUR
        for lead in (1, 3, 5, 6):
            valid = run + lead*HOUR
            f = 5 + 6*sin(n/17) + lead/3
            # Explicit mock weighted output, not a reconstruction of learned weights.
            paths = tuple(Path(k, OFFICIAL[k], run, run+60, f+d)
                          for k, d in zip(FAMILIES, (-1., .5, 1.)))
            for phase, offset in (("preliminary", 90), ("final", 120)):
                partial = phase == "preliminary"
                yield Issue("grid-A", "station-A", str(n), phase, run+offset, valid, run,
                            (paths[0].value + paths[1].value) / 2 if partial else f, paths[:2] if partial else paths,
                            "equal" if partial else "measured", "mock-1", "mock-1")
            if n % 17:
                value = f - .65 + .04*f + rng.uniform(-.6, .6)
                if reverse and valid >= START+21*DAY:
                    value = 2*f - value
                yield Truth("grid-A", "station-A", valid, valid+HOUR, value)


def interval(blocks):
    if len(blocks) < 8:
        return None
    rng = Random(2317)
    estimates = []
    for _ in range(1000):
        sample = rng.choices(blocks, k=len(blocks))
        estimates.append(sum(v for v, _ in sample)/sum(n for _, n in sample))
    return sorted(estimates)[24], sorted(estimates)[974]


def compare(rows, model, reference="F"):
    errors, changes, blocks = [], [], defaultdict(list)
    runs, days, stations = set(), set(), set()
    for row, obs in rows:
        issue, values = row["issue"], row["values"]
        if model not in values or reference not in values:
            continue
        error = values[model] - obs.value
        delta = abs(error) - abs(values[reference] - obs.value)
        errors.append(error)
        changes.append(delta)
        # Resample whole 48-hour periods synchronously across locations.
        blocks[issue.run // (2*DAY)].append(delta)
        runs.add((issue.site, issue.run))
        days.add(issue.valid // DAY)
        stations.add((issue.site, issue.station))
    n = len(errors)
    if not n:
        return None
    return dict(pairs=n, runs=len(runs), days=len(days), stations=len(stations),
                blocks=len(blocks), mae=sum(map(abs, errors))/n,
                rmse=sqrt(sum(e*e for e in errors)/n), bias=sum(errors)/n,
                delta=sum(changes)/n, worse=sum(d > 0 for d in changes)/n,
                interval=interval([(sum(v), len(v)) for v in blocks.values()]))


def report(result, start, end):
    predictions, truths, rejected = result
    groups = defaultdict(list)
    for row in predictions.values():
        e = row["issue"]
        if not row["primary"] or not start <= e.at < e.valid < end:
            continue
        obs = truths.get(target(e))
        if obs and obs.available >= end:
            obs = None
        families = tuple(k for k in FAMILIES if k in row["values"])
        month = datetime.fromtimestamp(e.valid, ZoneInfo(e.zone)).month
        season = ("DJF", "MAM", "JJA", "SON")[(month % 12)//3]
        for group in (e.phase, str((e.phase, e.site, season, bucket(e.valid-e.run), families))):
            groups[group].append((row, obs))
    output = {}
    for key, items in groups.items():
        matched = [(r, t) for r, t in items if t]
        complete = [(r, t) for r, t in matched if all(k in r["values"] for k in FAMILIES)]
        applied = [(r, t) for r, t in matched if r["reason"] == "applied"]
        paths = [tuple(sorted((p.family, p.provider) for p in r["issue"].paths))
                 for r, _ in items]
        changes = sum(a != b for a, b in zip(paths, paths[1:]))
        output[key] = dict(
            path_changes=changes, releases=len({r["issue"].release for r, _ in items}),
            withheld=sum(r["reason"] != "applied" for r, _ in items)/len(items),
            issued=len(items), unmatched=len(items)-len(matched),
            delayed_over_hour=sum(t.available-t.valid > HOUR for _, t in matched),
            decisions=Counter(r["reason"] for r, _ in items),
            all_pairs={m: compare(matched, m) for m in MODELS},
            common={m: compare(complete, m) for m in MODELS},
            applied={m: compare(applied, m) for m in MODELS},
            contrasts={m: {ref: compare(matched, m, ref) for ref in MODELS if ref != m}
                       for m in ("B", "L", "N")})
    return dict(version=VERSION, dataset_exclusions=rejected, groups=output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reverse", action="store_true", help="reverse residuals at the test boundary")
    args = parser.parse_args()
    events = list(synthetic(reverse=args.reverse))
    begin = process_time()
    result = replay(events)
    elapsed = process_time() - begin
    validation = report(result, START+11*DAY, START+21*DAY)["groups"]["final"]
    best = min(("B", "L"), key=lambda m: validation["common"][m]["mae"])
    print(json.dumps(dict(dataset="synthetic", reverse=args.reverse, replay_cpu_seconds=elapsed,
                          validation_simple=best, validation=validation["common"],
                          journal_bytes=len(checkpoint(events).encode()),
                          **report(result, START+21*DAY, START+42*DAY)), sort_keys=True))


if __name__ == "__main__":
    main()
