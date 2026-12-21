#!/usr/bin/env python3

from pathlib import Path
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from functools import partial
from unittest.mock import patch

from scripts import run_local_ci

REPOSITORY = Path(__file__).resolve().parents[1]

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

# Every place where hosted CI starts a test runner or requires a display, copied from the workflow
# with the lines around it, and the display tests it runs. The check only compares text. It does not
# work out what a command does, so a changed or new command fails until its entry here says.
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
              run: python3 scripts/run_local_ci.py --profile portable --group java --require-clean --summary-dir target/local-ci/portable-java
            - name: Save this job's Maven repository
        """),
        (run_local_ci.DESKTOP_TESTS, r"""
                  fi
                  python3 scripts/run_local_ci.py --profile portable --group desktop --require-clean \
                    --summary-dir target/local-ci/portable-desktop/full
                  for attempt in 1 2; do
                    python3 scripts/run_local_ci.py --profile portable --group desktop-races --require-clean \
                      --summary-dir "target/local-ci/portable-desktop/races-$attempt"
                    mv target/desktop-smoke/races "target/desktop-smoke/races-$attempt"
                  done
                '
            - name: Save this job's Maven repository
        """),
        (run_local_ci.NATIVE_CLIPBOARD_TESTS, """
            - name: Verify native pasteboard ownership and cross-process copying
              run: >-
                python3 scripts/run_local_ci.py --profile portable --group native-clipboard
                --require-clean --summary-dir target/local-ci/native-clipboard
            - name: Verify engine startup logging on macOS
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
RUNS_TESTS = re.compile(r"run_local_ci|run_acceptance|lizzie\.desktop\.required")


def hosted_display_tests(workflows: dict[str, str]) -> tuple[set[str], list[str]]:
    """The display tests that HOSTED_RUNS finds in the workflows, and where the two disagree."""
    hosted, problems = set(), []
    calls = [line.strip() for name in HOSTED_RUNS for line in workflows[name].splitlines()
             if re.search(r"uses:.*\.github/workflows/", line)]
    if sorted(calls) != sorted(f"uses: ./.github/workflows/{name}" for name in HOSTED_RUNS if name != "ci.yml"):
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
        problems += [f"{name}: not in HOSTED_RUNS: {line}" for line in lines if RUNS_TESTS.search(line)]
    return hosted, problems


class RunLocalCiTest(unittest.TestCase):
    def test_shell_wrapper_default_group_keeps_complete_all_profile_plan(self):
        repository = Path(__file__).resolve().parents[1]
        try:
            bash = run_local_ci.resolve_bash()
        except RuntimeError as unavailable:
            self.skipTest(str(unavailable))
        with tempfile.TemporaryDirectory() as temporary:
            temporary_path = Path(temporary)
            environment = os.environ.copy()
            environment["LIZZIE_PYTHON"] = run_local_ci.sys.executable

            completed = subprocess.run(
                [bash, "scripts/run_local_ci.sh", "--profile", "all", "--dry-run",
                 "--summary-dir", str(temporary_path)],
                cwd=repository,
                env=environment,
                capture_output=True,
                text=True,
                timeout=10,
                check=False,
            )

            self.assertEqual(0, completed.returncode, completed.stderr)
            summary = json.loads((temporary_path / "local-ci-summary.json").read_text(encoding="utf-8"))
            commands = [step["command"] for step in summary["steps"]]
            self.assertEqual(1, sum(command[-1] == "verify" for command in commands))
            self.assertFalse(any(command[-1] == "test" for command in commands))
            self.assertEqual("all", summary["group"])
            self.assertEqual("PASS", summary["result"])

    def test_repository_group_preserves_stale_junit_without_java_or_shells(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            scripts = root / "scripts"
            scripts.mkdir()
            for name in ("run_local_ci.py", "check_line_endings.py", "validate_kg_metadata.py",
                         "katago_asset_catalog.py"):
                shutil.copy2(run_local_ci.REPO_ROOT / "scripts" / name, scripts / name)
            # Everything validate_kg_metadata.py reads (its CATALOG, PROOF and DOCUMENTS).
            for name in ("README.md", "src/main/resources/katago-assets.json",
                         "docs/KG_MODEL_VERIFICATION.json", "docs/INSTALL.md", "docs/INSTALL_EN.md",
                         "docs/PACKAGES.md", "docs/PACKAGES_EN.md", "docs/RELEASE_CHECKLIST.md"):
                target = root / name
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(run_local_ci.REPO_ROOT / name, target)
            subprocess.run(["git", "init", "-q", str(root)], check=True)
            subprocess.run(
                ["git", "-C", str(root), "-c", "user.name=CI Test", "-c",
                 "user.email=ci@example.invalid", "commit", "--allow-empty", "-qm", "fixture"],
                check=True,
            )
            stale = root / "target" / "surefire-reports" / "TEST-stale.xml"
            stale.parent.mkdir(parents=True)
            stale.write_bytes(b"deliberately invalid old report")
            environment = os.environ.copy()
            for name in ("LIZZIE_MAVEN", "LIZZIE_BASH", "LIZZIE_POWERSHELL", "JAVA_HOME"):
                environment[name] = str(root / "unavailable")
            completed = subprocess.run(
                [run_local_ci.sys.executable, str(scripts / "run_local_ci.py"),
                 "--profile", "windows", "--group", "repository"],
                cwd=root, env=environment, capture_output=True, text=True, timeout=30,
            )
            self.assertEqual(0, completed.returncode, completed.stdout + completed.stderr)
            self.assertEqual(b"deliberately invalid old report", stale.read_bytes())
            summary = json.loads((root / "target/local-ci/local-ci-summary.json").read_text(encoding="utf-8"))
            self.assertEqual("PASS", summary["result"])
            self.assertEqual("not executed", summary["junit_status"])
            self.assertEqual(0, summary["junit"]["tests"])
            self.assertEqual("not executed", summary["java"])

            # A real Java selection must discard the old report even if Maven setup fails.
            completed = subprocess.run(
                [run_local_ci.sys.executable, str(scripts / "run_local_ci.py"),
                 "--profile", "windows", "--group", "java"],
                cwd=root, env=environment, capture_output=True, text=True, timeout=30,
            )
            self.assertNotEqual(0, completed.returncode)
            self.assertFalse(stale.exists())
            summary = json.loads((root / "target/local-ci/local-ci-summary.json").read_text(encoding="utf-8"))
            self.assertEqual("FAIL", summary["result"])
            self.assertEqual(0, summary["junit"]["tests"])

    def test_all_profile_keeps_one_maven_verification(self):
        steps = run_local_ci.build_steps("all", "mvn", "bash", "pwsh")
        verify_steps = [step for step in steps if "verification gate" in step.name]
        self.assertEqual(["Run full Windows verification gate"], [step.name for step in verify_steps])
        self.assertIn("Verify local Markdown links", [step.name for step in steps])
        self.assertIn("Parse RTX 50 benchmark PowerShell", [step.name for step in steps])

    def test_windows_profile_does_not_require_bash(self):
        steps = run_local_ci.build_steps("windows", "mvn", None, "pwsh")
        self.assertIn("Run full Windows verification gate", [step.name for step in steps])
        self.assertNotIn("Verify local Markdown links", [step.name for step in steps])

    def test_document_consumers_run_once_in_the_portable_repository_group(self):
        consumers = (
            "scripts/test_validate_kg_metadata.py",
            "scripts.test_windows_download_guidance",
            "scripts.test_validate_release_workflow_identity",
            "scripts.test_macos_signing_security",
            "scripts.test_workflow_contracts",
        )
        for profile in ("portable", "all"):
            for group in ("all", "repository", "scripts"):
                steps = run_local_ci.build_steps(profile, "mvn", "bash", "pwsh", group)
                for consumer in consumers:
                    with self.subTest(profile=profile, group=group, consumer=consumer):
                        selected = [step for step in steps
                                    if step.command[1:] in ((consumer,), ("-m", "unittest", consumer))]
                        self.assertEqual([] if group == "scripts" else ["repository"],
                                         [step.group for step in selected])

    def test_java_profiles_run_credentials_in_full_verify_without_a_duplicate_test_step(self):
        for profile in ("windows", "portable", "all"):
            with self.subTest(profile=profile):
                steps = run_local_ci.build_steps(profile, "mvn", None, None, "java")
                self.assertEqual(1, len(steps))
                self.assertEqual("verify", steps[0].command[-1])
                self.assertFalse(any(arg.startswith("-Dtest=") for arg in steps[0].command))
                self.assertIn("-DskipTests=false", steps[0].command)
                self.assertIn("-DskipITs=false", steps[0].command)
                self.assertNotIn("-Djacoco.skip=true", steps[0].command)

    def test_windows_scripts_require_native_product_fixtures(self):
        steps = run_local_ci.build_steps("windows", "mvn", None, "pwsh", "scripts")
        fixtures = [step for step in steps if "scripts.test_windows_product_acceptance" in step.command]
        self.assertEqual(1, len(fixtures))
        self.assertEqual("1", fixtures[0].env["LIZZIE_WINDOWS_PRODUCT_TESTS_REQUIRED"])

    def test_product_process_fixtures_use_supported_hosts(self):
        hosts = (("linux", "x86_64"), ("linux", "AMD64"), ("linux", "aarch64"),
                 ("darwin", "arm64"), ("win32", "AMD64"))
        for module in ("scripts.test_linux_product_acceptance", "scripts.test_macos_product_acceptance"):
            for host, architecture in hosts:
                for profile in ("portable", "all", "windows"):
                    with (
                        self.subTest(module=module, host=host, architecture=architecture, profile=profile),
                        patch.object(run_local_ci.sys, "platform", host),
                        patch.object(run_local_ci.platform, "machine", return_value=architecture),
                    ):
                        steps = run_local_ci.build_steps(profile, "mvn", "bash", "pwsh", "scripts")
                        fixtures = [step for step in steps if module in step.command]
                        expected = 1 if host == "linux" and profile != "windows" else 0
                        if module == "scripts.test_linux_product_acceptance" and architecture == "aarch64":
                            expected = 0
                        self.assertEqual(expected, len(fixtures))

    def test_acceptance_helpers_are_tested_on_both_ci_platforms(self):
        for profile in ("windows", "portable"):
            with self.subTest(profile=profile):
                commands = [step.command for step in run_local_ci.build_steps(
                    profile, "mvn", "bash", "pwsh", "scripts")]
                for script in ("scripts/test_prepare_cpu_engine_acceptance.py",
                               "scripts/test_run_acceptance.py"):
                    self.assertTrue(any(script in command for command in commands), script)

    def test_measured_analysis_summary_is_tested_on_both_ci_platforms(self):
        script = "scripts/test_summarize_measured_analysis.py"
        for profile in ("windows", "portable"):
            with self.subTest(profile=profile):
                commands = [step.command for step in run_local_ci.build_steps(
                    profile, "mvn", "bash", "pwsh", "scripts")]
                self.assertTrue(any(script in command for command in commands))
        self.assertIn(script, run_local_ci.PY_COMPILE_FILES)
        self.assertIn("scripts/summarize_measured_analysis.py", run_local_ci.PY_COMPILE_FILES)

    def test_selection_preserves_whole_classes_and_parameter_invocations(self):
        selections = {
            "example.WholeClassTest": run_local_ci.TestSelection(("requiredCase",)),
            "example.OptionalClassTest": run_local_ci.TestSelection(()),
            "example.SelectedMethodsTest": run_local_ci.TestSelection((
                "parameterized(boolean)[1]", "parameterized(boolean)[2]", "plainCase",
            ), whole_class=False),
        }
        self.assertEqual(
            "WholeClassTest,OptionalClassTest,SelectedMethodsTest#parameterized+plainCase",
            run_local_ci.surefire_test_selection(selections),
        )
        self.assertEqual(
            (("example.WholeClassTest", "requiredCase"),
             ("example.SelectedMethodsTest", "parameterized(boolean)[1]"),
             ("example.SelectedMethodsTest", "parameterized(boolean)[2]"),
             ("example.SelectedMethodsTest", "plainCase")),
            run_local_ci.required_test_cases(selections),
        )
        with self.assertRaisesRegex(ValueError, "at least one case"):
            run_local_ci.surefire_test_selection({
                "example.EmptyTest": run_local_ci.TestSelection((), whole_class=False),
            })

    def test_display_plans_select_every_required_case_without_unused_coverage(self):
        for group, profile, required in (
            ("desktop", "portable", run_local_ci.DESKTOP_REQUIRED_TESTS),
            ("desktop-races", "portable", run_local_ci.DESKTOP_RACE_REQUIRED_TESTS),
            ("engine-process", "portable", run_local_ci.ENGINE_PROCESS_REQUIRED_TESTS),
            ("tensorrt-ui", "windows", run_local_ci.TENSORRT_UI_REQUIRED_TESTS),
            ("native-clipboard", "portable", run_local_ci.NATIVE_CLIPBOARD_REQUIRED_TESTS),
        ):
            with self.subTest(group=group):
                step, = run_local_ci.build_steps(profile, "mvn", None, None, group)
                selector = next(arg.removeprefix("-Dtest=") for arg in step.command
                                if arg.startswith("-Dtest="))
                selected = {item.partition("#")[0]: item.partition("#")[2].split("+")
                            if "#" in item else [] for item in selector.split(",")}
                for classname, case in required:
                    methods = selected[classname.rsplit(".", 1)[-1]]
                    self.assertTrue(not methods or case.split("(", 1)[0] in methods,
                                    (classname, case))
                self.assertEqual(len(required), len(set(required)))
                self.assertIn("-Djacoco.skip=true", step.command)
                self.assertIn("-Dlizzie.desktop.required=true", step.command)
                self.assertEqual("test", step.command[-1])

    def test_desktop_plan_preserves_whole_classes_and_overwrite_dialog_selection(self):
        step, = run_local_ci.build_steps("portable", "mvn", None, None, "desktop")
        selector = next(arg.removeprefix("-Dtest=") for arg in step.command
                        if arg.startswith("-Dtest="))
        selected = selector.split(",")
        self.assertEqual(len(selected), len(set(selected)))
        self.assertEqual(
            {classname.rsplit(".", 1)[-1] for classname in run_local_ci.DESKTOP_TESTS},
            {item.partition("#")[0] for item in selected},
        )
        self.assertIn(
            ("featurecat.lizzie.gui.KataGoSetupReadinessDesktopTest",
             "setupWaitsBeyondThirtyFiveSecondsThenDisplaysTheCommittedEngine"),
            run_local_ci.DESKTOP_REQUIRED_TESTS,
        )
        self.assertIn(
            ("featurecat.lizzie.gui.TencentKifuRequestDesktopTest",
             "responsesStayWithTheirRequestAndFailedPagesCanRetry"),
            run_local_ci.DESKTOP_REQUIRED_TESTS,
        )
        self.assertIn(
            ("featurecat.lizzie.gui.SgfCopyDesktopTest",
             "copyBurstPublishesTheLatestClickWithoutQueueRejection"),
            run_local_ci.DESKTOP_REQUIRED_TESTS,
        )
        self.assertEqual(
            ["SshSharedDiagnosticIntegrationTest#"
             "savedJavaSshFailureWindowKeepsLocalOutputSeparateFromCopyAndZip+"
             "runtimeSshFailureShowsTheLastErrorLocallyAndOmitsItFromTheBundle",
             "AutomaticSaveSafetyTest#closingOverwriteDialogPreservesSavedGame+"
             "decliningOverwritePreservesSavedGame+confirmingOverwriteReplacesSavedGame",
             "EngineFailedMessageLayoutTest#cmdDiagnosticButtonRejectsSshCommandsAtDialogBoundary+"
             "contributionDialogKeepsLocalCmdWithoutDisplayingTheExecutablePath"],
            [item for item in selected if "#" in item],
        )
        # These whole classes include cases outside the required-success list.
        self.assertIn("SetKataPDAParameterTest", selected)
        self.assertIn("MessageThemeTest", selected)
        self.assertIn("WholeGameAnalysisDialogLayoutTest", selected)
        self.assertNotIn(
            "featurecat.lizzie.gui.WholeGameAnalysisDialogLayoutTest",
            run_local_ci.DESKTOP_RACE_TESTS,
        )

    def test_hosted_ci_runs_every_display_test_class_or_the_reason_is_listed(self):
        # A class that calls requireDisplay() skips itself in the headless java group, so hosted CI
        # checks it only where a workflow runs it with a display.
        test_root = REPOSITORY / "src" / "test" / "java"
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
        documented = (REPOSITORY / "docs" / "DEVELOPMENT.md").read_text(encoding="utf-8").splitlines()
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
            ("ci.yml", "target/local-ci/native-clipboard\n", "target/local-ci/native-clipboard\n          --dry-run\n"),
            ("ci.yml", "    uses: ./.github/workflows/fox-search.yml", "    # uses: ./.github/workflows/fox-search.yml"),
            ("ci.yml", "\n  ci-required:\n", "\n  more:\n    uses: './.github/workflows/more.yml'\n  ci-required:\n"),
            ("ci.yml", "      - name: Run repository checks\n",
             "      - run: python3 -m py_compile scripts/run_acceptance.py\n      - name: Run repository checks\n"),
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
                for path in (REPOSITORY / ".github" / "workflows").glob("*.yml")}

    def test_desktop_races_select_all_required_invocations_without_full_suite_repeats(self):
        step, = run_local_ci.build_steps("portable", "mvn", None, None, "desktop-races")
        selection = next(arg.removeprefix("-Dtest=") for arg in step.command if arg.startswith("-Dtest="))
        selected = dict(
            (item.partition("#")[0], item.partition("#")[2].split("+") if "#" in item else [])
            for item in selection.split(",")
        )
        self.assertEqual(
            {"StartupCommentLayoutDesktopTest", "ShutdownSaveRaceDesktopTest",
             "AnalysisWindowLifecycleDesktopTest", "VariationTreePublicationTest",
             "VariationTreeInvalidationTest", "SavedGameSaveDesktopTest"},
            set(selected),
        )
        required = run_local_ci.DESKTOP_RACE_REQUIRED_TESTS
        self.assertEqual(len(required), len(set(required)))
        self.assertTrue(set(required) <= set(run_local_ci.DESKTOP_REQUIRED_TESTS))
        for classname, name in required:
            methods = selected[classname.rsplit(".", 1)[-1]]
            self.assertTrue(not methods or name.split("(", 1)[0] in methods)
        for classname, methods in selected.items():
            for method in methods:
                self.assertTrue(any(c.endswith("." + classname) and n.split("(", 1)[0] == method
                                    for c, n in required), (classname, method))
        self.assertIn(
            "-Dsurefire.reportsDirectory=" + str(run_local_ci.REPO_ROOT / "target/desktop-smoke/races/surefire-reports"),
            step.command,
        )

    def test_engine_process_plan_keeps_partial_engine_and_whole_contribution_classes(self):
        step, = run_local_ci.build_steps("portable", "mvn", None, None, "engine-process")
        selector = next(arg.removeprefix("-Dtest=") for arg in step.command
                        if arg.startswith("-Dtest="))
        selected = selector.split(",")
        self.assertEqual(len(selected), len(set(selected)))
        expected = {
            "EngineProcessSmokeTest", "EngineProcessFailureTest", "ContributeStartupDesktopTest",
            "ContributionLocalClearDesktopTest", "ContributeCertificateRecoveryTest",
            "ContributeSavedEngineSelectionDesktopTest", "ContributeSshShutdownDesktopTest",
        }
        if sys.platform != "win32":
            expected.add("ContributeFifoResultDesktopTest")
        self.assertEqual(expected, {item.partition("#")[0] for item in selected})
        self.assertEqual(
            {"EngineProcessSmokeTest", "EngineProcessFailureTest"},
            {item.partition("#")[0] for item in selected if "#" in item},
        )
        self.assertIn(
            "-Dsurefire.reportsDirectory="
            + str(run_local_ci.REPO_ROOT / "target/engine-process-smoke/surefire-reports"),
            step.command,
        )
        self.assertEqual(
            len(run_local_ci.ENGINE_PROCESS_REQUIRED_TESTS),
            len(set(run_local_ci.ENGINE_PROCESS_REQUIRED_TESTS)),
        )

    def test_native_clipboard_plan_keeps_both_classes_and_separate_evidence(self):
        step, = run_local_ci.build_steps("portable", "mvn", None, None, "native-clipboard")
        self.assertIn("-Dtest=SgfCopyDesktopTest,ClipboardCopyTest", step.command)
        self.assertIn("-Djava.awt.headless=false", step.command)
        self.assertIn("-Dlizzie.desktop.required=true", step.command)
        self.assertIn("-Djacoco.skip=true", step.command)
        root = run_local_ci.REPO_ROOT / "target/native-clipboard"
        self.assertIn(f"-Dsurefire.reportsDirectory={root / 'surefire-reports'}", step.command)
        self.assertIn(f"-Dlizzie.desktop.evidence.dir={root / 'probes'}", step.command)
        self.assertEqual(
            run_local_ci.DESKTOP_TESTS["featurecat.lizzie.gui.SgfCopyDesktopTest"],
            run_local_ci.NATIVE_CLIPBOARD_TESTS["featurecat.lizzie.gui.SgfCopyDesktopTest"],
        )

    def test_native_clipboard_rejects_other_hosts_but_allows_dry_run_planning(self):
        with tempfile.TemporaryDirectory() as temporary:
            for host in ("win32", "linux"):
                with self.subTest(host=host), patch.object(run_local_ci.sys, "platform", host):
                    args = run_local_ci.parse_args([
                        "--profile", "portable", "--group", "native-clipboard", "--summary-dir", temporary,
                    ])
                    with patch.object(run_local_ci, "resolve_maven") as resolve:
                        self.assertEqual(1, run_local_ci.run(args))
                        resolve.assert_not_called()
                    summary = json.loads((Path(temporary) / "local-ci-summary.json").read_text(encoding="utf-8"))
                    self.assertEqual("FAIL", summary["result"])
                    self.assertEqual("not executed", summary["junit_status"])

                    args.dry_run = True
                    self.assertEqual(0, run_local_ci.run(args))
                    summary = json.loads((Path(temporary) / "local-ci-summary.json").read_text(encoding="utf-8"))
                    self.assertTrue(all(step["status"] == "planned" for step in summary["steps"]))
                    self.assertEqual("not executed", summary["junit_status"])

    def test_tensorrt_ui_plan_is_windows_only_and_selects_exact_parent_methods(self):
        steps = run_local_ci.build_steps(
            "windows", "mvn", None, None, "tensorrt-ui"
        )

        self.assertEqual(1, len(steps))
        self.assertEqual("tensorrt-ui", steps[0].group)
        self.assertIn(
            "-Dtest=TensorRtRepairAcceptanceTest#englishRepairFlow+chineseRepairFlow",
            steps[0].command,
        )
        self.assertIn("-Djava.awt.headless=false", steps[0].command)
        self.assertIn("-Djacoco.skip=true", steps[0].command)
        log_option = steps[0].command.index("--log-file")
        self.assertEqual(
            str(run_local_ci.REPO_ROOT / "target/tensorrt-ui/maven.log"),
            steps[0].command[log_option + 1],
        )
        self.assertIn("-Dlizzie.desktop.required=true", steps[0].command)
        self.assertIn(
            "-Dlizzie.desktop.evidence.dir="
            + str(run_local_ci.REPO_ROOT / "target/tensorrt-ui/probes"),
            steps[0].command,
        )
        self.assertIn(
            "-Dsurefire.reportsDirectory="
            + str(run_local_ci.REPO_ROOT / "target/tensorrt-ui/surefire-reports"),
            steps[0].command,
        )
        self.assertEqual(
            (
                (
                    "featurecat.lizzie.gui.TensorRtRepairAcceptanceTest",
                    "englishRepairFlow",
                ),
                (
                    "featurecat.lizzie.gui.TensorRtRepairAcceptanceTest",
                    "chineseRepairFlow",
                ),
            ),
            run_local_ci.TENSORRT_UI_REQUIRED_TESTS,
        )
        for profile in ("portable", "all"):
            with self.subTest(profile=profile), self.assertRaisesRegex(
                RuntimeError, "requires --profile windows"
            ):
                run_local_ci.build_steps(profile, "mvn", None, None, "tensorrt-ui")

    def test_tensorrt_ui_wrapper_maps_group_and_requires_jpackage(self):
        wrapper = (Path(__file__).parent / "run_local_ci.ps1").read_text(
            encoding="utf-8"
        )

        self.assertIn("'TensorRtUi'", wrapper)
        self.assertIn("'bin\\jpackage.exe'", wrapper)
        self.assertIn(
            "if ($Group -eq 'TensorRtUi') { 'tensorrt-ui' }", wrapper
        )
        self.assertIn("Get-Command py, python3, python", wrapper)

    def test_tensorrt_ui_gate_requires_preserved_maven_log(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            subprocess.run(["git", "init", "-q", temporary], check=True)
            subprocess.run(
                [
                    "git",
                    "-C",
                    temporary,
                    "-c",
                    "user.name=Test",
                    "-c",
                    "user.email=test@example.invalid",
                    "commit",
                    "--allow-empty",
                    "-qm",
                    "test fixture",
                ],
                check=True,
            )
            reports = root / "target/tensorrt-ui/surefire-reports"
            cases = "".join(
                f'<testcase classname="{classname}" name="{method}"/>'
                for classname, method in run_local_ci.TENSORRT_UI_REQUIRED_TESTS
            )
            xml = f'<testsuite tests="2">{cases}</testsuite>'
            args = run_local_ci.parse_args(
                [
                    "--profile",
                    "windows",
                    "--group",
                    "tensorrt-ui",
                    "--summary-dir",
                    str(root / "summary"),
                ]
            )

            def run_case(preserve_log: bool) -> int:
                statements = [
                    "import pathlib",
                    f"p = pathlib.Path(r'{reports}')",
                    "p.mkdir(parents=True, exist_ok=True)",
                    f"(p / 'TEST-tensorrt.xml').write_text('''{xml}''', encoding='utf-8')",
                ]
                if preserve_log:
                    statements.append(
                        f"pathlib.Path(r'{root / 'target/tensorrt-ui/maven.log'}').write_text('maven output', encoding='utf-8')"
                    )
                step = run_local_ci.Step(
                    "write TensorRT reports",
                    (run_local_ci.sys.executable, "-c", "; ".join(statements)),
                )
                with patch.object(run_local_ci, "build_steps", return_value=[step]):
                    return run_local_ci.run(args)

            with (
                patch.object(run_local_ci, "resolve_maven", return_value="mvn"),
                patch.object(run_local_ci, "java_major_version", return_value=(21, "Java21")),
                patch.object(run_local_ci, "REPO_ROOT", root),
                patch.dict(os.environ, {"DISPLAY": ":99"}),
            ):
                self.assertEqual(1, run_case(False))
                self.assertEqual(0, run_case(True))

    def test_syntax_gate_rejects_each_invalid_script_and_accepts_valid_selection(self):
        try:
            bash = run_local_ci.resolve_bash()
        except RuntimeError as unavailable:
            self.skipTest(str(unavailable))
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            scripts = [root / f"script {index}.sh" for index in range(3)]
            for script in scripts:
                script.write_text("true\n", encoding="utf-8")
            with patch.object(run_local_ci, "BASH_SYNTAX_FILES", tuple(map(str, scripts))):
                steps = [
                    step for step in run_local_ci.portable_steps("mvn", bash)
                    if step.name.startswith("Parse ")
                ]
            for invalid in (1, 2, None):
                with self.subTest(invalid=invalid):
                    if invalid is not None:
                        scripts[invalid].write_text("if then\n", encoding="utf-8")
                    args = run_local_ci.parse_args([
                        "--profile", "portable", "--group", "scripts",
                        "--bash", bash, "--summary-dir", str(root / "summary"),
                    ])
                    with patch.object(run_local_ci, "build_steps", return_value=list(steps)):
                        result = run_local_ci.run(args)
                    summary = json.loads((root / "summary/local-ci-summary.json").read_text())
                    self.assertEqual(0 if invalid is None else 1, result)
                    if invalid is not None:
                        failed = [s for s in summary["steps"] if s["status"] == "failed"]
                        self.assertEqual([f"Parse {scripts[invalid]}"], [s["name"] for s in failed])
                        scripts[invalid].write_text("true\n", encoding="utf-8")

    def test_required_execution_rejects_missing_skipped_and_failed_cases(self):
        required = (("critical.SmokeIT", "runs"), ("critical.NavigationTest", "focuses"))
        good = '<testcase classname="critical.SmokeIT" name="runs"/>'
        navigation = '<testcase classname="critical.NavigationTest" name="focuses"/>'
        optional = '<testcase classname="optional.WindowTest" name="window"><skipped/></testcase>'
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            reports = root / "failsafe-reports"
            reports.mkdir()
            report = reports / "TEST-cases.xml"
            with self.assertRaisesRegex(RuntimeError, "missing successful cases"):
                run_local_ci.collect_junit_summary(root, required)
            for bad in (
                '<testcase classname="unrelated.Test" name="runs"/>',
                '<testcase classname="critical.SmokeIT" name="different"/>',
                '<testcase classname="critical.SmokeIT" name="runs"><skipped/></testcase>',
                good + '<testcase classname="critical.SmokeIT" name="additional"><skipped/></testcase>',
                good + '<testcase classname="critical.SmokeIT" name="runs"><failure/></testcase>',
                '<testcase classname="critical.SmokeIT" name="runs"><error/></testcase>',
                good + '<testcase classname="optional.WindowTest" name="fails"><failure/></testcase>',
                good + '<testcase classname="optional.WindowTest" name="errors"><error/></testcase>',
            ):
                with self.subTest(case=bad):
                    report.write_text(f'<testsuite tests="3">{bad}{navigation}{optional}</testsuite>')
                    with self.assertRaisesRegex(RuntimeError, "Required JUnit execution"):
                        run_local_ci.collect_junit_summary(root, required)
            report.write_text(f'<testsuite tests="3" skipped="1">{good}{navigation}{optional}</testsuite>')
            self.assertEqual(
                run_local_ci.JunitSummary(suites=1, tests=3, skipped=1),
                run_local_ci.collect_junit_summary(root, required),
            )
            for status in ("failures", "errors"):
                report.write_text(
                    f'<testsuite tests="3" {status}="1">{good}{navigation}{optional}</testsuite>'
                )
                with self.subTest(status=status), self.assertRaisesRegex(RuntimeError, "JUnit reports contain"):
                    run_local_ci.collect_junit_summary(root, required)
            run_local_ci.reset_junit_reports(root)
            with self.assertRaisesRegex(RuntimeError, "missing successful cases"):
                run_local_ci.collect_junit_summary(root, required)
            reports.mkdir()
            report.write_text('<testsuite broken')
            with self.assertRaisesRegex(RuntimeError, "Unable to parse JUnit report"):
                run_local_ci.collect_junit_summary(root, required)

    def test_java_gate_fails_when_successful_commands_leave_no_required_evidence(self):
        with tempfile.TemporaryDirectory() as temporary:
            args = run_local_ci.parse_args([
                "--profile", "portable", "--group", "java", "--summary-dir", temporary,
            ])
            steps = [run_local_ci.Step("successful command", (run_local_ci.sys.executable, "-c", "pass"))]
            target = Path(temporary) / "target"
            stale = target / "failsafe-reports" / "TEST-stale.xml"
            stale.parent.mkdir(parents=True)
            classname, name = run_local_ci.JAVA_REQUIRED_TESTS[0]
            stale.write_text(f'<testsuite tests="1"><testcase classname="{classname}" name="{name}"/></testsuite>')
            with (
                patch.object(run_local_ci, "resolve_maven", return_value="mvn"),
                patch.object(run_local_ci, "java_major_version", return_value=(21, "Java21")),
                patch.object(run_local_ci, "build_steps", return_value=steps),
                patch.object(run_local_ci, "reset_junit_reports", partial(run_local_ci.reset_junit_reports, target)),
                patch.object(run_local_ci, "collect_junit_summary", partial(run_local_ci.collect_junit_summary, target)),
            ):
                self.assertEqual(1, run_local_ci.run(args))
            summary = json.loads((Path(temporary) / "local-ci-summary.json").read_text())
            self.assertEqual("FAIL", summary["result"])

    def test_java_gate_requires_native_dpapi_success_on_windows_for_every_profile(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            target = root / "target"
            report = target / "surefire-reports" / "TEST-credentials.xml"
            logging_class, logging_name = run_local_ci.JAVA_REQUIRED_TESTS[0]
            native_class, native_name = run_local_ci.WINDOWS_JAVA_REQUIRED_TESTS[0]

            def complete_step(command, **kwargs):
                report.parent.mkdir(parents=True, exist_ok=True)
                native_case = (
                    f'<testcase classname="{native_class}" name="{native_name}">{status}</testcase>'
                    if status != "missing" else ""
                )
                report.write_text(
                    f'<testsuite tests="{1 + bool(native_case)}" skipped="{int(status == "<skipped/>")}" '
                    f'failures="{int(status == "<failure/>")}" errors="{int(status == "<error/>")}">'
                    f'<testcase classname="{logging_class}" name="{logging_name}"/>{native_case}</testsuite>',
                    encoding="utf-8",
                )
                return subprocess.CompletedProcess(command, 0)

            for host in ("win32", "linux"):
                for profile in ("windows", "portable", "all"):
                    statuses = ("", "missing", "<skipped/>")
                    if host == "win32":
                        statuses += ("<failure/>", "<error/>")
                    for status in statuses:
                        with (
                            self.subTest(host=host, profile=profile, status=status),
                            patch.object(run_local_ci.sys, "platform", host),
                            patch.object(run_local_ci.platform, "platform", return_value=host),
                            patch.object(run_local_ci, "java_major_version", return_value=(21, "Java21")),
                            patch.object(run_local_ci, "git_output", return_value="fixture"),
                            patch.object(run_local_ci.subprocess, "run", side_effect=complete_step),
                            patch.object(run_local_ci, "reset_junit_reports", partial(run_local_ci.reset_junit_reports, target)),
                            patch.object(run_local_ci, "collect_junit_summary", partial(run_local_ci.collect_junit_summary, target)),
                        ):
                            args = run_local_ci.parse_args([
                                "--profile", profile, "--group", "java", "--maven", "mvn",
                                "--summary-dir", str(root / "summary"),
                            ])
                            expected = int(host == "win32" and status != "")
                            self.assertEqual(expected, run_local_ci.run(args))

    def test_collect_junit_summary_combines_surefire_and_failsafe(self):
        with tempfile.TemporaryDirectory() as temporary:
            target = Path(temporary)
            surefire = target / "surefire-reports"
            failsafe = target / "failsafe-reports"
            surefire.mkdir()
            failsafe.mkdir()
            (surefire / "TEST-unit.xml").write_text(
                '<testsuite tests="5" failures="1" errors="0" skipped="2"/>',
                encoding="utf-8",
            )
            (failsafe / "TEST-it.xml").write_text(
                '<testsuite tests="2" failures="0" errors="1" skipped="0"/>',
                encoding="utf-8",
            )
            with self.assertRaises(run_local_ci.RequiredJunitExecutionError) as failure:
                run_local_ci.collect_junit_summary(target)
            self.assertEqual(
                run_local_ci.JunitSummary(
                    suites=2, tests=7, failures=1, errors=1, skipped=2
                ),
                failure.exception.summary,
            )

    def test_reset_junit_reports_removes_stale_results_only(self):
        with tempfile.TemporaryDirectory() as temporary:
            target = Path(temporary)
            surefire = target / "surefire-reports"
            failsafe = target / "failsafe-reports"
            classes = target / "classes"
            surefire.mkdir()
            failsafe.mkdir()
            classes.mkdir()
            (surefire / "TEST-stale.xml").write_text("stale", encoding="utf-8")
            (failsafe / "TEST-stale.xml").write_text("stale", encoding="utf-8")
            (classes / "keep.class").write_text("keep", encoding="utf-8")

            run_local_ci.reset_junit_reports(target)

            self.assertFalse(surefire.exists())
            self.assertFalse(failsafe.exists())
            self.assertTrue((classes / "keep.class").is_file())

    def test_setup_failure_cannot_be_reported_as_pass(self):
        self.assertEqual("FAIL", run_local_ci.overall_result(False, []))
        self.assertEqual("PASS", run_local_ci.overall_result(True, []))
        failed = run_local_ci.StepResult("failed", ["false"], "failed", 1, 0.1)
        self.assertEqual("FAIL", run_local_ci.overall_result(True, [failed]))

    def test_deduplicate_steps_preserves_first_occurrence(self):
        first = run_local_ci.Step("first", ("python", "check.py"))
        duplicate = run_local_ci.Step("duplicate", ("python", "check.py"))
        second = run_local_ci.Step("second", ("git", "diff", "--check"))
        self.assertEqual(
            [first, second], run_local_ci.deduplicate_steps([first, duplicate, second])
        )

    def test_windows_wsl_bash_launcher_is_rejected(self):
        self.assertTrue(
            run_local_ci.is_windows_wsl_bash_launcher(
                r"C:\Windows\System32\bash.exe", windows=True
            )
        )
        self.assertTrue(
            run_local_ci.is_windows_wsl_bash_launcher(
                r"C:\Users\Tester\AppData\Local\Microsoft\WindowsApps\bash.exe",
                windows=True,
            )
        )
        self.assertFalse(
            run_local_ci.is_windows_wsl_bash_launcher(
                r"C:\Program Files\Git\bin\bash.exe", windows=True
            )
        )
        self.assertFalse(
            run_local_ci.is_windows_wsl_bash_launcher(
                "/usr/bin/bash", windows=False
            )
        )

    def test_resolve_bash_rejects_windows_app_execution_alias(self):
        alias = r"C:\Users\Tester\AppData\Local\Microsoft\WindowsApps\bash.exe"
        with (
            patch.dict(os.environ, {"LIZZIE_BASH": ""}),
            patch.object(run_local_ci.os, "name", "nt"),
            patch.object(run_local_ci, "Path") as path_type,
            patch.object(run_local_ci.shutil, "which", return_value=alias),
        ):
            path_type.return_value.__truediv__.return_value.is_file.return_value = False
            with self.assertRaisesRegex(RuntimeError, "Set LIZZIE_BASH or add Git Bash"):
                run_local_ci.resolve_bash()

    def test_resolve_maven_prefers_the_explicit_override(self):
        with patch.dict(os.environ, {"LIZZIE_MAVEN": "  /opt/maven/bin/mvn  "}):
            self.assertEqual("/opt/maven/bin/mvn", run_local_ci.resolve_maven())

    def test_resolve_maven_runs_the_wrapper_and_never_maven_on_path(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for name in ("mvnw", "mvnw.cmd"):
                (root / name).write_text("", encoding="utf-8")
            for os_name, script in (("posix", "mvnw"), ("nt", "mvnw.cmd")):
                with (
                    self.subTest(os_name=os_name),
                    patch.dict(os.environ, {"LIZZIE_MAVEN": ""}),
                    patch.object(run_local_ci, "REPO_ROOT", root),
                    patch.object(run_local_ci.os, "name", os_name),
                    patch.object(run_local_ci.shutil, "which", return_value="/usr/bin/mvn") as which,
                ):
                    self.assertEqual(str(root / script), run_local_ci.resolve_maven())
                    which.assert_not_called()

    def test_resolve_maven_names_the_missing_wrapper_and_the_override(self):
        with (
            tempfile.TemporaryDirectory() as temporary,
            patch.dict(os.environ, {"LIZZIE_MAVEN": ""}),
            patch.object(run_local_ci, "REPO_ROOT", Path(temporary)),
        ):
            with self.assertRaisesRegex(RuntimeError, r"Maven Wrapper .*mvnw.* LIZZIE_MAVEN"):
                run_local_ci.resolve_maven()

    def test_dry_run_plans_the_maven_that_a_real_run_uses(self):
        with tempfile.TemporaryDirectory() as temporary:
            args = run_local_ci.parse_args([
                "--profile", "portable", "--group", "java", "--dry-run", "--summary-dir", temporary,
            ])
            with (
                patch.dict(os.environ, {"LIZZIE_MAVEN": "/opt/maven/bin/mvn"}),
                patch.object(run_local_ci, "java_major_version") as java_version,
            ):
                self.assertEqual(0, run_local_ci.run(args))
                java_version.assert_not_called()
            summary = json.loads((Path(temporary) / "local-ci-summary.json").read_text(encoding="utf-8"))
            maven_steps = [step["command"] for step in summary["steps"]
                           if step["command"][0] != "git"]
            self.assertTrue(maven_steps)
            self.assertTrue(all(command[0] == "/opt/maven/bin/mvn" for command in maven_steps))


    def test_desktop_fails_closed_without_display_on_linux_and_dry_run_remains_planning(self):
        with tempfile.TemporaryDirectory() as temporary:
            args = run_local_ci.parse_args([
                "--profile", "portable", "--group", "desktop", "--summary-dir", temporary,
            ])
            with (
                patch.object(run_local_ci.sys, "platform", "linux"),
                patch.dict(os.environ, {"DISPLAY": ""}),
            ):
                self.assertEqual(1, run_local_ci.run(args))
            summary = json.loads((Path(temporary) / "local-ci-summary.json").read_text())
            self.assertEqual("FAIL", summary["result"])

            dry_run_args = run_local_ci.parse_args([
                "--profile", "portable", "--group", "desktop", "--dry-run", "--summary-dir", temporary,
            ])
            with (
                patch.object(run_local_ci.sys, "platform", "linux"),
                patch.dict(os.environ, {"DISPLAY": ""}),
            ):
                self.assertEqual(0, run_local_ci.run(dry_run_args))
            summary = json.loads((Path(temporary) / "local-ci-summary.json").read_text())
            self.assertEqual("PASS", summary["result"])
            self.assertEqual("not executed", summary["junit_status"])
            self.assertTrue(all(s["status"] == "planned" for s in summary["steps"]))

    def test_desktop_gate_fails_when_successful_commands_leave_no_required_evidence(self):
        with tempfile.TemporaryDirectory() as temporary:
            subprocess.run(["git", "init", "-q", temporary], check=True)
            subprocess.run(
                ["git", "-C", temporary, "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                 "commit", "--allow-empty", "-qm", "test fixture"], check=True,
            )
            args = run_local_ci.parse_args([
                "--profile", "portable", "--group", "desktop", "--summary-dir", temporary,
            ])
            target = Path(temporary) / "target"
            desktop_reports = target / "desktop-smoke" / "surefire-reports"
            desktop_reports.mkdir(parents=True)
            stale = desktop_reports / "TEST-stale.xml"
            stale.write_text('<testsuite tests="1"><testcase classname="stale" name="stale"/></testsuite>')

            required = run_local_ci.DESKTOP_REQUIRED_TESTS
            winrate = (
                "featurecat.lizzie.gui.OfflineWinrateNavigationAcceptanceTest",
                "opensAndNavigatesSgfBeforeAnyEngineHasStarted",
            )
            self.assertIn(winrate, required)

            def suite_xml(*cases: tuple[tuple[str, str], str]) -> str:
                testcases = "".join(
                    f'<testcase classname="{case[0]}" name="{case[1]}">{status}</testcase>'
                    for case, status in cases
                )
                skipped = sum(status == "<skipped/>" for _, status in cases)
                return f'<testsuite tests="{len(cases)}" skipped="{skipped}">{testcases}</testsuite>'

            def make_step(xml_content: str | None = None) -> list[run_local_ci.Step]:
                if xml_content is None:
                    cmd = (run_local_ci.sys.executable, "-c", "pass")
                else:
                    script = (
                        "import pathlib; "
                        f"p = pathlib.Path(r'{desktop_reports}'); "
                        "p.mkdir(parents=True, exist_ok=True); "
                        f"(p / 'TEST-desktop.xml').write_text('''{xml_content}''', encoding='utf-8')"
                    )
                    cmd = (run_local_ci.sys.executable, "-c", script)
                return [run_local_ci.Step("mock desktop run", cmd)]

            with (
                patch.object(run_local_ci, "resolve_maven", return_value="mvn"),
                patch.object(run_local_ci, "java_major_version", return_value=(21, "Java21")),
                patch.object(run_local_ci, "REPO_ROOT", Path(temporary)),
                patch.dict(os.environ, {"DISPLAY": ":99"}),
            ):
                with patch.object(run_local_ci, "build_steps", return_value=make_step(None)):
                    self.assertEqual(1, run_local_ci.run(args))
                    summary = json.loads((Path(temporary) / "local-ci-summary.json").read_text())
                    self.assertEqual("FAIL", summary["result"])
                    self.assertEqual(0, summary["junit"]["tests"])
                    self.assertFalse(stale.exists())

                missing_winrate = suite_xml(
                    *((case, "") for case in required if case != winrate),
                )
                with patch.object(run_local_ci, "build_steps", return_value=make_step(missing_winrate)):
                    self.assertEqual(1, run_local_ci.run(args))
                    summary = json.loads((Path(temporary) / "local-ci-summary.json").read_text())
                    self.assertEqual("FAIL", summary["result"])
                    self.assertEqual(len(run_local_ci.DESKTOP_REQUIRED_TESTS) - 1, summary["junit"]["tests"])
                    self.assertEqual(0, summary["junit"]["skipped"])

                skipped_winrate = suite_xml(
                    *((case, "<skipped/>" if case == winrate else "") for case in required),
                )
                with patch.object(run_local_ci, "build_steps", return_value=make_step(skipped_winrate)):
                    self.assertEqual(1, run_local_ci.run(args))
                    summary = json.loads((Path(temporary) / "local-ci-summary.json").read_text())
                    self.assertEqual("FAIL", summary["result"])
                    self.assertEqual(len(run_local_ci.DESKTOP_REQUIRED_TESTS), summary["junit"]["tests"])
                    self.assertEqual(1, summary["junit"]["skipped"])

                pass_xml = suite_xml(
                    *((case, "") for case in required),
                )
                with patch.object(run_local_ci, "build_steps", return_value=make_step(pass_xml)):
                    self.assertEqual(0, run_local_ci.run(args))
                    summary = json.loads((Path(temporary) / "local-ci-summary.json").read_text())
                    self.assertEqual("PASS", summary["result"])
                    self.assertEqual(len(run_local_ci.DESKTOP_REQUIRED_TESTS), summary["junit"]["tests"])

                # Check every manifest omission at its responsible parser boundary;
                # the cases above retain the full runner-to-summary controls.
                for missing in required:
                    incomplete = suite_xml(*((case, "") for case in required if case != missing))
                    (desktop_reports / "TEST-desktop.xml").write_text(incomplete, encoding="utf-8")
                    with self.subTest(missing=missing), self.assertRaisesRegex(
                        run_local_ci.RequiredJunitExecutionError, "missing successful cases"
                    ):
                        run_local_ci.collect_junit_summary(target / "desktop-smoke", required)


    def test_engine_process_and_desktop_races_reject_missing_or_skipped_required_cases(self):
        for group, directory, required in (
            ("engine-process", "engine-process-smoke", run_local_ci.ENGINE_PROCESS_REQUIRED_TESTS),
            ("desktop-races", "desktop-smoke/races", run_local_ci.DESKTOP_RACE_REQUIRED_TESTS),
            ("native-clipboard", "native-clipboard", run_local_ci.NATIVE_CLIPBOARD_REQUIRED_TESTS),
        ):
            with self.subTest(group=group):
                self.check_required_display_cases(group, directory, required)

    def check_required_display_cases(self, group, directory, required):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            subprocess.run(["git", "init", "-q", temporary], check=True)
            subprocess.run(
                [
                    "git",
                    "-C",
                    temporary,
                    "-c",
                    "user.name=Test",
                    "-c",
                    "user.email=test@example.invalid",
                    "commit",
                    "--allow-empty",
                    "-qm",
                    "test fixture",
                ],
                check=True,
            )
            process_reports = root / "target" / directory / "surefire-reports"
            desktop_report = root / "target/desktop-smoke/surefire-reports/TEST-stale.xml"
            java_report = root / "target/surefire-reports/TEST-stale.xml"
            process_reports.mkdir(parents=True)
            desktop_report.parent.mkdir(parents=True)
            java_report.parent.mkdir(parents=True)
            desktop_report.write_text("desktop", encoding="utf-8")
            java_report.write_text("java", encoding="utf-8")

            def suite_xml(
                cases: tuple[tuple[str, str], ...], skipped: tuple[str, str] | None = None
            ) -> str:
                testcases = "".join(
                    f'<testcase classname="{classname}" name="{method}">'
                    + ("<skipped/>" if (classname, method) == skipped else "")
                    + "</testcase>"
                    for classname, method in cases
                )
                skipped_count = int(skipped is not None)
                return (
                    f'<testsuite tests="{len(cases)}" skipped="{skipped_count}">'
                    f"{testcases}</testsuite>"
                )

            def run_with_report(xml_content: str) -> tuple[int, dict[str, object]]:
                script = (
                    "import pathlib; "
                    f"p = pathlib.Path(r'{process_reports}'); "
                    "p.mkdir(parents=True, exist_ok=True); "
                    f"(p / 'TEST-process.xml').write_text('''{xml_content}''', encoding='utf-8')"
                )
                args = run_local_ci.parse_args(
                    [
                        "--profile",
                        "portable",
                        "--group",
                        group,
                        "--summary-dir",
                        str(root / "summary"),
                    ]
                )
                with (
                    patch.object(run_local_ci, "resolve_maven", return_value="mvn"),
                    patch.object(run_local_ci, "java_major_version", return_value=(21, "Java21")),
                    patch.object(
                        run_local_ci,
                        "build_steps",
                        return_value=[
                            run_local_ci.Step(
                                "write process reports",
                                (run_local_ci.sys.executable, "-c", script),
                            )
                        ],
                    ),
                    patch.object(run_local_ci, "REPO_ROOT", root),
                    patch.object(run_local_ci.sys, "platform", "darwin" if group == "native-clipboard"
                                 else run_local_ci.sys.platform),
                    patch.dict(os.environ, {"DISPLAY": ":99"}),
                ):
                    result = run_local_ci.run(args)
                summary = json.loads(
                    (root / "summary/local-ci-summary.json").read_text(encoding="utf-8")
                )
                return result, summary

            result, summary = run_with_report(suite_xml(required[:-1]))
            self.assertEqual(1, result)
            self.assertEqual("FAIL", summary["result"])
            self.assertEqual(len(required) - 1, summary["junit"]["tests"])
            self.assertTrue(desktop_report.is_file())
            self.assertTrue(java_report.is_file())

            result, summary = run_with_report(suite_xml(required, required[-1]))
            self.assertEqual(1, result)
            self.assertEqual("FAIL", summary["result"])
            self.assertEqual(1, summary["junit"]["skipped"])

            result, summary = run_with_report(suite_xml(required))
            self.assertEqual(0, result)
            self.assertEqual("PASS", summary["result"])
            self.assertEqual(len(required), summary["junit"]["tests"])

            # The command succeeds and all required cases pass, but another test fails.
            # Maven's failure-ignore settings must never turn this into a passing gate.
            for status, count in (("failure", "failures"), ("error", "errors")):
                failed_report = suite_xml(required).replace(
                    f'tests="{len(required)}" skipped="0"',
                    f'tests="{len(required) + 1}" skipped="0" {count}="1"',
                ).replace(
                    "</testsuite>",
                    f'<testcase classname="other.Test" name="fails"><{status}/></testcase></testsuite>',
                )
                with self.subTest(status=status):
                    result, summary = run_with_report(failed_report)
                    self.assertEqual(1, result)
                    self.assertEqual("FAIL", summary["result"])
                    self.assertEqual(1, summary["junit"][count])
                    self.assertTrue(all(step["status"] == "passed" for step in summary["steps"]))

    def test_desktop_and_java_and_nonjava_report_isolation(self):
        with tempfile.TemporaryDirectory() as temporary:
            subprocess.run(["git", "init", "-q", temporary], check=True)
            subprocess.run(
                ["git", "-C", temporary, "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                 "commit", "--allow-empty", "-qm", "test fixture"], check=True,
            )
            target = Path(temporary) / "target"
            java_reports = target / "surefire-reports"
            desktop_reports = target / "desktop-smoke" / "surefire-reports"
            java_reports.mkdir(parents=True)
            desktop_reports.mkdir(parents=True)
            java_stale = java_reports / "TEST-java-stale.xml"
            desktop_stale = desktop_reports / "TEST-desktop-stale.xml"
            java_stale.write_text("stale-java", encoding="utf-8")
            desktop_stale.write_text("stale-desktop", encoding="utf-8")

            pass_xml = (
                f'<testsuite tests="{len(run_local_ci.DESKTOP_REQUIRED_TESTS)}">'
                + "".join(
                    f'<testcase classname="{classname}" name="{method}"/>'
                    for classname, method in run_local_ci.DESKTOP_REQUIRED_TESTS
                )
                + "</testsuite>"
            )
            write_script = (
                "import pathlib; "
                f"p = pathlib.Path(r'{desktop_reports}'); "
                "p.mkdir(parents=True, exist_ok=True); "
                f"(p / 'TEST-pass.xml').write_text('''{pass_xml}''', encoding='utf-8')"
            )
            desktop_step = [
                run_local_ci.Step(
                    "write desktop reports",
                    (run_local_ci.sys.executable, "-c", write_script),
                )
            ]

            args_desktop = run_local_ci.parse_args([
                "--profile", "portable", "--group", "desktop", "--summary-dir", temporary,
            ])
            with (
                patch.object(run_local_ci, "resolve_maven", return_value="mvn"),
                patch.object(run_local_ci, "java_major_version", return_value=(21, "Java21")),
                patch.object(run_local_ci, "build_steps", return_value=desktop_step),
                patch.object(run_local_ci, "REPO_ROOT", Path(temporary)),
                patch.dict(os.environ, {"DISPLAY": ":99"}),
            ):
                self.assertEqual(0, run_local_ci.run(args_desktop))
                # Desktop stale was wiped, fresh written, and java stale is UNTOUCHED
                self.assertFalse(desktop_stale.exists())
                self.assertTrue(java_stale.is_file())
                self.assertEqual("stale-java", java_stale.read_text(encoding="utf-8"))
                self.assertTrue((desktop_reports / "TEST-pass.xml").is_file())

            # Non-Java group preserves all reports and avoids Java
            noop_step = [run_local_ci.Step("noop", (run_local_ci.sys.executable, "-c", "pass"))]
            args_repo = run_local_ci.parse_args([
                "--profile", "portable", "--group", "repository", "--summary-dir", temporary,
            ])
            with patch.object(run_local_ci, "build_steps", return_value=noop_step):
                self.assertEqual(0, run_local_ci.run(args_repo))
                self.assertTrue(java_stale.is_file())
                self.assertEqual("stale-java", java_stale.read_text(encoding="utf-8"))
                self.assertTrue((desktop_reports / "TEST-pass.xml").is_file())
                summary = json.loads((Path(temporary) / "local-ci-summary.json").read_text())
                self.assertEqual("not executed", summary["junit_status"])
                self.assertEqual("not executed", summary["java"])


if __name__ == "__main__":
    unittest.main()
