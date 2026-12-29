from dataclasses import replace
import unittest

from research.forecast_benchmark.local_temperature.replay import (
    DAY, HOUR, Path, Truth, baseline, bucket, checkpoint, clip, gate, publication,
    replay, resume,
)
from research.forecast_benchmark.local_temperature.report import START, report, synthetic


class TemperatureReplayTest(unittest.TestCase):
    def setUp(self):
        self.preview, self.issue = list(synthetic(1))[:2]
        self.truth = Truth("grid-A", "station-A", self.issue.valid, self.issue.valid+60, 1.)

    def test_kotlin_golden_direct_and_fallback(self):
        t = self.issue.run
        paths = (Path("GFS", "NOAA_NOMADS", t, t, 8.),
                 Path("GFS", "OPEN_METEO", None, t, 12.),
                 Path("ICON", "DWD_OPEN_DATA", t, t, 20.))
        # ForecastFusionEngineTest and ForecastWeightedFusionTest, same source tuples.
        equal = replace(self.issue, paths=paths, decision="equal", forecast=15.)
        weighted = replace(equal, decision="measured", forecast=12.8)
        self.assertEqual(15., baseline(equal)[0]["E"])
        values = baseline(weighted)[0]
        self.assertEqual(dict(GFS=10., ICON=20., E=15., F=12.8), values)
        self.assertEqual((8*1.5+20)/2.5, values["F"])
        self.assertEqual(baseline(equal), baseline(replace(equal, paths=paths+paths)))
        for p in (replace(paths[0], value=10.), replace(paths[1], run=t-1)):
            with self.assertRaises(ValueError):
                baseline(replace(equal, paths=(paths[0], p)))

    def test_boundaries_and_input_guards(self):
        for edge, next_bucket in ((6, 24), (24, 48), (48, 72)):
            self.assertEqual(edge, bucket(edge * HOUR))
            self.assertEqual(next_bucket, bucket(edge * HOUR + 1))
        self.assertEqual(6, bucket(0))
        self.assertEqual(72, bucket(72*HOUR))
        for delta in (-1, 72*HOUR+1):
            with self.assertRaises(ValueError):
                bucket(delta)
        for e in (replace(self.issue, forecast=float("nan")),
                  replace(self.issue, at=self.issue.valid),
                  replace(self.issue, paths=(replace(self.issue.paths[0], received=self.issue.at+1),)),
                  replace(self.preview, forecast=0.)):
            with self.assertRaises(ValueError):
                replay([e])

    def test_missing_and_rejected_truth(self):
        for change in (dict(station="B"), dict(qc=False), dict(revision=1),
                       dict(available=None), dict(value=float("inf")), dict(available=START),
                       dict(parameter="precipitation_mm"), dict(valid=self.truth.valid-1)):
            result = replay([self.issue, replace(self.truth, **change)])
            group = report(result, START, START+DAY)["groups"]["final"]
            self.assertEqual(1, group["unmatched"])
        self.assertEqual({}, report(replay([self.truth]), START, START+DAY)["groups"])

    def test_sign_late_truth_and_future_invariance(self):
        events = []
        # Exactly 120 independent targets over 20 runs.
        for n in range(21):
            run = START + n * 6*HOUR
            for lead in range(1, 7):
                issue = replace(self.issue, forecast=3., release=str(n), run=run,
                                at=run+120, valid=run+lead*HOUR,
                                paths=tuple(replace(p, run=run, received=run) for p in self.issue.paths))
                events.extend([issue, replace(self.truth, valid=issue.valid, available=issue.valid+1)])
        past, future = events[:240], events[240:]
        before = replay(past)[0]
        after = replay(past+future)[0]
        for k, row in before.items():
            self.assertEqual(row, after[k])
            self.assertEqual(3., row["values"]["B"])
        k = publication(future[0])
        self.assertAlmostEqual(3.-240/152, after[k]["values"]["B"])
        for name in ("B", "L", "N"):
            self.assertLess(after[k]["values"][name], 3.)
        for offset in (0, 1):
            late = replace(past[-1], available=future[0].at+offset)
            self.assertEqual("cold", replay(past[:-1]+[late]+future)[0][k]["reason"])
        changed = [replace(future[1], value=-100.), replace(future[2], forecast=77.)]
        self.assertEqual(after[k], replay(past+[future[0]]+changed)[0][k])
        for overrides in (dict(station="B"), dict(site="other"), dict(valid=future[0].valid+7*HOUR),
                          dict(decision="equal", forecast=baseline(future[0])[0]["E"]),
                          dict(paths=future[0].paths[:-1]), dict(algorithm="changed")):
            new = replace(future[0], **overrides)
            row = replay(past+[new])[0][publication(new)]
            self.assertEqual(new.forecast, row["values"]["N"])

    def test_revisions_duplicates_and_recovery(self):
        events = [self.preview, self.issue, self.truth]
        original = replay(events)
        self.assertEqual(2, len(original[0]))
        self.assertEqual(original[:2], replay(events*2)[:2])
        self.assertEqual(original, resume(checkpoint(events[:2]), events[2:]))
        self.assertEqual(original, replay(reversed(events)))
        with self.assertRaises(InterruptedError):
            replay(events, cancelled=lambda: True)
        with self.assertRaises(ValueError):
            resume(checkpoint(events).replace("station-A", "station-B"), [])
        with self.assertRaises(ValueError):
            resume(checkpoint(events), [self.preview])
        with self.assertRaises(ValueError):
            replay(events+[replace(self.issue, forecast=99.)])
        with self.assertRaises(ValueError):
            replay(events+[replace(self.truth, value=2.)])

    def test_instability_and_extremes(self):
        rows = [(i, i, (), 1. if i < 60 else -1.) for i in range(120)]
        self.assertEqual("unstable", gate(rows))
        self.assertEqual(2., clip(1e9))
        self.assertEqual(-2., clip(-1e9))

    def test_refinements_are_frozen_but_not_replicates(self):
        later = replace(self.issue, sequence=2, at=self.issue.at+1, forecast=4.)
        result = replay([later, self.issue, self.truth])
        self.assertEqual(2, len(result[0]))
        final = report(result, START, START+DAY)["groups"]["final"]
        self.assertEqual(1, final["issued"])
        self.assertEqual(abs(self.issue.forecast-1), final["all_pairs"]["F"]["mae"])

    def test_delayed_truth_cannot_enter_earlier_score(self):
        delayed = replace(self.truth, available=START+DAY)
        result = replay([self.issue, delayed])
        early = report(result, START, START+DAY)["groups"]["final"]
        self.assertIsNone(early["all_pairs"]["F"])
        self.assertEqual(1, report(result, START, START+2*DAY)["groups"]["final"]["delayed_over_hour"])

    def test_no_training_from_ineligible_or_duplicate_targets(self):
        events = []
        for n in range(120):
            run = START+n*HOUR
            issue = replace(self.issue, release=str(n), run=run, valid=run+HOUR,
                            at=run+120, forecast=3.,
                            paths=tuple(replace(p, run=run, received=run) for p in self.issue.paths))
            events += [issue, replace(issue, release="other"+str(n)),
                       replace(self.truth, valid=issue.valid, available=issue.valid+1)]
        rows = replay(events)[0]
        self.assertTrue(all(r["reason"] == "cold" for r in rows.values()))

    def test_trial_does_not_score_before_maturity_or_mix_data(self):
        from research.forecast_benchmark.local_temperature.trial import (
            CUTOFF, KIND, SITE, TEST, VALIDATION, evaluate,
        )
        with self.assertRaises(ValueError):
            evaluate([self.issue], CUTOFF)
        self.assertEqual("insufficient", evaluate([], CUTOFF)["status"])
        events = []
        for run in (VALIDATION, TEST):
            issued = replace(self.issue, kind=KIND, site=SITE[0], station=SITE[1],
                             zone="Europe/Berlin", release=str(run), run=run,
                             at=run+9*HOUR, valid=run+12*HOUR,
                             paths=tuple(replace(p, run=run, received=run) for p in self.issue.paths))
            events += [issued, Truth(*SITE, issued.valid, issued.valid+1, 0., kind=KIND)]
        self.assertNotIn("scores", evaluate(events, CUTOFF-1))
        summary = evaluate(events, CUTOFF)
        self.assertEqual("descriptive", summary["status"])
        self.assertEqual(671, summary["missing"])
        self.assertEqual(1/672, summary["common_coverage"])
        for invalid in (float("nan"), True, None):
            with self.assertRaises(ValueError):
                evaluate(events, invalid)
        for actual in (TEST - 6*HOUR, None):
            wrong = replace(issued, paths=tuple(replace(p, run=actual) for p in issued.paths))
            result = evaluate(events[:2]+[wrong, events[-1]], CUTOFF)
            self.assertEqual(0, result["captured"])
            self.assertEqual(1, result["excluded"]["off_plan_origin"])
            self.assertEqual("insufficient", result["status"])
