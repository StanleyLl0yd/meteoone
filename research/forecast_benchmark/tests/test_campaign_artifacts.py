import json
import unittest
import zipfile
from datetime import timedelta

from research.forecast_benchmark.campaign_artifacts import extract_capture, verified_members
from research.forecast_benchmark.campaign_capture import prepare_manifest
from research.forecast_benchmark.prospective import digest
from research.forecast_benchmark.tests import test_campaign as fixtures


class ArtifactTest(unittest.TestCase):
    def setUp(self):
        helper = fixtures.CampaignTest()
        helper.setUp()
        self.addCleanup(helper.doCleanups)
        self.plan = helper.plan
        self.directory = helper.directory
        self.capture = self.directory / "capture.json"
        self.capture.write_text(json.dumps(fixtures.issue()))
        self.probe = "d" * 40
        self.manifest = prepare_manifest(self.capture, self.plan, fixtures.ANCHOR, self.probe, fixtures.FROZEN)
        self.archive = self.directory / "capture.zip"
        self.run = {"id": 9, "head_sha": "a" * 40, "head_branch": "main", "workflow_id": 8,
                    "event": "schedule", "run_attempt": 1, "conclusion": "success",
                    "created_at": fixtures.GENERATED.isoformat()}
        self.metadata = {"id": 7, "name": "m6-capture-" + fixtures.ANCHOR.isoformat(),
                         "created_at": fixtures.FROZEN.isoformat(), "expired": False,
                         "workflow_run": {"id": 9, "head_sha": "a" * 40, "head_branch": "main"}}
        self.make_archive()

    def make_archive(self, extra=None):
        with zipfile.ZipFile(self.archive, "w", zipfile.ZIP_DEFLATED) as fp:
            fp.writestr("prospective-capture.json", self.capture.read_bytes())
            fp.writestr("prospective-manifest.json", json.dumps(self.manifest))
            if extra:
                fp.writestr(extra, "unexpected")
        raw = self.archive.read_bytes()
        self.metadata.update(size_in_bytes=len(raw), digest="sha256:" + digest(raw))

    def extract(self):
        return extract_capture(self.archive, self.metadata, self.run, 8, self.plan,
                               fixtures.ANCHOR, self.probe, self.directory / "retained")

    def test_exact_artifact_and_run(self):
        issues, proof = self.extract()
        self.assertEqual(len(issues), 4)
        self.assertEqual(proof["capture_sha256"], self.manifest["capture_sha256"])
        self.assertEqual(proof["artifact_id"], 7)
        with self.assertRaises(FileExistsError):
            self.extract()

    def test_rejects_late_freeze_or_rerun(self):
        self.metadata["created_at"] = (fixtures.GENERATED + timedelta(hours=3)).isoformat()
        with self.assertRaisesRegex(ValueError, "outside"):
            self.extract()
        self.metadata["created_at"] = fixtures.FROZEN.isoformat()
        self.run["run_attempt"] = 2
        with self.assertRaisesRegex(ValueError, "original"):
            self.extract()

    def test_rejects_extra_member_and_digest_mismatch(self):
        self.make_archive("../untrusted")
        with self.assertRaisesRegex(ValueError, "members"):
            self.extract()
        self.make_archive()
        self.metadata["digest"] = "sha256:" + "0" * 64
        with self.assertRaisesRegex(ValueError, "digest"):
            self.extract()

    def test_zip_member_size_bound(self):
        with self.assertRaisesRegex(ValueError, "bound"):
            verified_members(self.archive, self.metadata,
                             {"prospective-capture.json": 2, "prospective-manifest.json": 2000},
                             zip_limit=1024 * 1024)
