import json
import unittest
import zipfile
from datetime import timedelta
from unittest.mock import Mock, patch

from research.forecast_benchmark.campaign_truth import verify_bundle, expected_files, truth_captures
from research.forecast_benchmark.campaign_truth_job import read_attempt, select_attempt, fetch_job
from research.forecast_benchmark.prospective import digest
from research.forecast_benchmark.tests import test_campaign as fixtures
from research.forecast_benchmark.tests import test_campaign_truth as truth_fixtures


class TruthJobTest(unittest.TestCase):
    def setUp(self):
        helper = truth_fixtures.CampaignTruthTest()
        helper.setUp()
        self.addCleanup(helper.doCleanups)
        self.helper = helper
        self.plan = helper.plan
        self.issues = helper.issues
        self.proof = {"capture_sha256": "c" * 64}
        self.root = helper.directory / "job"
        self.root.mkdir()
        self.api = Mock()
        self.api.workflow.return_value = 5
        created = fixtures.GENERATED + timedelta(days=7, hours=5)
        self.meta = {"id": 8, "name": f"m6-truth-{fixtures.ANCHOR.isoformat()}-first",
                     "expired": False, "created_at": created.isoformat(),
                     "workflow_run": {"id": 9, "head_sha": "a" * 40, "head_branch": "main"}}
        self.api.artifact.return_value = self.meta
        self.run = {"workflow_id": 5, "id": 9, "head_sha": "a" * 40, "head_branch": "main",
                    "event": "schedule", "run_attempt": 1, "conclusion": "failure", "status": "completed",
                    "created_at": (created - timedelta(minutes=5)).isoformat()}
        self.api.run.return_value = self.run
        self.api.evidence_job.return_value = {"conclusion": "success",
            "started_at": (created - timedelta(minutes=3)).isoformat(),
            "completed_at": (created + timedelta(minutes=1)).isoformat()}
        self.archive = helper.directory / "truth.zip"
        self.api.zip.return_value = self.archive
        bundle = verify_bundle(helper.directory, self.issues, self.plan, fixtures.ANCHOR,
                               self.proof["capture_sha256"], as_of=created)
        self.report = {"kind": "unscored_maturity_only", "capture_sha256": self.proof["capture_sha256"],
                       "plan_sha256": self.plan.plan_sha256, "slot_date": fixtures.ANCHOR.isoformat(),
                       "fully_mature": True, "source_manifest_sha256": bundle["source_manifest_sha256"],
                       "normalized_truth_sha256": bundle["truth_digest"],
                       "coverage_sha256": bundle["coverage_sha256"]}
        self.make_archive()

    def make_archive(self):
        names = list(expected_files(truth_captures(self.issues))) + [
            "source-manifest.json", "windows.tsv", "truth.tsv", "coverage.tsv"]
        with zipfile.ZipFile(self.archive, "w", zipfile.ZIP_DEFLATED) as fp:
            for name in names:
                fp.write(self.helper.directory / name, name)
            fp.writestr("maturity.json", json.dumps(self.report))
        raw = self.archive.read_bytes()
        self.meta.update(size_in_bytes=len(raw), digest="sha256:" + digest(raw))

    def test_selects_first_mature_otherwise_last_complete(self):
        first, last = ("first", True, 1, "a"), ("last", True, 2, "b")
        self.assertEqual(select_attempt(first, last), first)
        first = ("first", False, 1, "a")
        self.assertEqual(select_attempt(first, last), last)
        self.assertEqual(select_attempt(first, None), first)
        self.assertIsNone(select_attempt(None, None))

    def test_real_bundle_reverified_before_selection(self):
        attempt = read_attempt(self.api, self.root, self.plan, fixtures.ANCHOR,
                               self.proof, self.issues, "first")
        self.assertTrue(attempt[1])
        self.assertEqual(attempt[2], 8)

    def test_failed_evidence_job_cannot_contribute(self):
        self.api.evidence_job.return_value["conclusion"] = "failure"
        with self.assertRaisesRegex(ValueError, "successful original"):
            read_attempt(self.api, self.root, self.plan, fixtures.ANCHOR,
                         self.proof, self.issues, "first")

    def test_false_maturity_claim_rejected(self):
        self.report["fully_mature"] = False
        self.make_archive()
        with self.assertRaisesRegex(ValueError, "maturity report"):
            read_attempt(self.api, self.root, self.plan, fixtures.ANCHOR,
                         self.proof, self.issues, "first")

    def test_missing_capture_explicit_not_replaced(self):
        with patch("research.forecast_benchmark.campaign_truth_job.get_capture", return_value=(None, None)):
            action = fetch_job(self.api, self.root / "missing", self.plan, fixtures.ANCHOR, "finalize")
        self.assertEqual(action, "skip")
        self.assertEqual(json.loads((self.root / "missing" / "action.json").read_text())["reason"], "no_capture")
