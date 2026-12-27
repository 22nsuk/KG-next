#!/usr/bin/env python3
"""Select CI execution on the PR diff or the merge, and reject missing execution evidence."""

from __future__ import annotations

import argparse
from fnmatch import fnmatchcase
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
from typing import Any, Mapping, Sequence


# The jobs ci-required waits for. macos-check.yml runs native-clipboard-macos apart from CI.
EXECUTION_JOBS = (
    "script-tests", "windows-script-tests", "java-linux", "java17-web", "java-windows",
    "desktop-smoke", "engine-process",
    "fox-search", "b11-speed-notice", "native-windows", "sgf-cpu-acceptance",
)
# Pull requests read the caches of main, so a change to a file in a cache key, to its line endings, or to
# a workflow that names one runs every job on main. So does a change to this file, which writes the record.
# In lower case, as hashFiles ignores the case on Windows.
MAIN_RUN_PATHS = (
    "pom.xml", "mvnw", "mvnw.cmd", ".mvn/*", ".github/*", "*.gitattributes",
    "scripts/build_katago*.py", "scripts/katago_windows_dependencies.json", "scripts/katago_source_targets.py",
    "scripts/ci_acceptance.py",
)
# ci-required names an artifact after the tree that every execution job passed on.
PASSED_TREE = "ci-passed-tree-"


def documentation_only(paths: Sequence[str]) -> bool:
    """Exempt prose and inert performance records; all other paths run every lane."""
    def is_documentation(path: str) -> bool:
        value = PurePosixPath(path)
        if path.startswith("docs/performance/") and value.suffix.lower() in {".csv", ".json"}:
            return True
        if path.startswith("docs/") and value.suffix.lower() in {".md", ".rst"}:
            return True
        return len(value.parts) == 1 and value.suffix.lower() == ".md"

    return all(is_documentation(path) for path in paths)


def changed_paths(event: Mapping[str, Any], repository: Path) -> list[str]:
    try:
        pull_request = event["pull_request"]
        base = pull_request["base"]["sha"]
        head = pull_request["head"]["sha"]
    except (KeyError, TypeError) as failure:
        raise ValueError("Pull-request base/head SHA is missing") from failure
    if any(not isinstance(sha, str) or not re.fullmatch(r"[0-9a-fA-F]{40}", sha)
           for sha in (base, head)):
        raise ValueError("Pull-request base/head must be full GitHub commit SHAs")
    # No API pagination/file cap. Deletions and both sides of a rename must select tests.
    result = subprocess.run(
        ["git", "diff", "--no-ext-diff", "--no-textconv", "--name-only",
         "--no-renames", "-z", f"{base}...{head}", "--"],
        cwd=repository, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        timeout=60,
    )
    return [item.decode("utf-8", errors="surrogateescape")
            for item in result.stdout.split(b"\0") if item]


def require_main_recovery(event: Mapping[str, Any], repository: Path) -> None:
    """Bind a manual full run to the main commit selected by GitHub, never a user-supplied checkout."""
    inputs = event.get("inputs") if isinstance(event, dict) else None
    expected = inputs.get("expected_sha") if isinstance(inputs, dict) else None
    if not isinstance(expected, str) or not re.fullmatch(r"[0-9a-f]{40}", expected):
        raise ValueError("Manual CI requires the full 40-character expected_sha")
    main = "refs/heads/main"
    repo = os.environ.get("GITHUB_REPOSITORY")
    if (not repo or os.environ.get("GITHUB_REF") != main or os.environ.get("GITHUB_SHA") != expected
            or os.environ.get("GITHUB_WORKFLOW_REF") != f"{repo}/.github/workflows/ci.yml@{main}"
            or os.environ.get("GITHUB_WORKFLOW_SHA") != expected):
        raise ValueError("Manual CI must use ci.yml and the expected commit on main")
    head = subprocess.run(["git", "rev-parse", "--verify", "HEAD"], cwd=repository, check=True,
                          capture_output=True, text=True, timeout=60)
    if head.stdout.strip() != expected:
        raise ValueError("Manual CI checkout differs from expected_sha")


def passed_on_tree(tree: str) -> bool:
    """Ask GitHub for a successful CI run in which every job passed on this tree.

    The record names the tree that was checked out, but the code of a pull request writes it. So GitHub
    is asked too which tree the run was for and how each of its jobs ended.
    """
    def get(path: str) -> Any:
        return json.loads(subprocess.run(
            ["gh", "api", f"repos/{os.environ['GITHUB_REPOSITORY']}/actions/{path}"], check=True,
            capture_output=True, text=True, encoding="utf-8", timeout=60).stdout)

    name = PASSED_TREE + tree
    runs = {artifact["workflow_run"]["id"] for artifact in get(f"artifacts?name={name}&per_page=100")["artifacts"]
            if artifact["name"] == name}
    for number in sorted(runs):
        run = get(f"runs/{number}")
        if (run["conclusion"] != "success" or run["path"] != ".github/workflows/ci.yml"
                or run["head_commit"]["tree_id"] != tree):
            continue
        jobs = get(f"runs/{number}/jobs?per_page=100")
        if (0 < jobs["total_count"] == len(jobs["jobs"])
                and all(job["conclusion"] == "success" for job in jobs["jobs"])):
            return True
    return False


def untested_push(event: Mapping[str, Any], repository: Path) -> str:
    """Say why a push to main needs every job, or nothing when all of them passed on its tree before."""
    def git(*args: str) -> str:
        return subprocess.run(["git", *args], cwd=repository, check=True, capture_output=True,
                              text=True, encoding="utf-8", errors="surrogateescape", timeout=60).stdout

    try:
        head = git("rev-parse", "--verify", "HEAD").strip()
        if (os.environ.get("GITHUB_REF") != "refs/heads/main" or os.environ.get("GITHUB_SHA") != head
                or event["after"] != head):
            return "the checkout is not the commit pushed to main"
        paths = git("diff", "--no-ext-diff", "--no-textconv", "--name-only", "--no-renames", "-z",
                    event["before"], head, "--").split("\0")
        if any(fnmatchcase(path.lower(), pattern) for path in paths for pattern in MAIN_RUN_PATHS):
            return "the build or the workflows changed, and pull requests use the caches of main"
        if not passed_on_tree(git("rev-parse", f"{head}^{{tree}}").strip()):
            return "no CI run is known in which every job passed on this tree"
    except (KeyError, OSError, TypeError, ValueError, subprocess.SubprocessError) as failure:
        return f"it is not known whether CI passed on this tree: {failure!r}"
    return ""


def acceptance_required(event_name: str, event: Mapping[str, Any], repository: Path) -> bool:
    if event_name == "merge_group":
        return True
    if event_name == "push":
        reason = untested_push(event, repository)
        print(f"Every job runs: {reason}" if reason else
              "Not repeated: every job passed on this tree before. A release needs a manual full run.")
        return bool(reason)
    if event_name == "workflow_dispatch":
        require_main_recovery(event, repository)
        return True
    if event_name != "pull_request":
        raise ValueError(f"Unsupported CI event: {event_name!r}")
    return not documentation_only(changed_paths(event, repository))


def require_acceptance(needs: Mapping[str, Any]) -> bool:
    """Fail unless the selected jobs passed, and tell whether every execution job was selected."""
    expected = {"repository-checks", *EXECUTION_JOBS}
    if set(needs) != expected:
        raise ValueError(
            f"CI dependency set differs: missing={sorted(expected - set(needs))}, "
            f"unexpected={sorted(set(needs) - expected)}"
        )
    owner = needs.get("repository-checks")
    if not isinstance(owner, dict) or owner.get("result") != "success":
        raise ValueError("Repository checks and execution selection did not complete successfully")
    outputs = owner.get("outputs")
    required = outputs.get("acceptance_required") if isinstance(outputs, dict) else None
    if required not in ("true", "false"):
        raise ValueError("Execution selection is missing or invalid")
    failures = []
    for job in EXECUTION_JOBS:
        record = needs.get(job)
        result = record.get("result") if isinstance(record, dict) else None
        allowed = {"success"} if required == "true" else {"success", "skipped"}
        if result not in allowed:
            failures.append(f"{job}={result!r}")
    if failures:
        raise ValueError("Selected CI execution did not pass: " + ", ".join(failures))
    return required == "true"


def name_passed_tree() -> None:
    """Name the record for the workflow. It only saves a repeat, so CI does not fail without it."""
    try:
        tree = subprocess.run(["git", "rev-parse", "HEAD^{tree}"], check=True, capture_output=True,
                              text=True, timeout=60).stdout.strip()
        with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8", newline="\n") as output:
            output.write(f"passed_tree={tree}\n")
    except (KeyError, OSError, subprocess.SubprocessError) as failure:
        print(f"This tree is not recorded, so main repeats its jobs: {failure!r}", file=sys.stderr)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("plan", "check"))
    args = parser.parse_args()
    try:
        if args.command == "plan":
            event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
            required = acceptance_required(os.environ["GITHUB_EVENT_NAME"], event, Path.cwd())
            value = "true" if required else "false"
            with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8", newline="\n") as output:
                output.write(f"acceptance_required={value}\n")
            print(f"Full CI execution required: {value}")
        else:
            needs = json.loads(os.environ["NEEDS_JSON"])
            if not isinstance(needs, dict):
                raise ValueError("CI dependency results must be an object")
            if require_acceptance(needs):
                name_passed_tree()
            print("CI execution matches the successful repository checks and selection")
    except (KeyError, OSError, ValueError, subprocess.SubprocessError) as failure:
        print(f"CI acceptance gate failed: {failure}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
