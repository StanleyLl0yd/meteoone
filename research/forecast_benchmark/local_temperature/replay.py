"""Chronological research replay. Times are integer UTC seconds."""
from dataclasses import asdict, dataclass
from hashlib import sha256
import json
from math import isfinite, tanh
from random import Random
from statistics import median
from zoneinfo import ZoneInfo

HOUR = 3600
DAY = HOUR * 24
VERSION = "temp-v1"
FAMILIES = ("GFS", "IFS", "ICON")
OFFICIAL = dict(zip(FAMILIES, ("NOAA_NOMADS", "ECMWF_OPEN_DATA", "DWD_OPEN_DATA")))
_SEED = Random(2317)
_HIDDEN = tuple(tuple(_SEED.uniform(-1, 1) for _ in range(4)) for _ in range(8))


@dataclass(frozen=True)
class Path:
    family: str
    provider: str
    run: int | None
    received: int
    value: float


@dataclass(frozen=True)
class Issue:
    site: str
    station: str
    release: str
    phase: str
    at: int
    valid: int
    run: int
    forecast: float
    paths: tuple[Path, ...]
    decision: str
    algorithm: str
    weights: str
    kind: str = "synthetic"
    sequence: int = 0
    zone: str = "UTC"


@dataclass(frozen=True)
class Truth:
    site: str
    station: str
    valid: int
    available: int | None
    value: float
    qc: bool = True
    revision: int = 0
    parameter: str = "temperature_C"
    kind: str = "synthetic"


def bucket(seconds):
    if not 0 <= seconds <= 72 * HOUR:
        raise ValueError("outside verification horizon")
    return next(h for h in (6, 24, 48, 72) if seconds <= h * HOUR)


def digest(data):
    raw = json.dumps(data, sort_keys=True, allow_nan=False, separators=(",", ":"))
    return sha256(raw.encode()).hexdigest()


def baseline(issue):
    """E for known families only. F always comes from the immutable input."""
    values, origins, runs = {}, {}, {}
    if (not all((issue.site, issue.station, issue.release, issue.algorithm, issue.weights))
            or type(issue.sequence) is not int or issue.sequence < 0
            or issue.phase not in ("preliminary", "final") or not issue.paths
            or not all(type(t) is int for t in (issue.at, issue.valid, issue.run))
            or not issue.run <= issue.at < issue.valid or not isfinite(issue.forecast)):
        raise ValueError("invalid publication")
    ZoneInfo(issue.zone)
    bucket(issue.valid - issue.run)
    for p in issue.paths:
        if (p.family not in OFFICIAL or p.provider not in (OFFICIAL[p.family], "OPEN_METEO")
                or type(p.received) is not int or not isfinite(p.value) or p.received > issue.at
                or (p.run is not None and (type(p.run) is not int or p.run > p.received))
                or (p.run is None and p.provider != "OPEN_METEO")):
            raise ValueError("invalid source")
        key = (p.family, p.provider)
        if key in origins:
            if origins[key] != p:
                raise ValueError("conflicting source")
            continue
        origins[key] = p
        values.setdefault(p.family, []).append(p.value)
        if p.run is not None:
            bucket(issue.valid - p.run)
            if runs.setdefault(p.family, p.run) != p.run:
                raise ValueError("conflicting run")
    families = {k: median(v) for k, v in values.items()}
    total = 0.0
    for v in families.values():
        total += v
    equal = total / len(families)
    if not isfinite(equal) or (issue.decision == "equal" and issue.forecast != equal):
        raise ValueError("inconsistent baseline")
    return dict(F=issue.forecast, E=equal, **families), (
        set(runs) == set(values) and set(runs.values()) == {issue.run}
    )


def features(issue, values):
    temps = [values[k] for k in FAMILIES if k in values]
    return (1., tanh(issue.forecast / 20), tanh((max(temps) - min(temps)) / 5),
            (issue.valid - issue.run) / (72 * HOUR))


def hidden(x):
    return (1., *(tanh(sum(a*b for a, b in zip(x, row))) for row in _HIDDEN))


def learn(weights, x, residual):
    error = residual - sum(a*b for a, b in zip(weights, x))
    return tuple(w + .04 * (error * v - .05 * w) for w, v in zip(weights, x))


def clip(x):
    return max(-2., min(2., x))


def fit(rows):
    linear, network = (0.,)*4, (0.,)*9
    for _, _, x, y in rows:
        linear = learn(linear, x, y)
        network = learn(network, hidden(x), y)
    return sum(r[-1] for r in rows) / (len(rows) + 32), linear, network


def gate(rows):
    runs = sorted({r[1] for r in rows})
    if len(rows) < 120 or len(runs) < 14:
        return "cold"
    split = runs[len(runs)//2]
    halves = [[r[-1] for r in rows if (r[1] < split) == before] for before in (True, False)]
    if min(map(len, halves)) < 40 or sum(halves[0]) * sum(halves[1]) <= 0:
        return "unstable"
    return "applied"


def target(e):
    return e.kind, e.site, e.station, e.valid


def publication(e):
    return target(e) + (e.release, e.phase, e.sequence)


def replay(events, kind="synthetic", cancelled=lambda: False):
    """Deterministic rebuild from immutable events. First admissible truth wins."""
    if kind not in ("synthetic", "public-reconstruction"):
        raise ValueError("unapproved dataset")
    predictions, truths, pending, history, exclusions = {}, {}, {}, {}, {}

    def reject(why):
        exclusions[why] = exclusions.get(why, 0) + 1

    def order(e):
        if isinstance(e, Issue):
            return e.at, 0, publication(e)
        return e.available if e.available is not None else -1, 1, target(e)

    def profile(e):
        return e.site, e.station, e.zone, e.algorithm, e.weights, bucket(e.valid-e.run)

    seen_release = set()
    for event in sorted(events, key=order):
        if cancelled():
            raise InterruptedError
        if event.kind != kind:
            raise ValueError("mixed dataset")
        key = target(event)
        if isinstance(event, Truth):
            if (type(event.available) is not int or type(event.valid) is not int
                    or event.available < event.valid or event.qc is not True
                    or event.revision != 0 or event.parameter != "temperature_C"
                    or not isfinite(event.value)):
                reject("invalid_truth")
                continue
            if key in truths:
                if event.value != truths[key].value:
                    raise ValueError("unversioned truth conflict")
                reject("duplicate_truth")
                continue
            truths[key] = event
            # One training update per target, even with multiple horizons or releases.
            if key in pending:
                e, x = pending.pop(key)
                rows = history.setdefault(profile(e), [])
                rows.append((event.valid, e.run, x, clip(event.value - e.forecast)))
            continue
        e = event
        identity = publication(e)
        if identity in predictions:
            if predictions[identity]["issue"] != e:
                raise ValueError("mutable publication")
            reject("duplicate_issue")
            continue
        values, aligned = baseline(e)
        # Freeze every revision. Only the first issue per phase enters a comparison.
        first = identity[:-1] not in seen_release
        seen_release.add(identity[:-1])
        x = features(e, values)
        # Truth with equal availability time sorts after all publications.
        rows = [r for r in history.get(profile(e), []) if e.at - 30*DAY <= r[0] < e.at]
        reason = "base_guard"
        if e.decision == "measured" and aligned and all(k in values for k in FAMILIES):
            reason = gate(rows)
            if first and e.phase == "final":
                pending.setdefault(key, (e, x))
        values.update(B=e.forecast, L=e.forecast, N=e.forecast)
        if reason == "applied":
            b, linear, network = fit(rows)
            values.update(B=e.forecast + clip(b),
                          L=e.forecast + clip(sum(w*v for w, v in zip(linear, x))),
                          N=e.forecast + clip(sum(w*v for w, v in zip(network, hidden(x)))))
        predictions[identity] = dict(issue=e, values=values, reason=reason, primary=first,
                                     version=VERSION, state=digest([VERSION, profile(e), rows]))
    return predictions, truths, exclusions


def checkpoint(events):
    records = [(type(e).__name__, asdict(e)) for e in events]
    return json.dumps([VERSION, records, digest([VERSION, records])])


def resume(blob, more, **kwargs):
    version, records, checksum = json.loads(blob)
    if version != VERSION or checksum != digest([version, records]):
        raise ValueError("invalid research journal")
    events = []
    for name, row in records:
        if name == "Issue":
            row["paths"] = tuple(Path(**p) for p in row["paths"])
        events.append({"Issue": Issue, "Truth": Truth}[name](**row))
    more = list(more)
    if events and more:
        def clock(e):
            return e.at if isinstance(e, Issue) else e.available
        new = [clock(e) for e in more if clock(e) is not None]
        old = [clock(e) for e in events if clock(e) is not None]
        if new and old and min(new) <= max(old):
            raise ValueError("late insertion into sealed journal")
    return replay(events + more, **kwargs)
