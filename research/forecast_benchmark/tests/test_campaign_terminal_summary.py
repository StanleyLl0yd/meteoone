import json
import unittest
import zipfile
from datetime import datetime, time, timedelta, timezone
from unittest.mock import Mock

from research.forecast_benchmark.campaign_terminal_summary import aggregate_day, collect_terminal
from research.forecast_benchmark.prospective import digest
from research.forecast_benchmark.tests import test_campaign as fixtures


class TerminalSummaryTest(unittest.TestCase):
    def setUp(self):
        helper = fixtures.CampaignTest()
        helper.setUp()
        self.addCleanup(helper.doCleanups)
        self.plan = helper.plan
        self.root = helper.directory
        self.api = Mock()
        self.api.workflow.return_value = 5

    def test_missing_terminal_does_not_invent_observation_missingness(self):
        self.api.artifact.return_value = None
        result = collect_terminal(self.api, self.root, self.plan)
        self.assertEqual(len(result["terminal_artifacts_missing"]), 6)
        self.assertIsNone(result["summary"])
        self.assertEqual(aggregate_day(self.plan), self.plan.slots[-1] + timedelta(days=19))

    def test_all_explicit_terminal_outcomes(self):
        metadata, runs, archives = {}, {}, {}
        for index, slot in enumerate(self.plan.slots, 1):
            name = "m6-terminal-" + slot.isoformat()
            path = self.root / (name + ".zip")
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("terminal.json", json.dumps({
                    "slot_date": slot.isoformat(), "plan_sha256": self.plan.plan_sha256,
                    "outcome": "no_capture", "reason": "original slot missed"}))
            raw = path.read_bytes()
            created = datetime.combine(slot + timedelta(days=18), time(14), timezone.utc)
            metadata[name] = {"id": index, "name": name, "expired": False,
                              "created_at": (created + timedelta(minutes=1)).isoformat(),
                              "size_in_bytes": len(raw), "digest": "sha256:" + digest(raw),
                              "workflow_run": {"id": index, "head_sha": "a" * 40, "head_branch": "main"}}
            runs[index] = {"id": index, "workflow_id": 5, "head_sha": "a" * 40, "head_branch": "main",
                           "event": "schedule", "run_attempt": 1, "conclusion": "failure", "status": "completed",
                           "created_at": created.isoformat()}
            archives[index] = path
        self.api.artifact.side_effect = metadata.get
        self.api.run.side_effect = lambda meta: runs[meta["id"]]
        self.api.zip.side_effect = lambda meta, root, limit: archives[meta["id"]]
        self.api.evidence_job.side_effect = lambda run_id, slot, phase: {
            "conclusion": "success", "started_at": runs[run_id]["created_at"],
            "completed_at": metadata["m6-terminal-" + slot.isoformat()]["created_at"]}
        result = collect_terminal(self.api, self.root, self.plan)
        self.assertEqual(len(result["terminal_sources"]), 6)
        self.assertEqual(result["summary"]["cells"], [])
        self.assertEqual(len(result["summary"]["slots"]), 6)
