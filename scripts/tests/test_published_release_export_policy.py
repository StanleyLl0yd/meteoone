from __future__ import annotations

import unittest
from pathlib import Path


WORKFLOW = Path(".github/workflows/export-published-release.yml")


class PublishedReleaseExportPolicyTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.text = WORKFLOW.read_text(encoding="utf-8")

    def test_owner_issue_command_only(self) -> None:
        for required in (
            "issue_comment:", "types: [created]",
            "!github.event.issue.pull_request",
            "github.event.comment.user.login == github.repository_owner",
            "startsWith(github.event.comment.body, '/export-release ')",
            "REQUEST: ${{ github.event.comment.body }}",
            'tag="${BASH_REMATCH[1]}"',
        ):
            self.assertIn(required, self.text)
        self.assertIn(r"^/export-release\ (v[0-9]+\.[0-9]+\.[0-9]+)$", self.text)
        for forbidden in ("pull_request_target:", "workflow_run:", "workflow_dispatch:", "push:"):
            self.assertNotIn(forbidden, self.text)

    def test_read_only_no_secrets(self) -> None:
        for required in ("permissions: {}", "contents: read"):
            self.assertIn(required, self.text)
        for forbidden in (
            "contents: write", "actions: write", "secrets.",
            "actions/checkout", "gh release create", "gh release upload",
            "git push", "gradlew", "ANDROID_KEYSTORE",
        ):
            self.assertNotIn(forbidden, self.text)

    def test_exact_published_release_and_main_ancestry(self) -> None:
        for required in (
            'releases/tags/$tag', '.tag_name == $tag and .draft == false',
            '.target_commitish', 'commits/$tag', 'compare/$release_sha...main',
            '"$comparison" == "ahead" || "$comparison" == "identical"',
        ):
            self.assertIn(required, self.text)

    def test_exact_assets_and_checksums_before_export(self) -> None:
        for required in (
            'length == 2 and (map(.name) | sort) == ([$apk,$aab] | sort)',
            '.state == "uploaded"', '^sha256:[0-9a-f]{64}$',
            'sha256sum --check --strict SHA256SUMS.txt',
            'actions/upload-artifact@', 'retention-days: 7',
            'distribution/SHA256SUMS.txt',
        ):
            self.assertIn(required, self.text)
        self.assertLess(self.text.index("sha256sum --check --strict"), self.text.index("actions/upload-artifact@"))


if __name__ == "__main__":
    unittest.main()
