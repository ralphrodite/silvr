#!/usr/bin/env python3
"""Unit and git-integration tests for tools/build/auto_release.py."""

from __future__ import annotations

import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import auto_release as ar  # noqa: E402


def _git(repo: Path, *args: str) -> str:
    env = {
        **os.environ,
        "GIT_AUTHOR_NAME": "Test",
        "GIT_AUTHOR_EMAIL": "test@example.com",
        "GIT_COMMITTER_NAME": "Test",
        "GIT_COMMITTER_EMAIL": "test@example.com",
    }
    proc = subprocess.run(
        ["git", "-C", str(repo), *args],
        check=True,
        capture_output=True,
        text=True,
        env=env,
    )
    return proc.stdout.strip()


def _commit(repo: Path, message: str) -> str:
    _git(repo, "commit", "--allow-empty", "-m", message)
    return _git(repo, "rev-parse", "HEAD")


class VersionCodeTests(unittest.TestCase):
    def test_semver_sort_and_version_code_are_strictly_monotonic(self) -> None:
        ordered = [
            "v0.1.0",
            "v0.2.0-alpha.1",
            "v0.2.0-alpha.9",
            "v0.2.0-beta.1",
            "v0.2.0-beta.2",
            "v0.2.0-beta.10",
            "v0.2.0-rc.1",
            "v0.2.0-rc.2",
            "v0.2.0",
            "v0.2.1-beta.1",
            "v0.2.1",
            "v0.3.0-beta.1",
            "v1.0.0-beta.1",
            "v1.0.0",
        ]
        parsed = [ar.parse_tag(t) for t in ordered]
        self.assertTrue(all(p is not None for p in parsed))
        assert all(p is not None for p in parsed)

        sort_keys = [p.sort_key for p in parsed]  # type: ignore[union-attr]
        self.assertEqual(sort_keys, sorted(sort_keys))

        codes = [p.version_code for p in parsed]  # type: ignore[union-attr]
        for prev, curr in zip(codes, codes[1:]):
            self.assertLess(prev, curr, f"Expected strictly increasing versionCode: {codes}")

        self.assertGreater(parsed[0].version_code, 1)  # type: ignore[union-attr]
        self.assertEqual(ar.parse_tag("v0.2.0-beta.1").version_code, 20011)  # type: ignore[union-attr]
        self.assertEqual(ar.parse_tag("v0.2.0").version_code, 20099)  # type: ignore[union-attr]

    def test_version_info_rejects_invalid_tag_unless_allowed(self) -> None:
        with self.assertRaises(ValueError):
            ar.version_info("not-a-version")
        fallback = ar.version_info("dev-snapshot", allow_non_semver=True)
        self.assertEqual(fallback["tag"], "dev-snapshot")
        self.assertEqual(fallback["version_name"], "dev-snapshot")
        self.assertEqual(fallback["version_code"], "")
        self.assertTrue(fallback["prerelease"])


class DecideReleaseGitTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self._tmp.name)
        _git(self.repo, "init", "-b", "main")
        _commit(self.repo, "initial")
        _git(self.repo, "tag", "-a", "v0.1.0", "-m", "v0.1.0")

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_full_beta_to_stable_lifecycle_with_merge_commits(self) -> None:
        # 4 commits -> still below beta threshold (5)
        for i in range(4):
            _commit(self.repo, f"change {i + 1}")
        res = ar.decide_release(self.repo, beta_commits=5, stable_commits=15)
        self.assertFalse(res["should_release"])
        self.assertEqual(res["commits_since_any"], 4)

        # Merge a PR with 6 internal commits: must count as 1 first-parent commit (total 5)
        _git(self.repo, "checkout", "-b", "feature/big-pr")
        for i in range(6):
            _commit(self.repo, f"pr commit {i + 1}")
        _git(self.repo, "checkout", "main")
        _git(self.repo, "merge", "--no-ff", "feature/big-pr", "-m", "Merge PR #1")

        res = ar.decide_release(self.repo, beta_commits=5, stable_commits=15)
        self.assertTrue(res["should_release"])
        self.assertEqual(res["tag"], "v0.2.0-beta.1")
        self.assertEqual(res["version_name"], "0.2.0-beta.1")
        self.assertEqual(res["version_code"], 20011)
        self.assertTrue(res["prerelease"])
        self.assertEqual(res["commits_since_any"], 5)
        self.assertEqual(res["commits_since_stable"], 5)

        # Tag it and confirm idempotency on the same commit
        _git(self.repo, "tag", "-a", "v0.2.0-beta.1", "-m", "v0.2.0-beta.1")
        res = ar.decide_release(self.repo, beta_commits=5, stable_commits=15)
        self.assertFalse(res["should_release"])

        # 5 more commits -> v0.2.0-beta.2
        for i in range(5):
            _commit(self.repo, f"post-beta1 {i + 1}")
        res = ar.decide_release(self.repo, beta_commits=5, stable_commits=15)
        self.assertTrue(res["should_release"])
        self.assertEqual(res["tag"], "v0.2.0-beta.2")
        self.assertEqual(res["version_code"], 20012)
        self.assertTrue(res["prerelease"])
        _git(self.repo, "tag", "-a", "v0.2.0-beta.2", "-m", "v0.2.0-beta.2")

        # 5 more commits (15 total since v0.1.0) -> promotes to stable v0.2.0
        for i in range(5):
            _commit(self.repo, f"post-beta2 {i + 1}")
        res = ar.decide_release(self.repo, beta_commits=5, stable_commits=15)
        self.assertTrue(res["should_release"])
        self.assertEqual(res["tag"], "v0.2.0")
        self.assertEqual(res["version_name"], "0.2.0")
        self.assertEqual(res["version_code"], 20099)
        self.assertFalse(res["prerelease"])
        _git(self.repo, "tag", "-a", "v0.2.0", "-m", "v0.2.0")

        # 5 commits after v0.2.0 -> starts next cycle at v0.3.0-beta.1
        for i in range(5):
            _commit(self.repo, f"post-020 {i + 1}")
        res = ar.decide_release(self.repo, beta_commits=5, stable_commits=15)
        self.assertTrue(res["should_release"])
        self.assertEqual(res["tag"], "v0.3.0-beta.1")
        self.assertEqual(res["version_code"], 30011)
        self.assertTrue(res["prerelease"])

    def test_force_promote_beta_commit_to_stable_and_ignore_unmerged_tags(self) -> None:
        # Put a stray tag on an unmerged side branch; it must not affect main's reachable tags
        _git(self.repo, "checkout", "-b", "side-experiment")
        _commit(self.repo, "side commit")
        _git(self.repo, "tag", "-a", "v9.9.9", "-m", "side")
        _git(self.repo, "checkout", "main")

        _commit(self.repo, "one commit")
        res = ar.decide_release(self.repo, beta_commits=5, stable_commits=15, force="beta")
        self.assertTrue(res["should_release"])
        self.assertEqual(res["tag"], "v0.2.0-beta.1")
        _git(self.repo, "tag", "-a", "v0.2.0-beta.1", "-m", "beta1")

        # Promoting that exact beta commit to stable is allowed via force="stable"
        res_stable = ar.decide_release(self.repo, beta_commits=5, stable_commits=15, force="stable")
        self.assertTrue(res_stable["should_release"])
        self.assertEqual(res_stable["tag"], "v0.2.0")
        self.assertFalse(res_stable["prerelease"])
        _git(self.repo, "tag", "-a", "v0.2.0", "-m", "stable")

        # Trying to force stable again on a commit that already has a stable tag skips cleanly
        res_dup = ar.decide_release(self.repo, beta_commits=5, stable_commits=15, force="stable")
        self.assertFalse(res_dup["should_release"])

    def test_manual_only_stable_cuts_betas_without_auto_promoting_stable(self) -> None:
        with self.assertRaises(ValueError):
            ar.decide_release(self.repo, beta_commits=2, stable_commits=-1)

        # Default cadence: 1 commit stays below 2-commit beta threshold.
        _commit(self.repo, "first PR")
        res = ar.decide_release(self.repo)
        self.assertFalse(res["should_release"])
        self.assertIn("manual-only", str(res["reason"]))

        # 2nd commit cuts v0.2.0-beta.1.
        _commit(self.repo, "second PR")
        res = ar.decide_release(self.repo)
        self.assertTrue(res["should_release"])
        self.assertEqual(res["tag"], "v0.2.0-beta.1")
        self.assertTrue(res["prerelease"])
        _git(self.repo, "tag", "-a", "v0.2.0-beta.1", "-m", "v0.2.0-beta.1")

        # Even after many more commits, stable_commits=0 keeps cutting betas and never auto-cuts stable.
        for beta_num in (2, 3, 4):
            _commit(self.repo, f"pr {beta_num}.a")
            _commit(self.repo, f"pr {beta_num}.b")
            res = ar.decide_release(self.repo)
            self.assertTrue(res["should_release"])
            self.assertEqual(res["tag"], f"v0.2.0-beta.{beta_num}")
            self.assertTrue(res["prerelease"])
            _git(self.repo, "tag", "-a", str(res["tag"]), "-m", str(res["tag"]))

        # Promoting manually via force="stable" still produces v0.2.0 cleanly.
        res_stable = ar.decide_release(self.repo, force="stable")
        self.assertTrue(res_stable["should_release"])
        self.assertEqual(res_stable["tag"], "v0.2.0")
        self.assertFalse(res_stable["prerelease"])


if __name__ == "__main__":
    unittest.main()
