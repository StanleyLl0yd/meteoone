import unittest
from datetime import timedelta

from research.forecast_benchmark.campaign_maturity import tasks
from research.forecast_benchmark.tests import test_campaign as fixtures
from research.forecast_benchmark.tests import test_campaign_truth as truth_fixtures
from research.forecast_benchmark.campaign_truth import verify_bundle


class MaturityWorkflowTest(unittest.TestCase):
    def test_calendar_has_exactly_two_attempts_one_final_per_slot(self):
        helper = fixtures.CampaignTest()
        helper.setUp()
        self.addCleanup(helper.doCleanups)
        plan = helper.plan
        rows = [task for i in range(25) for task in tasks(plan, plan.anchor + timedelta(days=i))]
        self.assertEqual(len(rows), 18)
        for slot in plan.slots:
            self.assertEqual([r["phase"] for r in rows if r["slot"] == slot.isoformat()],
                             ["first", "last", "finalize"])
        self.assertEqual(tasks(plan, plan.anchor - timedelta(days=1)), [])

    def test_stale_evidence_returns_maturity_without_scores(self):
        helper = truth_fixtures.CampaignTruthTest()
        helper.setUp()
        self.addCleanup(helper.doCleanups)
        helper.coverage["latest_raw_at"] = (helper.end - timedelta(seconds=1)).isoformat()
        helper.write_coverage()
        bundle = verify_bundle(helper.directory, helper.issues, helper.plan, fixtures.ANCHOR,
                               "c" * 64, as_of=helper.end + timedelta(hours=1))
        self.assertEqual(bundle["mature"], set())
        self.assertEqual(bundle["window_count"], 1)
        self.assertNotIn("scores", bundle)
