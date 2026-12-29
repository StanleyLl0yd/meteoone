"""Read-only readiness and scoring for prevalidated public reconstructions."""
from collections import Counter
from datetime import datetime, timezone

from .replay import DAY, HOUR, Issue, Truth, replay
from .report import report


def midnight(month, day):
    return int(datetime(2027, month, day, tzinfo=timezone.utc).timestamp())


START = midnight(2, 1)
VALIDATION = midnight(3, 1)
TEST = midnight(4, 1)
END = midnight(5, 27)
CUTOFF = END + 14 * DAY
SITE = ("berlin_public", "GMI0000EDDI")
KIND = "public-reconstruction"


def evaluate(events, as_of):
    """Requires upstream verified inputs. Never collects, deploys or accepts a model."""
    if type(as_of) is not int:
        raise ValueError("UTC cutoff must use integer seconds")
    accepted, reasons, slots = [], Counter(), set()
    for e in events:
        if e.kind != KIND or (e.site, e.station) != SITE:
            raise ValueError("unapproved trial origin")
        if isinstance(e, Issue):
            if (e.zone != "Europe/Berlin" or not START <= e.run < END
                    or e.run % DAY or not 9*HOUR <= e.at-e.run < 10*HOUR
                    or e.valid % HOUR or not 12*HOUR <= e.valid-e.run <= 23*HOUR
                    or e.release != str(e.run) or e.at >= min(as_of, CUTOFF)):
                reasons["off_plan_issue"] += 1
                continue
            if not e.paths or any(type(p.run) is not int or p.run != e.run for p in e.paths):
                reasons["off_plan_origin"] += 1
                continue
            if e.phase == "final" and e.run >= TEST:
                slots.add((e.run, e.valid))
        elif isinstance(e, Truth):
            if (not START <= e.valid < END or e.available is None
                    or e.available >= min(as_of, CUTOFF)):
                reasons["unavailable_truth"] += 1
                continue
        else:
            raise ValueError("unexpected record")
        accepted.append(e)
    expected = (END-TEST)//DAY * 12
    result = dict(status="not_mature", expected=expected, captured=len(slots),
                  missing=expected-len(slots), excluded=reasons)
    if as_of < CUTOFF:
        return result
    # Select only using information available before test start.
    validation = report(replay([e for e in accepted if
                                (e.at if isinstance(e, Issue) else e.available) < TEST], KIND),
                        VALIDATION, TEST)["groups"].get("final")
    scores = report(replay(accepted, KIND), TEST, CUTOFF)
    final = scores["groups"].get("final")
    if not validation or not validation["common"]["B"] or not final or not final["common"]["F"]:
        return dict(result, status="insufficient", scores=scores)
    best = min(("B", "L"), key=lambda m: validation["common"][m]["mae"])
    return dict(result, status="descriptive", simple=best, scores=scores,
                common_coverage=final["common"]["F"]["pairs"]/expected)
