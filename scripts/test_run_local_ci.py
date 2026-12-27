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
from fnmatch import fnmatchcase
from functools import partial
from unittest.mock import patch

from scripts import run_local_ci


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

    def test_java_parts_run_every_test_class_exactly_once(self):
        # Applies the patterns each part gives Surefire to the real test tree, so a new class that
        # no part or more than one part would run fails here.
        test_root = run_local_ci.REPO_ROOT / "src" / "test" / "java"
        classes = run_local_ci.java_test_classes(test_root)
        integration = {name for name in classes
                       if run_local_ci.matches_class_name(name, run_local_ci.FAILSAFE_CLASS_NAMES)}
        self.assertTrue(integration)

        def matches(name, patterns):
            path = name.replace(".", "/") + ".java"
            return any(re.fullmatch(re.escape(pattern).replace(r"/\*\*/", "/(?:.*/)?").replace(r"\*\*/", "(?:.*/)?")
                                    .replace(r"/\*\*", "/.*").replace(r"\*", "[^/]*"), path) for pattern in patterns)

        for profile in ("portable", "windows"):
            ran = {}
            for part in run_local_ci.GROUP_PARTS["java"]:
                step, = run_local_ci.build_steps(profile, "mvn", None, None, "java", part)
                self.assertEqual("verify", step.command[-1])
                self.assertNotIn("-Djacoco.skip=true", step.command)
                options = dict(arg[2:].split("=", 1) for arg in step.command if arg.startswith("-D"))
                includes = options.get("surefire.includes")
                excludes = options.get("surefire.excludes")
                self.assertNotEqual("test" in options, includes is not None or excludes is not None)
                ran[part] = {
                    name for name in classes - integration
                    if (includes is None or matches(name, includes.split(",")))
                    and (excludes is None or not matches(name, excludes.split(",")))
                }
                if excludes is not None:
                    self.assertIn("**/*$*", excludes.split(","), "keep Surefire's default exclude")
                if part in run_local_ci.JAVA_LIFECYCLE_PARTS:
                    # -Dtest replaces both patterns; the next test looks at the methods it names.
                    self.assertTrue(includes is None and excludes is None)
                    ran[part] = {options["test"].split("#")[0].split(",")[0]}
                if options["skipITs"] == "false":
                    ran[part] |= integration
                self.assertTrue(ran[part])
                self.assertEqual({name for name in classes if part in run_local_ci.java_parts(name)}, ran[part])
            self.assertEqual(classes, set().union(*ran.values()))
            # Only the longest class is in two parts.
            self.assertEqual(len(classes) + 1, sum(map(len, ran.values())))

    def test_two_java_parts_share_the_methods_of_the_longest_class(self):
        name = run_local_ci.JAVA_LIFECYCLE_CLASS
        source = run_local_ci.REPO_ROOT / "src" / "test" / "java" / (name.replace(".", "/") + ".java")
        text = source.read_text(encoding="utf-8")
        methods = run_local_ci.java_test_methods(text)
        self.assertEqual(len(run_local_ci.JUNIT_TEST_ANNOTATION.findall(text)), len(methods))

        def selected(part):
            """What -Dtest names: "Class#*a+*b", or "Class" and, after "!", what it leaves out."""
            option, = (arg for arg in run_local_ci.java_part_arguments(part) if arg.startswith("-Dtest="))
            chosen, _, dropped = option.removeprefix("-Dtest=").partition(",!")
            def matching(selector):
                classname, _, patterns = selector.partition("#")
                self.assertEqual(name, classname)
                return {method for method in methods
                        if not patterns or any(fnmatchcase(method, pattern) for pattern in patterns.split("+"))}
            return matching(chosen) - (matching(dropped) if dropped else set())

        first, second = map(selected, run_local_ci.JAVA_LIFECYCLE_PARTS)
        self.assertEqual(methods, first | second)
        self.assertFalse(first & second)
        # A job that is much longer than the other brings back the wait that the parts are for.
        self.assertGreater(min(len(first), len(second)), len(methods) // 3)
        for part, chosen in zip(run_local_ci.JAVA_LIFECYCLE_PARTS, (first, second)):
            self.assertEqual({method for method in methods if run_local_ci.java_lifecycle_part(method) == part}, chosen)

    def test_java_part_reports_must_match_the_part(self):
        engine, other = "featurecat.lizzie.analysis.OneTest", "featurecat.lizzie.gui.TwoTest"
        acceptance = "featurecat.lizzie.analysis.ThreeIT"
        lifecycle = run_local_ci.JAVA_LIFECYCLE_CLASS
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            tests = root / "tests"
            for name in (engine, lifecycle, other, acceptance, "featurecat.lizzie.gui.TestHelper"):
                source = tests / (name.replace(".", "/") + ".java")
                source.parent.mkdir(parents=True, exist_ok=True)
                source.write_text("class X {}\n" if name.endswith("Helper") else "class X {\n  @Test\n  void a() {}\n}\n",
                                  encoding="utf-8")
            for part, reports, message in (
                ("engine", [engine], None),
                ("engine", [engine + "$Nested"], None),
                ("engine", [], "without a report: " + re.escape(engine)),
                ("engine", [engine, other], "of another part: " + re.escape(other)),
                ("engine", [engine, lifecycle], "of another part: " + re.escape(lifecycle)),
                ("lifecycle-1", [], "classes without a report: " + re.escape(lifecycle)),
                ("lifecycle-2", [], "classes without a report: " + re.escape(lifecycle)),
                ("lifecycle-2", [lifecycle, engine], "of another part: " + re.escape(engine)),
                ("rest", [other, acceptance], None),
                ("rest", [other], "without a report: " + re.escape(acceptance)),
                ("rest", [acceptance], "without a report: " + re.escape(other)),
            ):
                with self.subTest(part=part, reports=reports):
                    target = root / "target"
                    run_local_ci.reset_junit_reports(target)
                    for name in reports:
                        folder = target / ("failsafe-reports" if name.endswith("IT") else "surefire-reports")
                        folder.mkdir(parents=True, exist_ok=True)
                        (folder / f"TEST-{name}.xml").write_text("<testsuite/>", encoding="utf-8")
                    if message is None:
                        run_local_ci.require_java_part_reports(part, target, tests)
                    else:
                        with self.assertRaisesRegex(RuntimeError, message):
                            run_local_ci.require_java_part_reports(part, target, tests)

    def test_reports_of_the_longest_class_must_match_the_methods_of_the_part(self):
        name = run_local_ci.JAVA_LIFECYCLE_CLASS
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "tests" / (name.replace(".", "/") + ".java")
            source.parent.mkdir(parents=True)
            source.write_text(
                "class X {\n  @Test\n  void one() {}\n\n  /** A comment with a call(). */\n  @ParameterizedTest\n"
                "  @MethodSource(\"rows\")\n  void three(boolean on, Path root) throws Exception {}\n\n"
                "  @Test\n  void two() {}\n\n  void helper() {}\n}\n", encoding="utf-8")
            report = root / "target/surefire-reports" / f"TEST-{name}.xml"
            report.parent.mkdir(parents=True)
            for part, cases, message in (
                ("lifecycle-1", ["one", "three(boolean, Path)[1]", "three(boolean, Path)[2]"], None),
                ("lifecycle-2", ["two"], None),
                ("lifecycle-1", ["one"], "methods without a report: three$"),
                ("lifecycle-2", [], "methods without a report: two$"),
                ("lifecycle-2", ["two", "one"], "methods of another part: one$"),
                ("lifecycle-1", ["one", "three(boolean, Path)[1]", "two"], "methods of another part: two$"),
            ):
                with self.subTest(part=part, cases=cases):
                    report.write_text("<testsuite>" + "".join(f'<testcase name="{case}"/>' for case in cases)
                                      + "</testsuite>", encoding="utf-8")
                    if message is None:
                        run_local_ci.require_java_part_reports(part, root / "target", root / "tests")
                    else:
                        with self.assertRaisesRegex(RuntimeError, message):
                            run_local_ci.require_java_part_reports(part, root / "target", root / "tests")

    def test_a_java_part_fails_when_one_of_its_classes_did_not_run(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "src/test/java/featurecat/lizzie/util/LostTest.java"
            source.parent.mkdir(parents=True)
            source.write_text("class LostTest {\n  @Test\n  void a() {}\n}\n", encoding="utf-8")
            target = root / "target"
            with (
                patch.object(run_local_ci, "REPO_ROOT", root),
                patch.object(run_local_ci.sys, "platform", "linux"),
                patch.object(run_local_ci.platform, "platform", return_value="linux"),
                patch.object(run_local_ci, "java_major_version", return_value=(21, "Java21")),
                patch.object(run_local_ci, "git_output", return_value="fixture"),
                patch.object(run_local_ci, "build_steps", side_effect=lambda *_: []),
                patch.object(run_local_ci.subprocess, "run", return_value=subprocess.CompletedProcess((), 0)),
                patch.object(run_local_ci, "reset_junit_reports", partial(run_local_ci.reset_junit_reports, target)),
                patch.object(run_local_ci, "collect_junit_summary", partial(run_local_ci.collect_junit_summary, target)),
            ):
                def result():
                    return run_local_ci.run(run_local_ci.parse_args([
                        "--profile", "portable", "--group", "java", "--part", "engine", "--maven", "mvn",
                        "--summary-dir", str(root / "summary"),
                    ]))
                self.assertEqual(1, result())

                def write_report(*_args, **_options):
                    (target / "surefire-reports").mkdir(parents=True)
                    (target / "surefire-reports/TEST-featurecat.lizzie.util.LostTest.xml").write_text(
                        '<testsuite tests="1"><testcase classname="featurecat.lizzie.util.LostTest" name="a"/></testsuite>',
                        encoding="utf-8")
                    return subprocess.CompletedProcess((), 0)
                with patch.object(run_local_ci.subprocess, "run", side_effect=write_report):
                    self.assertEqual(0, result())
            summary = json.loads((root / "summary/local-ci-summary.json").read_text(encoding="utf-8"))
            self.assertEqual("engine", summary["part"])

    def test_required_java_cases_belong_to_one_part_each(self):
        self.assertEqual([("rest",)], [run_local_ci.java_parts(name) for name, _ in run_local_ci.JAVA_REQUIRED_TESTS])
        self.assertEqual([("engine",)],
                         [run_local_ci.java_parts(name) for name, _ in run_local_ci.WINDOWS_JAVA_REQUIRED_TESTS])

    def test_desktop_parts_split_the_registered_classes(self):
        races, rest = (run_local_ci.desktop_part_tests(part) for part in run_local_ci.GROUP_PARTS["desktop"])
        self.assertEqual(set(run_local_ci.DESKTOP_RACE_METHODS), set(races))
        self.assertTrue(rest)
        self.assertFalse(races.keys() & rest.keys())
        self.assertEqual(run_local_ci.DESKTOP_TESTS, {**races, **rest})
        self.assertEqual(run_local_ci.DESKTOP_TESTS, run_local_ci.desktop_part_tests("all"))
        for part, selections in (("races", races), ("rest", rest)):
            step, = run_local_ci.build_steps("portable", "mvn", None, None, "desktop", part)
            self.assertIn(f"-Dtest={run_local_ci.surefire_test_selection(selections)}", step.command)

    def test_the_powershell_wrapper_takes_every_part(self):
        wrapper = (run_local_ci.REPO_ROOT / "scripts" / "run_local_ci.ps1").read_text(encoding="utf-8")
        values = re.search(r"\[ValidateSet\(([^)]*)\)\]\s+\[string\]\$Part = 'All'", wrapper)[1]
        parts = dict.fromkeys(part for parts in run_local_ci.GROUP_PARTS.values() for part in parts)
        self.assertEqual(["all", *parts], [value.strip(" '").lower() for value in values.split(",")])

    def test_a_part_of_another_group_is_rejected(self):
        for group, part in (("scripts", "rest"), ("java", "races"), ("desktop", "engine"), ("desktop", "lifecycle-1"), ("desktop-races", "races")):
            with self.subTest(group=group, part=part), patch("sys.stderr"), self.assertRaises(SystemExit):
                run_local_ci.parse_args(["--group", group, "--part", part])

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
