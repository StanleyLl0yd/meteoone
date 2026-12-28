import json
import unittest
from datetime import timedelta

from research.forecast_benchmark.campaign import read_issue
from research.forecast_benchmark.campaign_capture import prepare_manifest, scheduled_slot
from research.forecast_benchmark.tests import test_campaign as fixtures


class CaptureWorkflowTest(unittest.TestCase):
    def setUp(self):
        helper = fixtures.CampaignTest()
        helper.setUp()
        self.addCleanup(helper.doCleanups)
        self.plan = helper.plan
        self.directory = helper.directory

    def test_calendar_rejects_late_or_future_run(self):
        generated = fixtures.GENERATED
        self.assertEqual(scheduled_slot(self.plan, generated, generated), fixtures.ANCHOR)
        self.assertIsNone(scheduled_slot(self.plan, generated, generated + timedelta(days=1)))
        self.assertIsNone(scheduled_slot(self.plan, generated, generated + timedelta(hours=3)))
        self.assertIsNone(scheduled_slot(self.plan, generated - timedelta(days=1), generated))
        self.assertIsNone(scheduled_slot(self.plan, generated, generated - timedelta(minutes=1)))

    def test_manifest_binds_actual_capture_and_future_independent_freeze(self):
        capture = self.directory / "capture.json"
        capture.write_text(json.dumps(fixtures.issue()))
        probe = "d" * 40
        manifest = prepare_manifest(capture, self.plan, fixtures.ANCHOR, probe, fixtures.FROZEN)
        path = self.directory / "manifest.json"
        path.write_text(json.dumps(manifest))
        self.assertEqual(len(read_issue(capture, path, self.plan, fixtures.ANCHOR,
                                       manifest["capture_sha256"], probe,
                                       fixtures.FROZEN + timedelta(minutes=1))), 4)
        with self.assertRaises(ValueError):
            read_issue(capture, path, self.plan, fixtures.ANCHOR,
                       manifest["capture_sha256"], probe, fixtures.GENERATED + timedelta(hours=3))

    def test_non_campaign_probe_cannot_be_sealed(self):
        capture = self.directory / "capture.json"
        data = fixtures.issue()
        data["capture_kind"] = "prospective_public_grid_campaign_probe"
        capture.write_text(json.dumps(data))
        with self.assertRaises(ValueError):
            prepare_manifest(capture, self.plan, fixtures.ANCHOR, "d" * 40, fixtures.FROZEN)
