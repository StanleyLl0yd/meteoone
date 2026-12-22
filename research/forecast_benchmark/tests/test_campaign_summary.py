import copy
import unittest

from research.forecast_benchmark.campaign import GRIDS
from research.forecast_benchmark.campaign_summary import summarize
from research.forecast_benchmark.prospective import VARIANTS
from research.forecast_benchmark.tests import test_campaign as fixtures


class CampaignSummaryTest(unittest.TestCase):
    def setUp(self):
        helper = fixtures.CampaignTest()
        helper.setUp()
        self.addCleanup(helper.doCleanups)
        self.plan = helper.plan
        self.slots = [{"slot_date": day.isoformat(), "outcome": "no_capture", "reason": "missed"}
                      for day in self.plan.slots]

    def evaluated(self, index, count, delivered_error):
        day = self.slots[index]["slot_date"]
        cell = {
            "parameter": "temperature_c", "lead_bucket": "0-6h", "method": "instant",
            "duration_minutes": 0, "possible": count, "observed": count,
            "common_paired_count": count, "prediction_available": dict.fromkeys(VARIANTS, count),
            "matched_available": dict.fromkeys(VARIANTS, count),
            "metrics": {name: {"count": count, "mae": delivered_error if name == "delivered" else 2.0}
                        for name in VARIANTS},
        }
        grids = []
        for i, grid in enumerate(GRIDS):
            final = {"grid": grid, "cells": [cell]} if i == 0 else None
            grids.append({"grid": grid, "outcome": "UPDATED" if final else "UNAVAILABLE",
                          "final": final, "final_publication_present": bool(final), "truth_status": "MATURE" if final else "NO_PUBLICATION",
                          "observed_preliminary_count": 1, "preliminary_revisions": [{"ignored": True}]})
        self.slots[index] = {"slot_date": day, "outcome": "evaluated", "evaluation": {
            "schema": 1, "kind": "m6_public_grid_slot_evaluation", "slot_date": day,
            "plan_sha256": self.plan.plan_sha256, "production_sha": self.plan.production_sha,
            "artifact_id": index + 1, "capture_sha256": "a" * 64, "grids": grids,
        }}

    def test_equal_daily_blocks_not_hourly_pooling(self):
        self.evaluated(0, 1, 1.0)
        self.evaluated(1, 6, 5.0)
        result = summarize(self.plan, self.slots)
        cell = next(c for c in result["cells"] if c["region"] == "all_grids")
        self.assertEqual(cell["paired_issue_days"], 2)
        self.assertEqual(cell["paired_grid_issues"], 2)
        self.assertEqual(cell["common_paired"], 7)
        self.assertEqual(cell["delivered_minus_baseline"]["equal"]["mean_daily_delta"], 1.0)
        self.assertEqual(cell["delivered_minus_baseline"]["equal"]["min_daily_delta"], -1.0)
        self.assertEqual(len(result["slots"]), 6)

    def test_rejects_duplicate_artifact_and_slot(self):
        self.evaluated(0, 1, 1.0)
        self.evaluated(1, 1, 1.0)
        self.slots[1]["evaluation"]["artifact_id"] = 1
        with self.assertRaisesRegex(ValueError, "artifact"):
            summarize(self.plan, self.slots)
        with self.assertRaisesRegex(ValueError, "slots"):
            summarize(self.plan, self.slots[:-1])

    def test_rejects_metric_count_mismatch(self):
        self.evaluated(0, 2, 1.0)
        cell = self.slots[0]["evaluation"]["grids"][0]["final"]["cells"][0]
        cell["metrics"]["equal"]["count"] = 1
        with self.assertRaisesRegex(ValueError, "Metric count"):
            summarize(self.plan, self.slots)

    def test_all_missing_has_no_fake_metric(self):
        self.assertEqual(summarize(self.plan, self.slots)["cells"], [])
        missing = copy.deepcopy(self.slots)
        missing[0].pop("reason")
        with self.assertRaisesRegex(ValueError, "explicit reason"):
            summarize(self.plan, missing)
