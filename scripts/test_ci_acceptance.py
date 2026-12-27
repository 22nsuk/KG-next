#!/usr/bin/env python3
"""Deterministic selection, execution-gate and workflow-wiring regressions."""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest import mock

from scripts import ci_acceptance as ci
from scripts.run_local_ci import GROUP_PARTS


ROOT = Path(__file__).resolve().parents[1]
WORKFLOWS = ROOT / ".github" / "workflows"
WORKFLOW_FILES = {
    "fox-search": "fox-search.yml",
    "b11-speed-notice": "b11-speed-notice.yml",
    "native-windows": "move-focus-acceptance.yml",
    "sgf-cpu-acceptance": "acceptance-integration.yml",
}


def results(required="true", result="success"):
    return {
        "repository-checks": {"result": "success", "outputs": {"acceptance_required": required}},
        **{job: {"result": result} for job in ci.EXECUTION_JOBS},
    }


class SelectionTest(unittest.TestCase):
    def test_prose_and_inert_performance_records_are_exempt(self):
        self.assertTrue(ci.documentation_only(["README.md", "docs/deep/guide.md", "docs/guide.rst"]))
        self.assertTrue(ci.documentation_only([
            "docs/performance/results.csv", "docs/performance/2026-11/run/summary.json",
        ]))
        self.assertTrue(ci.documentation_only([
            "README.md", "docs/guide.rst", "docs/performance/2026-11/results.csv",
            "docs/performance/2026-11/summary.json",
        ]))

    def test_code_resources_and_unknown_data_paths_still_require_execution(self):
        for path in (
            "pom.xml", "src/main/resources/katago-assets.json", "src/test/resources/input.sgf",
            "src/main/java/example/Worker.java", "src/test/java/example/WorkerTest.java",
            "src/main/resources/README.md", ".github/workflows/ci.yml",
            ".github/rulesets/main-ci.json", "scripts/ci_acceptance.py",
            "scripts/new-build-helper.py", "docs/generator.py", "docs/KG_MODEL_VERIFICATION.json",
            "packaging/launcher.cfg", "theme/default/theme.txt", "unknown/new-contract",
            "results.csv", "summary.json", "data/results.csv", "data/summary.json",
            "docs/results.csv", "docs/other/summary.json", "docs/performance-data/results.csv",
            "docs/performance/run.py", "docs/performance/run.sh", "docs/performance/results.tsv",
        ):
            with self.subTest(path=path):
                self.assertFalse(ci.documentation_only([
                    "README.md", "docs/performance/results.csv", path,
                ]))

    def test_no_changed_files_need_only_repository_checks(self):
        self.assertTrue(ci.documentation_only([]))

    def test_merge_queue_runs_all_acceptance(self):
        with mock.patch.object(ci, "changed_paths", side_effect=AssertionError("must not diff")):
            self.assertTrue(ci.acceptance_required("merge_group", {}, ROOT))

    def test_unsupported_event_or_unbound_dispatch_fails_instead_of_skipping(self):
        for event in ("repository_dispatch", "workflow_dispatch"):
            with self.subTest(event=event), self.assertRaises(ValueError):
                ci.acceptance_required(event, {}, ROOT)

    def test_pull_request_selection_uses_the_complete_diff(self):
        for paths in (["docs/guide.md"], ["docs/performance/2026-11/summary.json"]):
            with self.subTest(paths=paths), mock.patch.object(ci, "changed_paths", return_value=paths):
                self.assertFalse(ci.acceptance_required("pull_request", {}, ROOT))
        with mock.patch.object(ci, "changed_paths", return_value=["pom.xml"]):
            self.assertTrue(ci.acceptance_required("pull_request", {}, ROOT))

    def test_missing_or_injected_shas_are_rejected_before_git(self):
        events = [{}, {"pull_request": None}]
        for value in (None, [], "--output=foo", "a" * 39, "a" * 40 + ";echo bad"):
            events.append({"pull_request": {"base": {"sha": value}, "head": {"sha": "b" * 40}}})
        with mock.patch.object(ci.subprocess, "run") as run:
            for event in events:
                with self.subTest(event=event), self.assertRaises(ValueError):
                    ci.changed_paths(event, ROOT)
            run.assert_not_called()

    def test_git_failure_never_becomes_documentation_only(self):
        event = {"pull_request": {"base": {"sha": "a" * 40}, "head": {"sha": "b" * 40}}}
        with mock.patch.object(ci.subprocess, "run", side_effect=subprocess.CalledProcessError(128, "git")):
            with self.assertRaises(subprocess.CalledProcessError):
                ci.acceptance_required("pull_request", event, ROOT)

    def test_nul_paths_preserve_whitespace_and_newlines(self):
        event = {"pull_request": {"base": {"sha": "a" * 40}, "head": {"sha": "b" * 40}}}
        output = b"docs/a b.md\0src/main/java/line\nbreak.java\0"
        with mock.patch.object(ci.subprocess, "run", return_value=mock.Mock(stdout=output)) as run:
            self.assertEqual(ci.changed_paths(event, ROOT), ["docs/a b.md", "src/main/java/line\nbreak.java"])
            self.assertIn("--no-renames", run.call_args.args[0])
            self.assertIn("-z", run.call_args.args[0])
            self.assertTrue(run.call_args.kwargs["check"])


class ExecutionGateTest(unittest.TestCase):
    def test_selected_lanes_must_all_pass(self):
        ci.require_acceptance(results())

    def test_selected_failures_cancellations_skips_missing_and_unknown_fail(self):
        for job in ci.EXECUTION_JOBS:
            for status in ("failure", "cancelled", "skipped", "neutral", "", None, "in_progress"):
                with self.subTest(job=job, status=status):
                    value = results()
                    value[job]["result"] = status
                    with self.assertRaises(ValueError):
                        ci.require_acceptance(value)
            value = results()
            del value[job]
            with self.subTest(job=job, status="absent"), self.assertRaises(ValueError):
                ci.require_acceptance(value)

    def test_explicit_documentation_plan_allows_skip_or_extra_success(self):
        ci.require_acceptance(results("false", "skipped"))
        ci.require_acceptance(results("false", "success"))

    def test_unselected_failure_is_not_hidden(self):
        for job in ci.EXECUTION_JOBS:
            for status in ("failure", "cancelled", "neutral", "", None, "in_progress"):
                value = results("false", "skipped")
                value[job]["result"] = status
                with self.subTest(job=job, status=status), self.assertRaises(ValueError):
                    ci.require_acceptance(value)
            value = results("false", "skipped")
            del value[job]
            with self.subTest(job=job, status="absent"), self.assertRaises(ValueError):
                ci.require_acceptance(value)

    def test_undeclared_dependency_cannot_escape_the_gate(self):
        for required in ("true", "false"):
            value = results(required)
            value["new-job"] = {"result": "failure"}
            with self.subTest(required=required), self.assertRaises(ValueError):
                ci.require_acceptance(value)

    def test_failed_or_missing_plan_fails_closed(self):
        for status in ("failure", "cancelled", "skipped", "", None):
            value = results("false", "skipped")
            value["repository-checks"]["result"] = status
            with self.subTest(status=status), self.assertRaises(ValueError):
                ci.require_acceptance(value)
        for owner in (None, {}, {"result": "success"}, {"result": "success", "outputs": []}):
            value = results("false", "skipped")
            value["repository-checks"] = owner
            with self.subTest(owner=owner), self.assertRaises(ValueError):
                ci.require_acceptance(value)

    def test_invalid_output_does_not_authorize_skip(self):
        for flag in ("", "False", "True", False, True, 0, 1, None):
            with self.subTest(flag=flag), self.assertRaises(ValueError):
                ci.require_acceptance(results(flag, "skipped"))

    def test_missing_required_flag_fails(self):
        value = results("false", "skipped")
        value["repository-checks"]["outputs"] = {}
        with self.assertRaises(ValueError):
            ci.require_acceptance(value)


class GitDiffTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.repo = Path(self.directory.name)
        self.git("init", "-q", "--initial-branch=main")
        self.git("config", "user.name", "CI Policy Test")
        self.git("config", "user.email", "ci-policy@example.invalid")
        self.git("config", "core.autocrlf", "false")
        self.write("src/main/java/Old.java", "class Old {}\n")
        self.write("README.md", "base\n")
        self.base = self.commit()

    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.repo, check=True, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE).stdout.decode().strip()

    def write(self, name, text):
        target = self.repo / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding="utf-8")

    def commit(self):
        self.git("add", "--all")
        self.git("commit", "-qm", "fixture")
        return self.git("rev-parse", "HEAD")

    def event(self, head, base=None):
        return {"pull_request": {"base": {"sha": base or self.base}, "head": {"sha": head}}}

    def test_recovery_only_runs_full_ci_on_the_exact_main_checkout(self):
        self.write("docs/guide.md", "documentation\n")
        sha = self.commit()
        event = self.repo / "event.json"
        output = self.repo / "output"
        env = dict(os.environ, GITHUB_EVENT_NAME="workflow_dispatch", GITHUB_EVENT_PATH=str(event),
                   GITHUB_OUTPUT=str(output), GITHUB_REPOSITORY="owner/project",
                   GITHUB_REF="refs/heads/main", GITHUB_SHA=sha, GITHUB_WORKFLOW_SHA=sha,
                   GITHUB_WORKFLOW_REF="owner/project/.github/workflows/ci.yml@refs/heads/main")

        def plan(expected, **overrides):
            event.write_text(json.dumps({"inputs": {"expected_sha": expected}}), encoding="utf-8")
            return subprocess.run([sys.executable, str(ROOT / "scripts/ci_acceptance.py"), "plan"],
                                  cwd=self.repo, env=env | overrides, capture_output=True, text=True)

        for expected, overrides in (
            (None, {}), (sha[:8], {}), (sha + "\n", {}), (self.base, {}),
            (sha, {"GITHUB_REF": "refs/heads/topic"}), (sha, {"GITHUB_REF": "refs/tags/main"}),
            (sha, {"GITHUB_REF": "refs/pull/123/merge"}), (sha, {"GITHUB_WORKFLOW_SHA": self.base}),
            (sha, {"GITHUB_WORKFLOW_REF": "owner/project/.github/workflows/other.yml@refs/heads/main"}),
            (sha, {"GITHUB_REPOSITORY": "other/fork"}),
            # The event and workflow agree, but the checked-out tree is a different commit.
            (self.base, {"GITHUB_SHA": self.base, "GITHUB_WORKFLOW_SHA": self.base}),
        ):
            with self.subTest(expected=expected, overrides=overrides):
                self.assertNotEqual(plan(expected, **overrides).returncode, 0)
                self.assertFalse(output.exists())
        result = plan(sha)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(output.read_text(), "acceptance_required=true\n")

    def merge(self, *paths, onto=None):
        """Merges a branch with these files into main and returns its head and the push event."""
        self.git("switch", "-qc", "topic")
        for path in paths:
            self.write(path, "changed\n")
        head = self.commit()
        self.git("switch", "-q", "main")
        if onto:
            self.write(onto, "changed\n")
            self.commit()
        before = self.git("rev-parse", "HEAD")
        self.git("merge", "-q", "--no-ff", "-m", "merge", "topic")
        return head, {"before": before, "after": self.git("rev-parse", "HEAD")}

    def tree(self, commit="HEAD"):
        return self.git("rev-parse", commit + "^{tree}")

    def runs_all(self, event, passed=None, **environment):
        """Whether the push runs every job, when GitHub knows that they passed on the tree ``passed``."""
        environment = {"GITHUB_REF": "refs/heads/main",
                       "GITHUB_SHA": self.git("rev-parse", "HEAD")} | environment
        with mock.patch.dict(os.environ, environment), mock.patch("builtins.print"), \
                mock.patch.object(ci, "passed_on_tree", side_effect=lambda tree: tree == passed):
            return ci.acceptance_required("push", event, self.repo)

    def test_a_tree_that_every_job_passed_on_is_not_repeated(self):
        head, event = self.merge("src/main/java/New.java", "docs/guide.md")
        self.assertFalse(self.runs_all(event, self.tree()))
        self.assertTrue(self.runs_all(event), "GitHub knows no such run")
        for wrong in ({}, event | {"after": head}, event | {"before": "0" * 40}):
            self.assertTrue(self.runs_all(wrong, self.tree()), wrong)
        for environment in ({"GITHUB_REF": "refs/heads/topic"}, {"GITHUB_SHA": head}):
            self.assertTrue(self.runs_all(event, self.tree(), **environment), environment)

    def test_a_tree_that_ci_did_not_see_runs_all(self):
        head, event = self.merge("src/main/java/New.java", onto="src/main/java/Other.java")
        self.assertTrue(self.runs_all(event, self.tree(head)), "main had another commit")
        self.write("src/main/java/New.java", "by hand\n")
        tested = self.tree()
        self.git("add", "--all")
        self.git("commit", "-q", "--amend", "-m", "merge")
        self.assertTrue(self.runs_all(event | {"after": self.git("rev-parse", "HEAD")}, tested))

    def test_what_the_caches_of_main_depend_on_runs_on_main(self):
        for path in ("pom.xml", "mvnw", "mvnw.cmd", ".mvn/wrapper/maven-wrapper.properties",
                     ".github/workflows/ci.yml", ".github/actions/maven-setup/action.yml",
                     "scripts/build_katago_windows.py", "scripts/katago_windows_dependencies.json",
                     "scripts/katago_source_targets.py", "scripts/build_KataGo_extra.py",
                     ".gitattributes", "scripts/.gitattributes", "scripts/ci_acceptance.py"):
            with self.subTest(path=path):
                self.git("reset", "-q", "--hard", self.base)
                self.write(path, "changed\n")
                self.write("src/main/java/New.java", "class New {}\n")
                after = self.commit()
                self.assertTrue(self.runs_all({"before": self.base, "after": after}, self.tree()))

    def test_a_failed_question_to_github_runs_all(self):
        _, event = self.merge("src/main/java/New.java")
        for failure in (OSError("no gh"), subprocess.CalledProcessError(1, "gh"),
                        subprocess.TimeoutExpired("gh", 60), ValueError("not JSON"), KeyError("artifacts")):
            with self.subTest(failure=failure), mock.patch("builtins.print"), \
                    mock.patch.dict(os.environ, {"GITHUB_REF": "refs/heads/main", "GITHUB_SHA": event["after"]}), \
                    mock.patch.object(ci, "passed_on_tree", side_effect=failure):
                self.assertTrue(ci.acceptance_required("push", event, self.repo))

    def test_only_the_record_of_a_successful_ci_run_counts(self):
        tree = self.tree()
        record = {"name": ci.PASSED_TREE + tree, "workflow_run": {"id": 7}}
        run = {"conclusion": "success", "path": ".github/workflows/ci.yml", "head_commit": {"tree_id": tree}}
        ran, skipped = {"conclusion": "success"}, {"conclusion": "skipped"}
        for artifacts, answer, jobs, passed in (
            ([record], run, [ran, ran], True), ([], run, [ran], False),
            ([record | {"name": ci.PASSED_TREE + "0" * 40}], run, [ran], False),
            ([record], run | {"conclusion": "failure"}, [ran], False),
            ([record], run | {"conclusion": None}, [ran], False),
            ([record], run | {"path": ".github/workflows/other.yml"}, [ran], False),
            # A record that its pull request wrote wrongly.
            ([record], run | {"head_commit": {"tree_id": "0" * 40}}, [ran], False),
            ([record], run, [ran, skipped], False), ([record], run, [], False),
        ):
            def gh(command, **_):
                path = command[2].removeprefix("repos/owner/project/actions/")
                answers = {f"artifacts?name={ci.PASSED_TREE}{tree}&per_page=100": {"artifacts": artifacts},
                           "runs/7": answer,
                           "runs/7/jobs?per_page=100": {"total_count": len(jobs), "jobs": jobs}}
                return mock.Mock(stdout=json.dumps(answers[path]))
            with self.subTest(artifacts=artifacts, run=answer, jobs=jobs), \
                    mock.patch.dict(os.environ, {"GITHUB_REPOSITORY": "owner/project"}), \
                    mock.patch.object(ci.subprocess, "run", side_effect=gh):
                self.assertEqual(ci.passed_on_tree(tree), passed)
        # Jobs beyond the first page are not known to have passed.
        answers = iter(({"artifacts": [record]}, run, {"total_count": 101, "jobs": [ran] * 100}))
        with mock.patch.dict(os.environ, {"GITHUB_REPOSITORY": "owner/project"}), \
                mock.patch.object(ci.subprocess, "run",
                                  side_effect=lambda *_, **__: mock.Mock(stdout=json.dumps(next(answers)))):
            self.assertFalse(ci.passed_on_tree(tree))

    def test_documentation_commit_skips(self):
        self.write("docs/한국어 문서.md", "documentation\n")
        self.assertFalse(ci.acceptance_required("pull_request", self.event(self.commit()), self.repo))

    def test_performance_records_with_prose_skip(self):
        self.write("docs/performance/2026-11/results.csv", "case,seconds\nfull,10\n")
        self.write("docs/performance/2026-11/summary.json", '{"seconds":10}\n')
        self.write("docs/performance/2026-11/README.md", "Measured records\n")
        self.assertFalse(ci.acceptance_required("pull_request", self.event(self.commit()), self.repo))

    def test_deleted_code_requires_acceptance(self):
        (self.repo / "src/main/java/Old.java").unlink()
        self.assertTrue(ci.acceptance_required("pull_request", self.event(self.commit()), self.repo))

    def test_rename_from_code_into_documentation_cannot_skip(self):
        (self.repo / "docs").mkdir()
        self.git("mv", "src/main/java/Old.java", "docs/Old.md")
        event = self.event(self.commit())
        self.assertEqual(set(ci.changed_paths(event, self.repo)), {"src/main/java/Old.java", "docs/Old.md"})
        self.assertTrue(ci.acceptance_required("pull_request", event, self.repo))

    def test_rename_from_code_into_performance_records_cannot_skip(self):
        (self.repo / "docs/performance").mkdir(parents=True)
        self.git("mv", "src/main/java/Old.java", "docs/performance/old.json")
        event = self.event(self.commit())
        self.assertEqual(set(ci.changed_paths(event, self.repo)), {
            "src/main/java/Old.java", "docs/performance/old.json",
        })
        self.assertTrue(ci.acceptance_required("pull_request", event, self.repo))

    def test_rename_from_performance_records_into_unknown_data_cannot_skip(self):
        self.write("docs/performance/results.csv", "case,seconds\nfull,10\n")
        base = self.commit()
        (self.repo / "data").mkdir()
        self.git("mv", "docs/performance/results.csv", "data/results.csv")
        event = self.event(self.commit(), base=base)
        self.assertEqual(set(ci.changed_paths(event, self.repo)), {
            "docs/performance/results.csv", "data/results.csv",
        })
        self.assertTrue(ci.acceptance_required("pull_request", event, self.repo))

    def test_code_after_more_than_300_documentation_paths_is_not_truncated(self):
        for index in range(350):
            self.write(f"docs/{index:03}.md", "docs\n")
        self.write("src/main/resources/katago-assets.json", "{}\n")
        event = self.event(self.commit())
        self.assertEqual(len(ci.changed_paths(event, self.repo)), 351)
        self.assertTrue(ci.acceptance_required("pull_request", event, self.repo))

    def test_three_dot_excludes_unrelated_base_only_changes(self):
        self.git("checkout", "-qb", "topic")
        self.write("docs/new.md", "docs\n")
        head = self.commit()
        self.git("checkout", "-q", "main")
        self.write("src/main/java/BaseOnly.java", "class BaseOnly {}\n")
        base = self.commit()
        self.assertEqual(ci.changed_paths(self.event(head, base), self.repo), ["docs/new.md"])

    def test_missing_commit_raises_instead_of_creating_a_skip_plan(self):
        with self.assertRaises(subprocess.CalledProcessError):
            ci.acceptance_required("pull_request", self.event("f" * 40), self.repo)


class CliTest(unittest.TestCase):
    def run_cli(self, command, **values):
        environment = dict(os.environ, **values)
        return subprocess.run([sys.executable, str(ROOT / "scripts/ci_acceptance.py"), command],
                              cwd=ROOT, env=environment, capture_output=True, text=True)

    def test_gate_exit_codes_and_the_tree_that_every_job_passed_on(self):
        tree = subprocess.run(["git", "rev-parse", "HEAD^{tree}"], cwd=ROOT, check=True,
                              capture_output=True, text=True).stdout.strip()
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "output"
            def check(needs):
                output.unlink(missing_ok=True)
                code = self.run_cli("check", NEEDS_JSON=needs, GITHUB_OUTPUT=str(output)).returncode
                return code == 0, output.read_text() if output.exists() else ""
            self.assertEqual(check(json.dumps(results())), (True, f"passed_tree={tree}\n"))
            # The jobs did not run for a document change, so no push may refer to it.
            self.assertEqual(check(json.dumps(results("false", "skipped"))), (True, ""))
            for payload in (results("true", "skipped"), results("true", "failure"), {}, [], None):
                with self.subTest(payload=payload):
                    self.assertEqual(check(json.dumps(payload)), (False, ""))
            self.assertEqual(check("not json"), (False, ""))
            # The record only saves a repeat on main: without it the check still tells how the jobs ended.
            for needs, code in ((results(), 0), (results("true", "failure"), 1)):
                run = self.run_cli("check", NEEDS_JSON=json.dumps(needs), GITHUB_OUTPUT=directory)
                self.assertEqual(run.returncode, code, run.stderr)

    def test_plan_writes_one_boolean_output(self):
        with tempfile.TemporaryDirectory() as directory:
            event = Path(directory) / "event.json"
            output = Path(directory) / "output"
            event.write_text("{}", encoding="utf-8")
            result = self.run_cli("plan", GITHUB_EVENT_NAME="push", GITHUB_EVENT_PATH=str(event),
                                  GITHUB_OUTPUT=str(output))
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(output.read_text(), "acceptance_required=true\n")

    def test_failed_plan_does_not_emit_false(self):
        with tempfile.TemporaryDirectory() as directory:
            event = Path(directory) / "event.json"
            output = Path(directory) / "output"
            event.write_text("{}", encoding="utf-8")
            result = self.run_cli("plan", GITHUB_EVENT_NAME="pull_request", GITHUB_EVENT_PATH=str(event),
                                  GITHUB_OUTPUT=str(output))
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(output.exists())


class WorkflowContractTest(unittest.TestCase):
    def test_native_cache_cannot_skip_fresh_audit_or_real_acceptance(self):
        text = (WORKFLOWS / "move-focus-acceptance.yml").read_text()
        steps = dict(re.findall(r"^      - name: ([^\n]+)\n(.*?)(?=^      - |\Z)", text,
                                re.M | re.S))
        build = steps["Build the pinned CPU engine on a cache miss"]
        self.assertIn("if: steps.native-cache.outputs.cache-hit != 'true'", build)
        self.assertIn("Remove-Item -LiteralPath $path -Recurse -Force -ErrorAction Stop", build)
        self.assertIn("--target windows-cpu", build)
        audit = steps["Audit and package the pinned CPU engine"]
        self.assertIn("python scripts/package_katago_source_windows.py", audit)
        self.assertIn("if ($LASTEXITCODE -ne 0)", audit)
        native = steps["Exercise the real native application with the real engine"]
        self.assertIn("MoveFocusNativeAcceptanceIT,EngineGameParametersAcceptanceIT", native)
        self.assertIn("$report.testsuite.tests -ne 1", native)
        self.assertIn("$parameters.testsuite.tests -ne 2", native)
        for step in (audit, native):
            self.assertNotRegex(step, r"(?m)^        if:")
            self.assertNotIn("continue-on-error", step)
        self.assertLess(text.index("Restore pinned CPU build outputs"),
                        text.index("Build the pinned CPU engine on a cache miss"))
        self.assertLess(text.index("Build the pinned CPU engine on a cache miss"),
                        text.index("Audit and package the pinned CPU engine"))
        self.assertLess(text.index("Audit and package the pinned CPU engine"),
                        text.index("Exercise the real native application with the real engine"))

    def test_native_acceptance_exercises_the_shipped_fork_engine_source(self):
        # The native job builds a CPU engine from the fork commit that the Windows CUDA packages
        # ship, so KG-next's fork-only GTP contracts are tested against the engine users receive.
        text = (WORKFLOWS / "move-focus-acceptance.yml").read_text()
        commits = re.findall(r"(?m)^      KATAGO_PARAMETER_COMMIT: ([0-9a-f]{40})$", text)
        self.assertEqual(1, len(commits))
        catalog = json.loads((ROOT / "src/main/resources/katago-assets.json").read_text(encoding="utf-8"))
        shipped = {catalog["assets"][target]["katagoSourceCommit"]
                   for target in ("windows-nvidia", "windows-nvidia-cuda13")}
        self.assertEqual({commits[0]}, shipped)
        native = (ROOT / "src/test/java/featurecat/lizzie/gui/MoveFocusNativeAcceptanceIT.java").read_text(
            encoding="utf-8")
        self.assertEqual(commits, re.findall(r'private static final String SOURCE = "([0-9a-f]{40})";', native))

    def test_native_cache_identity_covers_source_toolchain_and_build_definition(self):
        text = (WORKFLOWS / "move-focus-acceptance.yml").read_text()
        inputs = text.split("      - name: Identify native build inputs\n", 1)[1].split("      - name:", 1)[0]
        self.assertIn("check_source(Path('upstream-katago'), os.environ['KATAGO_PARAMETER_COMMIT'])", inputs)
        for name in ("KATAGO_PARAMETER_REPOSITORY", "ImageVersion", "RUNNER_ARCH", "RUNNER_TEMP",
                     "GITHUB_WORKSPACE", "VCToolsVersion", "WindowsSDKVersion", "INCLUDE", "LIB",
                     "cl.exe", "link.exe", "rc.exe", "cmake.exe", "ninja.exe"):
            self.assertIn(f"'{name}'", inputs)
        self.assertIn("hashlib.file_digest(handle, 'sha256')", inputs)
        key = re.search(r"(?m)^          key: (.*)$", text).group(1)
        for value in ("env.KATAGO_PARAMETER_COMMIT", "steps.native-inputs.outputs.toolchain",
                      ".github/workflows/move-focus-acceptance.yml", "scripts/build_katago*.py",
                      "scripts/katago_windows_dependencies.json", "scripts/katago_source_targets.py"):
            self.assertIn(value, key)
        cache = text.split("      - name: Restore pinned CPU build outputs\n", 1)[1].split("      - name:", 1)[0]
        self.assertNotIn("restore-keys:", cache)
        self.assertNotIn("focus-engine", cache)
        self.assertNotIn("surefire-reports", cache)
        self.assertIn("/focus-sdk/prefix", cache)
        self.assertIn("/focus-build/katago.exe", cache)
        self.assertIn("/focus-build/source-build.json", cache)
        self.assertNotIn("/focus-build\n", cache)

    def test_desktop_job_covers_one_full_pass_and_two_race_repeats_with_overhead(self):
        text = (WORKFLOWS / "ci.yml").read_text()
        job = re.search(r"^  desktop-smoke:\n(.*?)(?=^  [a-z0-9-]+:|\Z)",
                        text, re.M | re.S).group(1)
        job_minutes = int(re.search(r"^    timeout-minutes: (\d+)$", job, re.M).group(1))
        steps = dict(re.findall(r"^      - name: ([^\n]+)\n(.*?)(?=^      - |\Z)", job,
                                re.M | re.S))
        step_minutes = [
            int(re.search(r"^        timeout-minutes: (\d+)$", steps[name], re.M).group(1))
            for name in ("Compile desktop smoke tests", "Run Linux desktop smoke verification")
        ]
        self.assertGreater(job_minutes, sum(step_minutes), "reserve time for setup and artifacts too")
        execution = steps["Run Linux desktop smoke verification"]
        before_repeats, repeats = execution.split("for attempt in $RACE_REPEATS; do", 1)
        self.assertIn("--profile portable --group desktop --part ${{ matrix.part }} --require-clean", before_repeats)
        self.assertNotIn("--group desktop ", repeats)
        self.assertIn("          RACE_REPEATS: ${{ matrix.race-repeats }}\n", before_repeats)
        self.assertEqual({"races": "1 2", "rest": "''"},
                         dict(re.findall(r"- part: (\w+)\n +race-repeats: (.+)\n", job)))
        self.assertIn("--profile portable --group desktop-races --require-clean", repeats)
        self.assertIn('mv target/desktop-smoke/races "target/desktop-smoke/races-$attempt"', repeats)
        self.assertIn("bash -euo pipefail", execution)
        self.assertNotIn("continue-on-error", job)

    def test_split_jobs_run_every_part_once_and_keep_their_artifacts_apart(self):
        # A part missing here would drop its tests while ci-required still passed.
        text = (WORKFLOWS / "ci.yml").read_text(encoding="utf-8")
        jobs = dict(re.findall(r"^  ([a-z0-9-]+):\n(.*?)(?=^  [a-z0-9-]+:|\Z)", text, re.M | re.S))
        for name, group in (("java-linux", "java"), ("java-windows", "java"), ("desktop-smoke", "desktop")):
            with self.subTest(job=name):
                job = jobs[name]
                self.assertEqual(list(GROUP_PARTS[group]), re.findall(r"(?m)^          - part: (\S+)$", job))
                self.assertIn("      fail-fast: false\n", job)
                self.assertNotRegex(job, r"(?m)^\s+exclude:")
                artifacts = re.findall(r"uses: actions/upload-artifact@.*?\n          name: ([^\n]+)\n", job, re.S)
                self.assertTrue(artifacts)
                for artifact in artifacts:
                    self.assertTrue(artifact.endswith("-${{ matrix.part }}"), artifact)
        self.assertIn("--group java --part ${{ matrix.part }} --require-clean", jobs["java-linux"])
        self.assertIn("run_windows_ci_diagnostics.ps1 -Part ${{ matrix.part }}\n", jobs["java-windows"])
        supervisor = (ROOT / "scripts" / "run_windows_ci_diagnostics.ps1").read_text(encoding="utf-8")
        self.assertIn("[ValidateSet('all', " + ", ".join(f"'{part}'" for part in GROUP_PARTS["java"]) + ")]",
                      supervisor)
        self.assertRegex(supervisor, r"'java'\s+'--part'\s+\$Part\s+'--require-clean'")

    def test_failed_java_jobs_keep_junit_reports(self):
        # A failed case is named in the job log; its stack trace and output are only in the reports.
        text = (WORKFLOWS / "ci.yml").read_text()
        jobs = dict(re.findall(r"^  ([a-z0-9-]+):\n(.*?)(?=^  [a-z0-9-]+:|\Z)", text,
                               re.M | re.S))
        for name, condition in (("java-linux", "failure()"), ("java-windows", "always()")):
            with self.subTest(job=name):
                steps = re.findall(r"^      - (?:name: [^\n]+\n)?(.*?)(?=^      - |\Z)", jobs[name],
                                   re.M | re.S)
                uploads = [step for step in steps
                           if "uses: actions/upload-artifact@" in step
                           and "target/surefire-reports" in step
                           and "target/failsafe-reports" in step]
                self.assertEqual(1, len(uploads), "upload the surefire and failsafe reports once")
                self.assertIn(f"if: {condition}", uploads[0])
                if condition == "failure()":
                    # failure() sees only the steps before it, the coverage upload included.
                    self.assertEqual(steps[-1], uploads[0], "upload the reports after every other step")
        windows = jobs["java-windows"]
        self.assertIn("run: ./scripts/run_windows_ci_diagnostics.ps1 -Part ${{ matrix.part }}\n", windows)
        supervisor = (ROOT / "scripts" / "run_windows_ci_diagnostics.ps1").read_text(encoding="utf-8")
        self.assertIn("[string[]]$JunitReportDirectories = @('target/surefire-reports', "
                      "'target/failsafe-reports')", supervisor)

    def test_macos_job_keeps_native_execution_evidence_and_release_cache_seed(self):
        job = (WORKFLOWS / "macos-check.yml").read_text().split("\n  native-clipboard-macos:\n", 1)[1]
        self.assertIn("runs-on: macos-latest", job)
        self.assertIn("python3 scripts/run_local_ci.py --profile portable --group native-clipboard", job)
        self.assertIn("--require-clean --summary-dir target/local-ci/native-clipboard", job)
        self.assertIn("target/native-clipboard", job)
        self.assertIn("if: always()", job)
        # No gate waits for this job, so its failure must fail the run that a release checks.
        self.assertNotIn("continue-on-error", job)
        # The macOS release starts from this cache, so it is saved after the release's package step.
        self.assertLess(job.index("./mvnw -B -DskipTests package"),
                        job.index("uses: ./.github/actions/maven-cache-save"))

    def test_only_the_separate_check_and_macos_releases_wait_for_a_macos_runner(self):
        # GitHub often assigns no macOS runner. In CI that turned runs red whose other jobs passed.
        waiting = {path.name for path in WORKFLOWS.glob("*.yml")
                   if re.search(r"(?m)^\s*(?:- )?(?:runs-on|runner|os):.*macos", path.read_text(encoding="utf-8"))}
        self.assertEqual(waiting, {"macos-check.yml", "build-macos-arm64-release.yml", "katago-source-macos.yml"})
        for name in waiting:
            text = (WORKFLOWS / name).read_text(encoding="utf-8")
            triggers = text.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
            events = set(re.findall(r"(?m)^  (\w+):", triggers))
            with self.subTest(workflow=name):
                self.assertEqual(events, {"workflow_dispatch"} | ({"schedule"} if name == "macos-check.yml" else set()))

    @unittest.skipIf(os.name == "nt", "the plan job runs on Linux")
    def test_macos_schedule_skips_only_a_commit_that_passed_on_main(self):
        text = (WORKFLOWS / "macos-check.yml").read_text(encoding="utf-8")
        plan, job = text.split("\n  native-clipboard-macos:\n", 1)
        self.assertIn("    needs: plan\n    if: ${{ needs.plan.outputs.needed == 'true' }}\n", job)
        script = textwrap.dedent(plan.split("        run: |\n", 1)[1])
        self.assertIn("    permissions:\n      actions: read\n", plan)
        # Answers as GitHub does after --jq: the runs on main at this commit, then the names of the
        # jobs that passed in each. RUNS and JOBS_<run id> set the answers; "fail" is an API error.
        # Without --paginate only the first 100 lines come back, as from a page of 100.
        gh = r"""#!/bin/bash
case "$2" in
  *"/workflows/macos-check.yml/runs?branch=main&head_sha=$GITHUB_SHA&"*) answer=$RUNS ;;
  */actions/runs/*/jobs\?filter=all*) run=${2#*/actions/runs/}; name=JOBS_${run%%/*}; answer=${!name} ;;
  *) answer=fail ;;
esac
[ "$answer" != fail ] || exit 1
[[ " $* " == *" --paginate "* ]] || answer=$(head -n 100 <<< "$answer")
printf '%s' "$answer"
"""
        passed = "plan\nnative-clipboard-macos"
        for event, answers, needed in (
            # Also when a tag or another branch passed at this commit: that is no run on main.
            ("schedule", {"RUNS": ""}, "true"),
            ("schedule", {"RUNS": "1", "JOBS_1": "plan"}, "true"),
            ("schedule", {"RUNS": "2\n1", "JOBS_1": passed, "JOBS_2": "plan"}, "false"),
            ("schedule", {"RUNS": "\n".join(map(str, range(101, 0, -1))), "JOBS_1": passed}, "false"),
            ("schedule", {"RUNS": "fail"}, None),
            ("schedule", {"RUNS": "2\n1", "JOBS_1": "plan", "JOBS_2": "fail"}, None),
            ("workflow_dispatch", {"RUNS": "1", "JOBS_1": passed}, "true"),
        ):
            with self.subTest(event=event, answers=answers), tempfile.TemporaryDirectory() as directory:
                fake, output = Path(directory, "gh"), Path(directory, "output")
                fake.write_text(gh)
                fake.chmod(0o755)
                output.touch()
                result = subprocess.run(
                    ["bash", "-e", "-c", script], capture_output=True, text=True, timeout=30,
                    env={**os.environ, **answers, "PATH": f"{directory}{os.pathsep}{os.environ['PATH']}",
                         "GITHUB_EVENT_NAME": event, "GITHUB_REPOSITORY": "owner/repo", "GITHUB_REF_NAME": "main",
                         "GITHUB_SHA": "a" * 40, "GITHUB_OUTPUT": str(output)})
                self.assertEqual(result.returncode == 0, needed is not None, result.stderr)
                self.assertEqual(output.read_text(), f"needed={needed}\n" if needed else "")

    def test_aggregate_is_always_scheduled_and_depends_on_every_gated_job(self):
        text = (WORKFLOWS / "ci.yml").read_text()
        jobs = set(re.findall(r"^  ([a-z0-9-]+):$", text.split("\njobs:\n", 1)[1], re.M))
        gate = text.split("\n  ci-required:\n", 1)[1]
        self.assertIn("if: ${{ always() }}", gate)
        dependencies = set(re.search(r"needs: \[([^\]]+)\]", gate).group(1).split(", "))
        self.assertEqual(dependencies, jobs - {"ci-required"})
        self.assertEqual(dependencies, {"repository-checks", *ci.EXECUTION_JOBS})
        self.assertIn("NEEDS_JSON: ${{ toJSON(needs) }}", gate)
        self.assertIn("python3 scripts/ci_acceptance.py check", gate)

    def test_the_gate_records_the_tree_only_after_every_job_passed(self):
        gate = (WORKFLOWS / "ci.yml").read_text().split("\n  ci-required:\n", 1)[1]
        check, record = gate.split("        run: python3 scripts/ci_acceptance.py check\n", 1)
        self.assertIn("        id: required\n", check)
        self.assertIn("        if: ${{ steps.required.outputs.passed_tree }}\n", record)
        self.assertIn(f"          name: {ci.PASSED_TREE}${{{{ steps.required.outputs.passed_tree }}}}\n", record)
        # Without the record main runs everything, so it must not fail the required check.
        self.assertIn("        continue-on-error: true\n        timeout-minutes: 2\n", record)
        self.assertNotIn("continue-on-error", check)

    def test_a_change_to_a_file_in_a_cache_key_runs_on_main(self):
        files = [*WORKFLOWS.glob("*.yml"), *(ROOT / ".github/actions").rglob("action.yml")]
        called = {"ci.yml", *WORKFLOW_FILES.values(), "action.yml"}
        keys = {name for file in files if file.name in called
                for arguments in re.findall(r"hashFiles\(([^)]*)\)", file.read_text(encoding="utf-8"))
                for name in re.findall(r"'([^']+)'", arguments)}
        self.assertIn("pom.xml", keys)
        for name in keys:
            with self.subTest(file=name):
                self.assertTrue(any(ci.fnmatchcase(name, pattern) for pattern in ci.MAIN_RUN_PATHS))

    def test_only_execution_jobs_are_conditional_on_the_repository_plan(self):
        text = (WORKFLOWS / "ci.yml").read_text()
        jobs = dict(re.findall(r"^  ([a-z0-9-]+):\n(.*?)(?=^  [a-z0-9-]+:|\Z)", text,
                               re.M | re.S))
        repository = jobs["repository-checks"]
        self.assertNotRegex(repository, r"(?m)^    (?:if|needs):")
        self.assertIn("python3 scripts/ci_acceptance.py plan", repository)
        # The plan asks GitHub for the pull request's run.
        self.assertIn("    permissions:\n      actions: read\n      contents: read\n", repository)
        self.assertIn("          GH_TOKEN: ${{ github.token }}\n", repository)
        self.assertIn("--profile portable --group repository --require-clean", repository)
        for name in ci.EXECUTION_JOBS:
            with self.subTest(job=name):
                self.assertRegex(jobs[name], r"(?m)^    needs: repository-checks$")
                self.assertIn("    if: ${{ needs.repository-checks.outputs.acceptance_required == 'true' }}\n",
                              jobs[name])
                self.assertNotIn("continue-on-error", jobs[name])

    def test_top_level_ci_is_unfiltered_and_covers_merge_queue(self):
        text = (WORKFLOWS / "ci.yml").read_text()
        triggers = text.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
        self.assertIn("  pull_request:\n", triggers)
        self.assertIn("  merge_group:\n", triggers)
        self.assertIn("  workflow_dispatch:\n    inputs:\n      expected_sha:\n", triggers)
        dispatch = triggers.split("      expected_sha:\n", 1)[1]
        self.assertIn("        required: true", dispatch)
        self.assertIn("        type: string", dispatch)
        # A main push that repeats nothing must not cancel an earlier one that runs everything.
        self.assertIn("github.event_name != 'pull_request' && github.run_id || github.ref", text)
        self.assertNotIn("paths:", triggers)
        self.assertNotIn("paths-ignore:", triggers)
        self.assertNotIn("pull_request_target", triggers)
        self.assertIn("fetch-depth: 0", text)
        jobs = dict(re.findall(r"^  ([a-z0-9-]+):\n(.*?)(?=^  [a-z0-9-]+:|\Z)", text,
                               re.M | re.S))
        for name in ("repository-checks", "windows-script-tests"):
            with self.subTest(job=name):
                self.assertIn("-m unittest discover -s scripts -p test_ci_acceptance.py", jobs[name])

    def test_reusable_calls_match_the_gate_and_have_no_duplicate_pr_trigger(self):
        text = (WORKFLOWS / "ci.yml").read_text()
        for job, name in WORKFLOW_FILES.items():
            with self.subTest(job=job):
                call = text.split(f"\n  {job}:\n", 1)[1].split("\n\n", 1)[0]
                self.assertIn("needs: repository-checks", call)
                self.assertIn("if: ${{ needs.repository-checks.outputs.acceptance_required == 'true' }}", call)
                self.assertIn(f"uses: ./.github/workflows/{name}", call)
                self.assertNotIn("continue-on-error", call)
                child = (WORKFLOWS / name).read_text()
                triggers = child.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
                self.assertEqual(triggers.strip(), "workflow_call:\n  workflow_dispatch:")
                # Called jobs inherit the caller's context. Each CI run on main gets its own
                # child's group; pull requests and direct dispatch keep their event/ref key.
                self.assertIn(
                    "${{ github.event_name }}-${{ github.event_name != 'pull_request' "
                    "&& github.workflow == 'CI' && github.run_id || github.ref }}",
                    child,
                )
                self.assertIn("contents: read", child)
                self.assertNotIn("secrets: inherit", text)
                self.assertNotIn("continue-on-error", child)

    def test_ruleset_requires_the_existing_app_owned_check_on_latest_main(self):
        ruleset = json.loads((ROOT / ".github/rulesets/main-ci.json").read_text())
        self.assertEqual(ruleset["target"], "branch")
        self.assertEqual(ruleset["enforcement"], "active")
        self.assertEqual(ruleset["bypass_actors"], [])
        self.assertEqual(ruleset["conditions"]["ref_name"], {"include": ["refs/heads/main"], "exclude": []})
        self.assertEqual(len(ruleset["rules"]), 2)
        pr_rule, rule = ruleset["rules"]
        self.assertEqual(pr_rule["type"], "pull_request")
        self.assertEqual(pr_rule["parameters"]["required_approving_review_count"], 0)
        self.assertFalse(pr_rule["parameters"]["require_code_owner_review"])
        self.assertEqual(rule["type"], "required_status_checks")
        self.assertTrue(rule["parameters"]["strict_required_status_checks_policy"])
        self.assertFalse(rule["parameters"]["do_not_enforce_on_create"])
        self.assertEqual(rule["parameters"]["required_status_checks"],
                         [{"context": "ci-required", "integration_id": 15368}])


if __name__ == "__main__":
    unittest.main()
