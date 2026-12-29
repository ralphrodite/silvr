#!/usr/bin/env python3
"""Compute automatic beta/stable release tags and monotonic Android version codes.

Used by `.github/workflows/auto-release.yml` and `.github/workflows/release.yml`.

Cadence (defaults):
  - Counts first-parent commits on `main` (so each merged PR counts as 1).
  - Cuts a beta pre-release (`vX.(Y+1).0-beta.N`) every `BETA_COMMITS` commits since the last tag (default: 2).
  - Cuts a stable release (`vX.(Y+1).0`) manually via `--force stable` when `STABLE_COMMITS` is `0` (default),
    or automatically once `STABLE_COMMITS` commits have landed since the last stable tag when `> 0`.

Android versionCode scheme (strictly monotonic across SemVer ordering):
  major * 1_000_000 + minor * 10_000 + patch * 100 + prerelease_offset
  where prerelease_offset is:
    - alpha.N (1..9):  N        (1..9)
    - beta.N  (1..79): 10 + N   (11..89)
    - rc.N    (1..9):  89 + N   (90..98)
    - stable:          99
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
import re
import subprocess
import sys
from pathlib import Path

SEMVER_TAG_RE = re.compile(
    r"^v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-([0-9A-Za-z.-]+))?$"
)
PRERELEASE_NUM_RE = re.compile(r"^(alpha|beta|rc)\.([1-9]\d*)$")

DEFAULT_BETA_COMMITS = 2
DEFAULT_STABLE_COMMITS = 0


@dataclass(frozen=True)
class SemVerTag:
    tag: str
    major: int
    minor: int
    patch: int
    prerelease: str | None = None

    @property
    def is_prerelease(self) -> bool:
        return self.prerelease is not None

    @property
    def version_name(self) -> str:
        base = f"{self.major}.{self.minor}.{self.patch}"
        return f"{base}-{self.prerelease}" if self.prerelease else base

    @property
    def sort_key(self) -> tuple[int, int, int, int, int, int, str]:
        if self.prerelease is None:
            return (self.major, self.minor, self.patch, 1, 0, 0, "")
        match = PRERELEASE_NUM_RE.match(self.prerelease)
        if match:
            kind, num_str = match.group(1), match.group(2)
            rank = {"alpha": 1, "beta": 2, "rc": 3}[kind]
            return (self.major, self.minor, self.patch, 0, rank, int(num_str), "")
        return (self.major, self.minor, self.patch, 0, 0, 0, self.prerelease)

    @property
    def version_code(self) -> int:
        if self.major > 2000 or self.minor > 99 or self.patch > 99:
            raise ValueError(
                f"Version {self.tag} exceeds Android versionCode encoding bounds "
                "(major <= 2000, minor <= 99, patch <= 99)"
            )
        base = self.major * 1_000_000 + self.minor * 10_000 + self.patch * 100
        if self.prerelease is None:
            offset = 99
        else:
            match = PRERELEASE_NUM_RE.match(self.prerelease)
            if not match:
                offset = 0
            else:
                kind, num = match.group(1), int(match.group(2))
                if kind == "alpha":
                    if num > 9:
                        raise ValueError(f"Alpha number out of range (1..9): {self.tag}")
                    offset = num
                elif kind == "beta":
                    if num > 79:
                        raise ValueError(f"Beta number out of range (1..79): {self.tag}")
                    offset = 10 + num
                else:  # rc
                    if num > 9:
                        raise ValueError(f"RC number out of range (1..9): {self.tag}")
                    offset = 89 + num
        code = base + offset
        if code <= 0:
            raise ValueError(f"Computed non-positive Android versionCode for {self.tag}")
        return code


def parse_tag(tag: str) -> SemVerTag | None:
    match = SEMVER_TAG_RE.match(tag.strip())
    if not match:
        return None
    return SemVerTag(
        tag=tag.strip(),
        major=int(match.group(1)),
        minor=int(match.group(2)),
        patch=int(match.group(3)),
        prerelease=match.group(4),
    )


def _git(repo: Path, *args: str) -> str:
    proc = subprocess.run(
        ["git", "-C", str(repo), *args],
        check=True,
        capture_output=True,
        text=True,
    )
    return proc.stdout.strip()


def _parse_tags(raw: str) -> list[SemVerTag]:
    tags: list[SemVerTag] = []
    for line in raw.splitlines():
        parsed = parse_tag(line)
        if parsed is not None:
            tags.append(parsed)
    return tags


def decide_release(
    repo: Path,
    *,
    ref: str = "HEAD",
    beta_commits: int = DEFAULT_BETA_COMMITS,
    stable_commits: int = DEFAULT_STABLE_COMMITS,
    force: str = "none",
) -> dict[str, object]:
    if beta_commits < 1:
        raise ValueError(f"beta_commits must be >= 1, got {beta_commits}")
    if stable_commits < 0:
        raise ValueError(f"stable_commits must be >= 0, got {stable_commits}")
    if force not in ("none", "beta", "stable"):
        raise ValueError(f"force must be one of none, beta, stable; got {force!r}")

    commit_sha = _git(repo, "rev-parse", ref)
    all_tags = _parse_tags(_git(repo, "tag", "--list", "v*"))
    all_tag_names = {t.tag for t in all_tags}
    reachable_tags = _parse_tags(_git(repo, "tag", "--merged", commit_sha, "--list", "v*"))
    tags_at_head = _parse_tags(_git(repo, "tag", "--points-at", commit_sha, "--list", "v*"))

    stable_reachable = [t for t in reachable_tags if not t.is_prerelease]
    last_stable = max(stable_reachable, key=lambda t: t.sort_key) if stable_reachable else None
    last_any = max(reachable_tags, key=lambda t: t.sort_key) if reachable_tags else None

    if last_stable is not None:
        commits_since_stable = int(
            _git(repo, "rev-list", "--first-parent", "--count", f"{last_stable.tag}..{commit_sha}")
        )
        target_major, target_minor, target_patch = last_stable.major, last_stable.minor + 1, 0
    else:
        commits_since_stable = int(_git(repo, "rev-list", "--first-parent", "--count", commit_sha))
        target_major, target_minor, target_patch = 0, 1, 0

    if last_any is not None:
        commits_since_any = int(
            _git(repo, "rev-list", "--first-parent", "--count", f"{last_any.tag}..{commit_sha}")
        )
    else:
        commits_since_any = int(_git(repo, "rev-list", "--first-parent", "--count", commit_sha))

    base_result: dict[str, object] = {
        "should_release": False,
        "tag": "",
        "version_name": "",
        "version_code": "",
        "prerelease": False,
        "commit_sha": commit_sha,
        "last_stable": last_stable.tag if last_stable else "",
        "last_any": last_any.tag if last_any else "",
        "commits_since_stable": commits_since_stable,
        "commits_since_any": commits_since_any,
        "reason": "",
    }

    if force == "none" and tags_at_head:
        names = ", ".join(t.tag for t in sorted(tags_at_head, key=lambda t: t.sort_key))
        base_result["reason"] = f"Commit {commit_sha[:7]} is already tagged ({names})."
        return base_result
    if force == "beta" and tags_at_head:
        names = ", ".join(t.tag for t in sorted(tags_at_head, key=lambda t: t.sort_key))
        base_result["reason"] = f"Commit {commit_sha[:7]} is already tagged ({names}); skipping beta."
        return base_result
    if force == "stable" and any(not t.is_prerelease for t in tags_at_head):
        names = ", ".join(t.tag for t in tags_at_head if not t.is_prerelease)
        base_result["reason"] = f"Commit {commit_sha[:7]} already has a stable tag ({names})."
        return base_result

    release_kind: str | None = None
    reason = ""
    if force == "stable":
        release_kind = "stable"
        reason = f"Manual stable release requested ({commits_since_stable} commits since {last_stable.tag if last_stable else 'start'})."
    elif force == "beta":
        release_kind = "beta"
        reason = f"Manual beta release requested ({commits_since_any} commits since {last_any.tag if last_any else 'start'})."
    elif stable_commits > 0 and commits_since_stable >= stable_commits and commits_since_any > 0:
        release_kind = "stable"
        reason = (
            f"{commits_since_stable} first-parent commits since "
            f"{last_stable.tag if last_stable else 'start'} (>= {stable_commits})."
        )
    elif commits_since_any >= beta_commits:
        release_kind = "beta"
        reason = (
            f"{commits_since_any} first-parent commits since "
            f"{last_any.tag if last_any else 'start'} (>= {beta_commits})."
        )
    else:
        stable_note = (
            f"{commits_since_stable}/{stable_commits} since last stable "
            f"({last_stable.tag if last_stable else 'none'})"
            if stable_commits > 0
            else f"{commits_since_stable} since last stable ({last_stable.tag if last_stable else 'none'}; manual-only)"
        )
        base_result["reason"] = (
            f"Thresholds not met: {commits_since_any}/{beta_commits} commits since last tag "
            f"({last_any.tag if last_any else 'none'}), {stable_note}."
        )
        return base_result

    if release_kind == "stable":
        candidate = SemVerTag(
            tag=f"v{target_major}.{target_minor}.{target_patch}",
            major=target_major,
            minor=target_minor,
            patch=target_patch,
        )
    else:
        beta_nums: list[int] = []
        for t in all_tags:
            if (
                t.major == target_major
                and t.minor == target_minor
                and t.patch == target_patch
                and t.prerelease is not None
            ):
                m = PRERELEASE_NUM_RE.match(t.prerelease)
                if m and m.group(1) == "beta":
                    beta_nums.append(int(m.group(2)))
        next_beta = max(beta_nums, default=0) + 1
        candidate = SemVerTag(
            tag=f"v{target_major}.{target_minor}.{target_patch}-beta.{next_beta}",
            major=target_major,
            minor=target_minor,
            patch=target_patch,
            prerelease=f"beta.{next_beta}",
        )

    if candidate.tag in all_tag_names:
        raise RuntimeError(f"Computed tag {candidate.tag} already exists in repository")

    return {
        **base_result,
        "should_release": True,
        "tag": candidate.tag,
        "version_name": candidate.version_name,
        "version_code": candidate.version_code,
        "prerelease": candidate.is_prerelease,
        "reason": reason,
    }


def version_info(tag: str, *, allow_non_semver: bool = False) -> dict[str, object]:
    cleaned = tag.strip()
    parsed = parse_tag(cleaned)
    if parsed is not None:
        return {
            "tag": parsed.tag,
            "version_name": parsed.version_name,
            "version_code": parsed.version_code,
            "prerelease": parsed.is_prerelease,
        }
    if not allow_non_semver:
        raise ValueError(f"Invalid SemVer release tag: {tag!r} (expected e.g. v0.2.0 or v0.2.0-beta.1)")
    return {
        "tag": cleaned,
        "version_name": cleaned.lstrip("v") or "0.1.0",
        "version_code": "",
        "prerelease": True,
    }


def _write_kv_file(path: Path, mapping: dict[str, object]) -> None:
    lines: list[str] = []
    for key, value in mapping.items():
        if isinstance(value, bool):
            encoded = "true" if value else "false"
        else:
            encoded = str(value)
        lines.append(f"{key}={encoded}\n")
    with path.open("a", encoding="utf-8") as fh:
        fh.writelines(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Silvr release tag and version calculator")
    sub = parser.add_subparsers(dest="command", required=True)

    p_decide = sub.add_parser("decide", help="Decide whether to cut a beta or stable release")
    p_decide.add_argument("--repo", type=Path, default=Path("."))
    p_decide.add_argument("--ref", default="HEAD")
    p_decide.add_argument("--beta-commits", type=int, default=DEFAULT_BETA_COMMITS)
    p_decide.add_argument("--stable-commits", type=int, default=DEFAULT_STABLE_COMMITS)
    p_decide.add_argument("--force", choices=("none", "beta", "stable"), default="none")
    p_decide.add_argument("--github-output", type=Path)

    p_info = sub.add_parser("version-info", help="Compute Android versionName/versionCode from a tag")
    p_info.add_argument("tag")
    p_info.add_argument("--allow-non-semver", action="store_true")
    p_info.add_argument("--github-output", type=Path)
    p_info.add_argument("--github-env", type=Path)

    args = parser.parse_args(argv)

    if args.command == "decide":
        result = decide_release(
            args.repo,
            ref=args.ref,
            beta_commits=args.beta_commits,
            stable_commits=args.stable_commits,
            force=args.force,
        )
        if args.github_output:
            _write_kv_file(args.github_output, result)
        print(json.dumps(result, indent=2))
        return 0

    info = version_info(args.tag, allow_non_semver=args.allow_non_semver)
    if args.github_output:
        _write_kv_file(args.github_output, info)
    if args.github_env:
        env_map: dict[str, object] = {
            "RELEASE_TAG": info["tag"],
            "APP_VERSION_NAME": info["version_name"],
            "IS_PRERELEASE": info["prerelease"],
        }
        if info["version_code"] != "":
            env_map["APP_VERSION_CODE"] = info["version_code"]
        _write_kv_file(args.github_env, env_map)
    print(json.dumps(info, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
