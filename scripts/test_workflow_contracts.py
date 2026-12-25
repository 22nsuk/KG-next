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

from scripts import run_local_ci


ROOT = Path(__file__).resolve().parents[1]

# Display tests that hosted CI does not run: why, and the line in docs/DEVELOPMENT.md that runs them.
DISPLAY_TESTS_NOT_HOSTED = {
    "featurecat.lizzie.gui.ConfigPersistenceAcceptanceTest": (
        "local acceptance scenario",
        "python3 scripts/run_acceptance.py --scenario search --scenario settings",
    ),
    "featurecat.lizzie.gui.MeasuredTuningDesktopTest": (
        "needs exactly one local NVIDIA GPU",
        "./mvnw -B -Dfmt.skip=true -Djacoco.skip=true -Djava.awt.headless=false "
        "-Dlizzie.desktop.required=true -Dlizzie.measured.desktop=true "
        "-Dtest=MeasuredTuningDesktopTest test",
    ),
    "featurecat.lizzie.gui.QuickAnalysisAcceptanceIT": (
        "local acceptance scenario with a real engine and model",
        "python3 scripts/run_acceptance.py --scenario quick-analysis "
        "--engine /absolute/path/to/katago --model /absolute/path/to/model.bin.gz",
    ),
    "featurecat.lizzie.gui.TensorRtRepairAcceptanceTest": (
        "local acceptance on a native Windows desktop",
        "python scripts/run_local_ci.py --profile windows --group tensorrt-ui",
    ),
}

# Every place where hosted CI starts Maven or a script that runs tests, copied from the workflow with
# the lines around it, and the display tests it runs. The check only compares text. It does not work
# out what a command does, so a changed or new command fails until its entry here says.
# It does not see conditions outside the copied lines or assumptions inside a test.
HOSTED_RUNS = {
    "ci.yml": (
        ((), """
            - name: Run repository checks
              run: python3 scripts/run_local_ci.py --profile portable --group repository --require-clean --summary-dir target/local-ci/portable-repository
            - name: Upload local CI summary
        """),
        ((), """
            - name: Run portable script tests
              run: |
                export PATH="/usr/local/lib/kg-next-ci:$PATH"
                python3 scripts/run_local_ci.py --profile portable --group scripts --require-clean --summary-dir target/local-ci/portable-scripts
            - name: Upload local CI summary
        """),
        ((), """
            - name: Run Windows repository checks
              shell: pwsh
              run: python scripts/run_local_ci.py --profile windows --group repository --require-clean --summary-dir target/local-ci/windows-repository
            - name: Run Windows script tests
        """),
        ((), """
            - name: Run Windows script tests
              shell: pwsh
              run: python scripts/run_local_ci.py --profile windows --group scripts --require-clean --summary-dir target/local-ci/windows-scripts
            - name: Upload repository summary
        """),
        ((), """
            - name: Run Linux Java verification
              run: python3 scripts/run_local_ci.py --profile portable --group java --part ${{ matrix.part }} --require-clean --summary-dir target/local-ci/portable-java
            - name: Save this job's Maven repository
        """),
        ((), """
            - name: Verify web message HTTP boundaries on Java 17
              run: >-
                ./mvnw -B -Djava.awt.headless=true -Djacoco.skip=true
                -Dtest=WebBoardHttpServerLifecycleTest,WebTrialMessageLifecycleTest
                test
            - name: Save this job's Maven repository
        """),
        ((), """
            - name: Run the Maven Wrapper from Git Bash as the Windows release does
              shell: bash
              run: ./mvnw.cmd -B -DskipTests validate
            - name: Run Windows Java verification
        """),
        ((), """
            - name: Run Windows Java verification
              shell: pwsh
              timeout-minutes: 25
              run: ./scripts/run_windows_ci_diagnostics.ps1 -Part ${{ matrix.part }}
            - name: Save this job's Maven repository
        """),
        ((), """
            - name: Compile desktop smoke tests
              # Keep cold compilation outside the full pass and focused race repeats' budget.
              timeout-minutes: 5
              run: ./mvnw -B -Dfmt.skip=true test-compile
            - name: Run Linux desktop smoke verification
        """),
        (run_local_ci.DESKTOP_TESTS, r"""
                  fi
                  python3 scripts/run_local_ci.py --profile portable --group desktop --part ${{ matrix.part }} --require-clean \
                    --summary-dir target/local-ci/portable-desktop/full
                  for attempt in $RACE_REPEATS; do
                    python3 scripts/run_local_ci.py --profile portable --group desktop-races --require-clean \
                      --summary-dir "target/local-ci/portable-desktop/races-$attempt"
                    mv target/desktop-smoke/races "target/desktop-smoke/races-$attempt"
                  done
                '
            - name: Save this job's Maven repository
        """),
        (run_local_ci.ENGINE_PROCESS_TESTS, """
            - name: Run Linux engine process verification
              if: ${{ runner.os == 'Linux' }}
              timeout-minutes: 10
              env:
                LANG: C.UTF-8
                LC_ALL: C.UTF-8
              run: xvfb-run -a -s '-screen 0 1920x1080x24 -nolisten tcp' python3 scripts/run_local_ci.py --profile ${{ matrix.profile }} --group engine-process --require-clean --summary-dir target/local-ci/${{ matrix.summary }}
            - name: Run native Windows engine process verification
        """),
        (run_local_ci.ENGINE_PROCESS_TESTS, """
            - name: Run native Windows engine process verification
              if: ${{ runner.os == 'Windows' }}
              shell: pwsh
              timeout-minutes: 10
              run: python scripts/run_local_ci.py --profile ${{ matrix.profile }} --group engine-process --require-clean --summary-dir target/local-ci/${{ matrix.summary }}
            - name: Save this job's Maven repository
        """),
    ),
    "macos-check.yml": (
        (run_local_ci.NATIVE_CLIPBOARD_TESTS, """
            - name: Verify native pasteboard ownership and cross-process copying
              run: >-
                python3 scripts/run_local_ci.py --profile portable --group native-clipboard
                --require-clean --summary-dir target/local-ci/native-clipboard
            - name: Verify engine startup logging on macOS
        """),
        ((), """
            - name: Verify engine startup logging on macOS
              run: ./mvnw -B -ntp -Dtest=EngineBootstrapFactsTest,EngineGtpLoggingTest#bundledBootstrapUsesFinalDirectoryForRelativePath test
            # Contribution results are read through jnr-posix on every non-Windows host, including FIFOs.
        """),
        ((), """
            - name: Verify native contribution result reads on macOS
              run: ./mvnw -B -ntp -Dtest=ContributionResultFileTest test
            # build-macos-arm64-release.yml starts from this job's cache on main (its seed). Package with
        """),
        ((), """
            - name: Package the shaded jar as the macOS release does
              run: ./mvnw -B -DskipTests package
            - name: Save this job's Maven repository
        """),
    ),
    "fox-search.yml": (
        (("featurecat.lizzie.gui.FoxKifuDownloadAccessibilityTest",), """
            - name: Run Linux Fox search regressions
              if: ${{ runner.os == 'Linux' }}
              env:
                LANG: C.UTF-8
                LC_ALL: C.UTF-8
              run: >-
                xvfb-run -a -s '-screen 0 1920x1080x24 -nolisten tcp'
                ./mvnw -B -Dfmt.skip=true -Djacoco.skip=true -Djava.awt.headless=false
                -Dlizzie.desktop.required=true
                -Dlizzie.desktop.evidence.dir=target/fox-search/probes
                '-Dtest=GetFoxRequestTest,FoxKifuDownload*Test,LocalizationResourceParityTest' test
            - name: Run native Windows Fox search regressions
        """),
        (("featurecat.lizzie.gui.FoxKifuDownloadAccessibilityTest",), """
            - name: Run native Windows Fox search regressions
              if: ${{ runner.os == 'Windows' }}
              shell: pwsh
              run: >-
                ./mvnw.cmd -B '-Dfmt.skip=true' '-Djacoco.skip=true' '-Djava.awt.headless=false'
                '-Dlizzie.desktop.required=true'
                '-Dlizzie.desktop.evidence.dir=target/fox-search/probes'
                '-Dtest=GetFoxRequestTest,FoxKifuDownload*Test,LocalizationResourceParityTest' test
            - name: Save this job's Maven repository
        """),
    ),
    "b11-speed-notice.yml": (
        (("featurecat.lizzie.gui.B11SpeedNoticeDesktopTest",), """
            - name: Check actual Swing windows at four scales and all supported locales
              shell: pwsh
              run: |
                ./mvnw.cmd -B '-Dfmt.skip=true' '-Djacoco.skip=true' '-Djava.awt.headless=false' '-Dlizzie.desktop.required=true' '-Dtest=B11SpeedNoticeDesktopTest,B11SpeedNoticePanelTest' test
                if ($LASTEXITCODE -ne 0) { throw 'B11 window acceptance failed' }
        """),
    ),
    "move-focus-acceptance.yml": (
        (("featurecat.lizzie.gui.MoveFocusNativeAcceptanceIT",
          "featurecat.lizzie.gui.EngineGameParametersAcceptanceIT"), """
            - name: Exercise the real native application with the real engine
              shell: pwsh
              run: |
                $model = "$env:GITHUB_WORKSPACE/upstream-katago/cpp/tests/models/g170-b6c96-s175395328-d26788732.bin.gz"
                ./mvnw.cmd -B '-Dfmt.skip=true' '-Djacoco.skip=true' '-Djava.awt.headless=false' '-Dlizzie.desktop.required=true' '-Dlizzie.focus.acceptance=true' "-Dlizzie.focus.engine=$env:RUNNER_TEMP/focus-engine/katago.exe" "-Dlizzie.focus.model=$model" '-Dlizzie.acceptance.engineGameParameters=true' "-Dlizzie.acceptance.engine=$env:RUNNER_TEMP/focus-engine/katago.exe" "-Dlizzie.acceptance.model=$model" '-Dtest=MoveFocusNativeAcceptanceIT,EngineGameParametersAcceptanceIT' test
                if ($LASTEXITCODE -ne 0) { throw 'Native engine acceptance failed' }
        """),
    ),
    "acceptance-integration.yml": (
        (("featurecat.lizzie.gui.SgfUiAcceptanceIT",
          "featurecat.lizzie.gui.RealCpuEngineAcceptanceIT"), """
            - name: Run SGF dialogs and real CPU process acceptance
              env:
                LANG: C.UTF-8
                LC_ALL: C.UTF-8
              run: |
                python3 - <<'PY'
                import json
                from pathlib import Path
                import subprocess
                import sys

                manifest = Path('target/acceptance-assets/manifest.json').resolve()
                data = json.loads(manifest.read_text())
                subprocess.run([
                    sys.executable, 'scripts/run_acceptance.py',
                    '--scenario', 'sgf-ui', '--scenario', 'real-cpu-engine',
                    '--engine', data['katago']['executable']['path'], '--model', data['model']['path'],
                    '--engine-config', data['config']['path'], '--engine-manifest', str(manifest),
                    '--output', 'target/acceptance-integration', '--timeout', '900',
                ], check=True)
                PY
            - name: Save this job's Maven repository
        """),
    ),
}
# ci.yml calls every workflow in HOSTED_RUNS but these: itself, and the check that starts on its own.
NOT_CALLED = {"ci.yml", "macos-check.yml"}
# test_maven_build_policy keeps every other way to start Maven out of the workflows. A new script
# that runs tests belongs here too.
RUNS_TESTS = re.compile(r"mvnw|run_local_ci|run_acceptance|run_windows_ci_diagnostics")


def hosted_display_tests(workflows: dict[str, str]) -> tuple[set[str], list[str]]:
    """The display tests that HOSTED_RUNS finds in the workflows, and where the two disagree."""
    hosted, problems = set(), []
    calls = [line.strip() for name in HOSTED_RUNS for line in workflows[name].splitlines()
             if re.search(r"uses:.*\.github/workflows/", line)]
    if sorted(calls) != sorted(f"uses: ./.github/workflows/{name}" for name in HOSTED_RUNS if name not in NOT_CALLED):
        problems.append(f"HOSTED_RUNS lists other workflows than ci.yml calls: {calls}")
    for name, runs in HOSTED_RUNS.items():
        lines = [line.strip() for line in workflows[name].splitlines()]
        for classes, excerpt in runs:
            copied = [line.strip() for line in excerpt.strip().splitlines()]
            found = [at for at in range(len(lines)) if lines[at:at + len(copied)] == copied]
            if len(found) != 1:
                problems.append(f"{name}: changed, gone or repeated: {copied[0]}")
                continue
            hosted.update(classes)
            # The last line only shows where the command ends; the next entry may start there.
            for at in range(found[0], found[0] + len(copied) - 1):
                lines[at] = ""
        problems += [f"{name}: not in HOSTED_RUNS: {line}" for line in lines
                     if RUNS_TESTS.search(line) and not line.startswith("#")]
    return hosted, problems


class ReleaseWorkflowResilienceTest(unittest.TestCase):
    def display_dependency_steps(self):
        common_packages = ["xvfb", "xauth", "fonts-dejavu-core", "fonts-noto-cjk"]
        cases = (
            ("ci.yml", "Install display and font dependencies",
             ["xvfb", "xauth", "openbox", "x11-utils", "fonts-dejavu-core",
              "fonts-noto-cjk", "fonts-thai-tlwg"]),
            ("ci.yml", "Install Linux display dependencies", [*common_packages, "fonts-thai-tlwg"]),
            ("acceptance-integration.yml", "Install isolated display dependencies",
             ["xvfb", "xauth", "openbox", "x11-utils", "fonts-dejavu-core", "fonts-noto-cjk"]),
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
            "--profile portable --group desktop --part ${{ matrix.part }} --require-clean",
            "--profile ${{ matrix.profile }} --group engine-process --require-clean",
        ):
            self.assertIn(required, ci)
        self.assertIn("'--scenario', 'sgf-ui', '--scenario', 'real-cpu-engine'", acceptance)
        self.assertIn("scripts.test_prefer_ubuntu_apt_mirror", run_local_ci.UNITTEST_MODULES)

    def test_analysis_ui_gate_requires_the_real_cases_and_rejects_missing_or_skipped_results(self):

        root = ROOT
        ci = (root / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        job = ci.split("  desktop-smoke:\n", 1)[1].split("\n  engine-process:", 1)[0]
        self.assertIn("-screen 0 3840x2160x24", job)
        self.assertIn("--profile portable --group desktop --part ${{ matrix.part }} --require-clean", job)
        self.assertIn("featurecat.lizzie.gui.WholeGameAnalysisDialogLayoutTest", run_local_ci.desktop_part_tests("rest"))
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


class HostedDisplayTestsTest(unittest.TestCase):
    def test_hosted_ci_runs_every_display_test_class_or_the_reason_is_listed(self):
        # A class that calls requireDisplay() skips itself in the headless java group, so hosted CI
        # checks it only where a workflow runs it with a display.
        test_root = ROOT / "src" / "test" / "java"
        display_tests = set()
        for path in test_root.rglob("*.java"):
            text = path.read_text(encoding="utf-8")
            if "requireDisplay()" in text and re.search(r"^\s*@(Test|ParameterizedTest)\b", text, re.M):
                display_tests.add(".".join(path.relative_to(test_root).with_suffix("").parts))
        hosted, problems = hosted_display_tests(self.workflows())
        self.assertEqual([], problems, "update HOSTED_RUNS and the display tests each entry runs")
        self.assertEqual(
            [], sorted(display_tests - hosted - DISPLAY_TESTS_NOT_HOSTED.keys()),
            "hosted CI runs these display tests nowhere: run them in a workflow with a display, "
            "or list them in DISPLAY_TESTS_NOT_HOSTED",
        )
        self.assertEqual(
            [], sorted(DISPLAY_TESTS_NOT_HOSTED.keys() - (display_tests - hosted)),
            "hosted CI runs these tests or they are gone: drop them from DISPLAY_TESTS_NOT_HOSTED",
        )
        documented = (ROOT / "docs" / "DEVELOPMENT.md").read_text(encoding="utf-8").splitlines()
        for classname, (reason, command) in DISPLAY_TESTS_NOT_HOSTED.items():
            with self.subTest(classname=classname):
                self.assertTrue(reason.strip())
                self.assertTrue(command.strip())
                self.assertIn(command, documented)

    def test_hosted_runs_reject_any_command_they_do_not_copy(self):
        workflows = self.workflows()
        self.assertEqual([], hosted_display_tests(workflows)[1])
        for name, old, new in (
            ("ci.yml", "portable-desktop/full\n", "portable-desktop/full --dry-run\n"),
            ("macos-check.yml", "target/local-ci/native-clipboard\n", "target/local-ci/native-clipboard\n          --dry-run\n"),
            ("ci.yml", "    uses: ./.github/workflows/fox-search.yml", "    # uses: ./.github/workflows/fox-search.yml"),
            ("ci.yml", "\n  ci-required:\n", "\n  more:\n    uses: './.github/workflows/more.yml'\n  ci-required:\n"),
            ("ci.yml", "      - name: Run repository checks\n",
             "      - run: python3 -m py_compile scripts/run_acceptance.py\n      - name: Run repository checks\n"),
            ("ci.yml", "      - name: Run repository checks\n",
             "      - run: ./mvnw -Dtest=ConfigPersistenceAcceptanceTest test\n      - name: Run repository checks\n"),
            ("b11-speed-notice.yml", "          ./mvnw.cmd -B", "          echo ./mvnw.cmd -B"),
            ("fox-search.yml", "FoxKifuDownload*Test", "featurecat.lizzie.**.*"),
            ("acceptance-integration.yml", "'--scenario', 'sgf-ui', ", ""),
        ):
            with self.subTest(workflow=name, new=new):
                self.assertIn(old, workflows[name])
                changed = {**workflows, name: workflows[name].replace(old, new)}
                self.assertNotEqual([], hosted_display_tests(changed)[1])

    @staticmethod
    def workflows():
        return {path.name: path.read_text(encoding="utf-8")
                for path in (ROOT / ".github" / "workflows").glob("*.yml")}


if __name__ == "__main__":
    unittest.main()
