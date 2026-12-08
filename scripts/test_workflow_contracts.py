#!/usr/bin/env python3
"""Contract tests for the CI and KG-next release workflows."""

from __future__ import annotations

import ast
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import textwrap
import unittest


ROOT = Path(__file__).resolve().parents[1]


class ReleaseWorkflowResilienceTest(unittest.TestCase):
    def display_dependency_steps(self):
        common_packages = ["xvfb", "xauth", "fonts-dejavu-core", "fonts-noto-cjk"]
        cases = (
            ("ci.yml", "Install display and font dependencies",
             ["xvfb", "xauth", "openbox", "x11-utils", "fonts-dejavu-core",
              "fonts-noto-cjk", "fonts-thai-tlwg"]),
            ("ci.yml", "Install Linux display dependencies", [*common_packages, "fonts-thai-tlwg"]),
            ("acceptance-integration.yml", "Install isolated display dependencies",
             common_packages),
            ("fox-search.yml", "Install Linux display dependencies", common_packages),
        )
        for filename, name, packages in cases:
            workflow = (
                ROOT / ".github/workflows" / filename
            ).read_text(encoding="utf-8")
            marker = f"      - name: {name}\n"
            self.assertEqual(1, workflow.count(marker), name)
            step = workflow.split(marker, 1)[1].split("\n      - ", 1)[0]
            run = textwrap.dedent(step.split("        run: |\n", 1)[1])
            commands = [line.split() for line in run.replace("\\\n", " ").splitlines()
                        if line.strip() and not line.lstrip().startswith("#")]
            yield name, step, commands, packages

    def test_linux_display_installs_use_the_bounded_existing_mirror_helper(self):
        for name, step, commands, packages in self.display_dependency_steps():
            with self.subTest(step=name):
                self.assertNotIn("continue-on-error", step)
                helper = ["sudo", "--preserve-env=GITHUB_ACTIONS,RUNNER_ENVIRONMENT,RUNNER_OS,RUNNER_ARCH",
                          "python3", "scripts/prefer_ubuntu_apt_mirror.py"]
                expected = [[*helper, "--install", *packages]]
                self.assertEqual(expected, commands)

    def test_linux_display_installs_preserve_the_complete_dependency_lists(self):
        for name, _step, commands, packages in self.display_dependency_steps():
            with self.subTest(step=name):
                install_arg = "--install"
                installs = [command for command in commands if install_arg in command]
                self.assertEqual(1, len(installs))
                arguments = installs[0][installs[0].index(install_arg) + 1:]
                self.assertEqual(packages, arguments)

    def test_fox_preparation_is_bounded_and_helper_changes_trigger_both_platforms(self):
        workflow = (
            ROOT / ".github/workflows/fox-search.yml"
        ).read_text(encoding="utf-8")
        from scripts.ci_acceptance import documentation_only
        self.assertIn("  workflow_call:\n", workflow)
        for path in (
            "scripts/prefer_ubuntu_apt_mirror.py",
            "scripts/test_prefer_ubuntu_apt_mirror.py",
            "scripts/test_workflow_contracts.py",
        ):
            self.assertFalse(documentation_only([path]), path)
        step = workflow.split("      - name: Install Linux display dependencies\n", 1)[1]
        step = step.split("\n      - ", 1)[0]
        self.assertIn("        if: ${{ runner.os == 'Linux' }}", step)
        self.assertIn("        timeout-minutes: 5\n", step)
        self.assertIn("    timeout-minutes: 15\n", workflow)
        self.assertIn("        os: [ubuntu-latest, windows-latest]", workflow)
        self.assertEqual(2, workflow.count("-Dlizzie.desktop.required=true"))
        self.assertIn("Fox keyboard traversal probe did not execute successfully", workflow)
        self.assertNotIn("continue-on-error", workflow)

    def test_mirror_preference_keeps_native_execution(self):
        root = ROOT
        ci = (root / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        acceptance = (root / ".github/workflows/acceptance-integration.yml").read_text(encoding="utf-8")
        for required in (
            "--profile portable --group desktop --require-clean",
            "--profile ${{ matrix.profile }} --group engine-process --require-clean",
        ):
            self.assertIn(required, ci)
        self.assertIn("'--scenario', 'sgf-ui', '--scenario', 'real-cpu-engine'", acceptance)
        from scripts import run_local_ci
        self.assertIn("scripts.test_prefer_ubuntu_apt_mirror", run_local_ci.UNITTEST_MODULES)

    def test_analysis_ui_gate_requires_the_real_cases_and_rejects_missing_or_skipped_results(self):
        from scripts import run_local_ci

        root = ROOT
        ci = (root / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        job = ci.split("  desktop-smoke:\n", 1)[1].split("\n  native-clipboard-macos:", 1)[0]
        self.assertIn("-screen 0 3840x2160x24", job)
        self.assertIn("--profile portable --group desktop --require-clean", job)
        self.assertIn("target/provenance-ui", job)
        step, = run_local_ci.build_steps("portable", "mvn", None, None, "desktop")
        self.assertIn("-Djava.awt.headless=false", step.command)
        self.assertIn("-Dlizzie.desktop.required=true", step.command)
        selected = next(arg.removeprefix("-Dtest=") for arg in step.command if arg.startswith("-Dtest="))
        self.assertIn("WholeGameAnalysisDialogLayoutTest", selected.split(","))
        self.assertIn("if: always()", job)
        self.assertNotIn("continue-on-error", job)
        source = (root / "src/test/java/featurecat/lizzie/gui/WholeGameAnalysisDialogLayoutTest.java").read_text(encoding="utf-8")
        methods = re.findall(r"(?m)^  void (\w+)\(", source)
        self.assertTrue(methods)
        classname = "featurecat.lizzie.gui.WholeGameAnalysisDialogLayoutTest"
        expected = {(classname, method) for method in methods}
        required = tuple(case for case in run_local_ci.DESKTOP_REQUIRED_TESTS if case[0] == classname)
        self.assertEqual(expected, set(required))
        self.assertNotIn(classname, run_local_ci.DESKTOP_RACE_TESTS)
        collector = run_local_ci.collect_junit_summary
        with tempfile.TemporaryDirectory() as temporary:
            report_root = Path(temporary)
            reports = report_root / "surefire-reports"
            reports.mkdir()
            report = reports / "TEST-analysis-ui.xml"

            for status in ("passed", "skipped", "failure", "error", "missing", "absent-report"):
                with self.subTest(status=status):
                    cases = []
                    for index, method in enumerate(methods):
                        if index == 0 and status == "missing":
                            continue
                        outcome = f"<{status}/>" if index == 0 and status in {"skipped", "failure", "error"} else ""
                        cases.append(f'<testcase classname="{classname}" name="{method}">{outcome}</testcase>')
                    report.write_text(
                        f'<testsuite tests="{len(cases)}">' + "".join(cases) + "</testsuite>",
                        encoding="utf-8",
                    )
                    if status == "absent-report":
                        report.unlink()
                    if status == "passed":
                        collector(report_root, required)
                    else:
                        with self.assertRaises(run_local_ci.RequiredJunitExecutionError):
                            collector(report_root, required)

    def select_ci_archive(self, releases):
        workflow = (
            ROOT / ".github/workflows/acceptance-integration.yml"
        ).read_text(encoding="utf-8")
        inline = workflow.split("python3 -I - <<'PY'\n", 1)[1].split("          PY", 1)[0]
        tree = ast.parse(textwrap.dedent(inline))
        selector = next(node for node in tree.body if isinstance(node, ast.FunctionDef)
                        and node.name == "select_archive_tag")
        namespace = {"re": re}
        exec(compile(ast.Module(body=[selector], type_ignores=[]), "ci-archive-selector", "exec"), namespace)
        return namespace["select_archive_tag"](
            releases, "next-2026-09-26.2", "katago-source-47aadc08518b-linux-cpu.zip", 42, "a" * 64)

    def ci_release(self, tag="next-2026-09-26.1", draft=False, **asset_overrides):
        asset = {"name": "katago-source-47aadc08518b-linux-cpu.zip", "size": 42,
                 "digest": "sha256:" + "a" * 64, "state": "uploaded"}
        asset.update(asset_overrides)
        return {"tag_name": tag, "draft": draft, "assets": [asset]}

    def test_ci_bootstraps_uncreated_release_only_with_identical_public_archive(self):
        self.assertEqual("next-2026-09-26.1", self.select_ci_archive([self.ci_release()]))

    def test_ci_prefers_requested_tag_when_exact_archive_is_ready(self):
        self.assertEqual("next-2026-09-26.2", self.select_ci_archive([
            self.ci_release(), self.ci_release("next-2026-09-26.2", draft=True)]))

    def test_ci_rejects_mismatched_requested_archive_even_with_valid_other_copy(self):
        with self.assertRaisesRegex(SystemExit, "mismatched"):
            self.select_ci_archive([self.ci_release(),
                                    self.ci_release("next-2026-09-26.2", digest="sha256:" + "b" * 64)])

    def test_ci_rejects_nonidentical_or_incomplete_archives(self):
        for overrides in ({"size": 43}, {"digest": "sha256:" + "b" * 64},
                          {"state": "new"}, {"name": "katago-source-000000000000-linux-cpu.zip"}):
            with self.subTest(overrides=overrides), self.assertRaisesRegex(SystemExit, "exact pinned"):
                self.select_ci_archive([self.ci_release(**overrides)])

    def test_ci_does_not_bootstrap_from_other_drafts_or_invalid_tags(self):
        for release in (self.ci_release(draft=True), self.ci_release("--unsafe")):
            with self.subTest(release=release), self.assertRaisesRegex(SystemExit, "exact pinned"):
                self.select_ci_archive([release])

    def test_ci_rejects_duplicate_asset_name_in_requested_release(self):
        release = self.ci_release("next-2026-09-26.2", draft=True)
        release["assets"] *= 2
        with self.assertRaisesRegex(SystemExit, "mismatched"):
            self.select_ci_archive([release])

    def test_ci_rejects_absent_or_invalid_inventory(self):
        for inventory in ([], {}):
            with self.subTest(inventory=inventory), self.assertRaises(SystemExit):
                self.select_ci_archive(inventory)

    def test_draft_download_privilege_is_isolated_from_native_test_execution(self) -> None:
        workflow = (
            ROOT / ".github/workflows/acceptance-integration.yml"
        ).read_text(encoding="utf-8")
        prepare, execute = workflow.split("  linux-sgf-cpu:", 1)
        self.assertIn("persist-credentials: false", prepare)
        self.assertIn("python3 -I -", prepare)
        self.assertNotIn("python3 scripts/", prepare)
        self.assertIn("hashlib.file_digest", prepare)
        self.assertIn("EXPECTED_REPOSITORY: wimi321/lizzieyzy-next", prepare)
        self.assertNotIn("EXPECTED_REPOSITORY: ${{ github.repository }}", prepare)
        self.assertNotIn("contents: write", prepare)
        self.assertIn("contents: read", execute)
        self.assertNotIn("contents: write", execute)
        self.assertNotIn("GH_TOKEN:", execute)
        self.assertIn("needs: prepare-source-archive", execute)
        self.assertIn("path: target/acceptance-assets/cache", execute)

    def test_windows_draft_release_metadata_is_explicit_and_fail_closed(self) -> None:
        workflow = (
            ROOT / ".github" / "workflows" / "build-windows-release.yml"
        ).read_text(encoding="utf-8")

        self.assertIn("release_prerelease:", workflow)
        self.assertIn("required: true", workflow)
        self.assertIn("validate_release_workflow_identity.py", workflow)
        self.assertNotIn("default: 2026-", workflow)
        self.assertNotIn("gh api --paginate", workflow)

    def test_every_platform_serializes_by_workflow_and_release_tag(self) -> None:
        for workflow_name in (
            "build-windows-release.yml",
            "build-linux-release.yml",
            "build-macos-arm64-release.yml",
        ):
            with self.subTest(workflow=workflow_name):
                workflow = (
                    ROOT / ".github" / "workflows" / workflow_name
                ).read_text(encoding="utf-8")
                self.assertIn("concurrency:", workflow)
                self.assertIn(
                    "group: release-${{ github.workflow }}-${{ inputs.release_tag }}",
                    workflow,
                )
                self.assertIn("cancel-in-progress: true", workflow)

    @unittest.skipIf(os.name == "nt", "behavior test runs with native bash in CI")
    def test_macos_signing_retries_transient_failures(self) -> None:
        bash = shutil.which("bash")
        if bash is None:
            self.skipTest("bash is unavailable")

        helper = ROOT / "scripts" / "sign_macos_release_with_retry.sh"
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            attempts = root / "attempts.txt"
            fake_signer = root / "fake-sign.sh"
            fake_signer.write_text(
                "#!/usr/bin/env bash\n"
                "set -euo pipefail\n"
                "count=0\n"
                '[[ ! -f "$ATTEMPT_FILE" ]] || count="$(cat "$ATTEMPT_FILE")"\n'
                "count=$((count + 1))\n"
                'printf \'%s\' "$count" > "$ATTEMPT_FILE"\n'
                '[[ "$count" -ge 3 ]]\n',
                encoding="utf-8",
            )
            env = os.environ.copy()
            env.update(
                {
                    "ATTEMPT_FILE": str(attempts),
                    "MACOS_SIGN_SCRIPT": str(fake_signer),
                    "MACOS_SIGN_MAX_ATTEMPTS": "3",
                    "MACOS_SIGN_RETRY_DELAY_SECONDS": "0",
                }
            )

            completed = subprocess.run(
                [bash, str(helper), "unused", "mac-arm64"],
                check=False,
                capture_output=True,
                text=True,
                env=env,
            )

            self.assertEqual(0, completed.returncode, completed.stderr)
            self.assertEqual("3", attempts.read_text(encoding="utf-8"))
            self.assertEqual(2, completed.stderr.count("retrying"))


if __name__ == "__main__":
    unittest.main()
