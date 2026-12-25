#!/usr/bin/env python3
"""Focused tests for the local desktop acceptance runner."""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import os
import stat
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock


SCRIPT_DIR = Path(__file__).resolve().parent
MODULE_PATH = SCRIPT_DIR / "run_acceptance.py"
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))
SPEC = importlib.util.spec_from_file_location("run_acceptance", MODULE_PATH)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError(f"Unable to load {MODULE_PATH}")
MODULE = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = MODULE
SPEC.loader.exec_module(MODULE)


class FakeChild:
    def __init__(self, *, timeout: bool = False, return_code: int = 0) -> None:
        self.pid = 4242
        self.timeout = timeout
        self.return_code = return_code
        self.wait_calls = 0

    def wait(self, timeout: int | None = None) -> int:
        self.wait_calls += 1
        if self.timeout and timeout is not None and self.wait_calls == 1:
            raise MODULE.subprocess.TimeoutExpired(["mvn"], timeout)
        return self.return_code


class AcceptanceRunnerTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory(prefix="run-acceptance-test.")
        self.root = Path(self.temp.name).resolve()
        # The runner is Linux-only; its unit tests use a fake child on every host.
        self.killpg_patch = mock.patch.object(MODULE.os, "killpg", create=True)
        self.killpg_patch.start()
        self.addCleanup(self.killpg_patch.stop)
        self.sigkill_patch = mock.patch.object(MODULE.signal, "SIGKILL", 9, create=True)
        self.sigkill_patch.start()
        self.addCleanup(self.sigkill_patch.stop)
        self.engine = self.root / "katago"
        self.engine.write_bytes(b"engine")
        self.engine.chmod(self.engine.stat().st_mode | stat.S_IXUSR)
        self.model = self.root / "model.bin.gz"
        self.model.write_bytes(b"model")

    def tearDown(self) -> None:
        self.temp.cleanup()

    @staticmethod
    def sha256(path: Path) -> str:
        return hashlib.sha256(path.read_bytes()).hexdigest()

    def d4_closure(self) -> dict[str, Path]:
        archive = self.root / "katago.zip"
        archive.write_bytes(b"archive")
        config = self.root / "default_gtp.cfg"
        config.write_bytes(b"rules = chinese\n")
        catalog = self.root / "katago-assets.json"
        catalog_record = {
            "schemaVersion": 2,
            "katagoVersion": "1.18.1",
            "katagoReleaseTag": "v1.18.1",
            "katagoSourceCommit": "source-commit",
            "defaultModelId": "fixture-model",
            "models": {
                "fixture-model": {
                    "fileName": self.model.name,
                    "minimumKataGoVersion": "1.17.0",
                    "sizeBytes": self.model.stat().st_size,
                    "sha256": self.sha256(self.model),
                }
            },
            "assets": {
                "linux-cpu": {
                    "backend": "eigen",
                    "assetName": archive.name,
                    "sizeBytes": archive.stat().st_size,
                    "sha256": self.sha256(archive),
                }
            },
        }
        catalog.write_text(json.dumps(catalog_record), encoding="utf-8")
        manifest = self.root / "manifest.json"
        manifest_record = {
            "schemaVersion": 1,
            "catalog": {"path": str(catalog), "sha256": self.sha256(catalog)},
            "katago": {
                "version": "1.18.1",
                "releaseTag": "v1.18.1",
                "sourceCommit": "source-commit",
                "backend": "eigen",
                "archive": {
                    "fileName": archive.name,
                    "path": str(archive),
                    "sizeBytes": archive.stat().st_size,
                    "sha256": self.sha256(archive),
                },
                "executable": {
                    "path": str(self.engine),
                    "sizeBytes": self.engine.stat().st_size,
                    "sha256": self.sha256(self.engine),
                    "versionOutput": "KataGo v1.18.1\nUsing Eigen(CPU) backend",
                },
            },
            "model": {
                "id": "fixture-model",
                "fileName": self.model.name,
                "minimumKataGoVersion": "1.17.0",
                "path": str(self.model),
                "sizeBytes": self.model.stat().st_size,
                "sha256": self.sha256(self.model),
            },
            "config": {
                "sourceArchiveEntry": "default_gtp.cfg",
                "path": str(config),
                "sizeBytes": config.stat().st_size,
                "sha256": self.sha256(config),
            },
            "preparedAt": "2026-09-16T00:00:00+00:00",
            "networkUsed": False,
        }
        manifest.write_text(json.dumps(manifest_record), encoding="utf-8")
        return {"catalog": catalog, "config": config, "manifest": manifest}


    def args(self, **overrides: object) -> argparse.Namespace:
        values = {
            "scenario": None,
            "engine": self.engine,
            "model": self.model,
            "engine_config": None,
            "engine_manifest": None,
            "output": None,
            "timeout": 600,
        }
        values.update(overrides)
        return argparse.Namespace(**values)

    def test_implicit_plan_keeps_only_the_original_three_scenarios(self) -> None:
        plan = MODULE.build_plan(
            self.args(), self.root / "evidence", "/usr/bin/xvfb-run", "/usr/bin/mvn"
        )

        self.assertEqual(
            ("search", "settings", "quick-analysis"), plan.selected
        )
        selector = next(argument for argument in plan.command if argument.startswith("-Dtest="))
        self.assertEqual(
            "-Dtest="
            "FunctionSearchInputTest#chineseInputChain+englishInputChain+koreanInputChain,"
            "ConfigPersistenceAcceptanceTest#savesSettingAcrossRestart,"
            "QuickAnalysisAcceptanceIT#resumesForegroundAfterImportedGame+preservesExplicitPauseDuringQuickAnalysis",
            selector,
        )
        self.assertNotIn("SgfUiAcceptanceIT", selector)
        self.assertNotIn("RealCpuEngineAcceptanceIT", selector)
        self.assertIn("-Djacoco.skip=true", plan.command)

    def test_every_plan_runs_maven_under_its_own_window_manager(self) -> None:
        output = self.root / "evidence"
        for scenarios in (None, ["sgf-ui"]):
            with self.subTest(scenarios=scenarios):
                command = MODULE.build_plan(
                    self.args(scenario=scenarios), output, "/usr/bin/xvfb-run", "/usr/bin/mvn"
                ).command
                self.assertIn("-noreset", command[command.index("-s") + 1].split())
                shell = command.index("bash")
                self.assertEqual(
                    ("bash", "-euo", "pipefail", "-c", MODULE.WITH_WINDOW_MANAGER,
                     "with-window-manager", str(output / "window-manager.log"), "/usr/bin/mvn"),
                    command[shell:shell + 8],
                )

    RUNNING_OPENBOX = 'echo $$ > "$WM_PID"; exec /bin/sleep 30'
    # Not ready before openbox has written its pid, which the tests read.
    READY_XPROP = """[ -s "$WM_PID" ] && echo '_NET_SUPPORTING_WM_CHECK(WINDOW): window id # 0x400001'"""
    STOP_OPENBOX = (
        'pid=$(cat "$WM_PID"); kill "$pid"; while kill -0 "$pid" 2>/dev/null; do sleep; done; '
    )

    def window_manager_command(
        self, openbox: str, xprop: str, command: str, output: Path | None = None
    ) -> tuple[tuple[str, ...], dict[str, str]]:
        tools = Path(tempfile.mkdtemp(dir=self.root))
        for name, body in (("openbox", openbox), ("xprop", xprop), ("sleep", "exec /bin/sleep 0.01")):
            tool = tools / name
            tool.write_text(f"#!/bin/bash\n{body}\n", encoding="utf-8")
            tool.chmod(0o755)
        self.wm_pid = tools / "pid"
        return (
            ("bash", "-euo", "pipefail", "-c", MODULE.WITH_WINDOW_MANAGER, "with-window-manager",
             str((output or tools) / "window-manager.log"), "bash", "-c", command),
            {"PATH": f"{tools}:{os.environ['PATH']}", "WM_PID": str(self.wm_pid)},
        )

    def with_window_manager(
        self, openbox: str, xprop: str, command: str
    ) -> subprocess.CompletedProcess[str]:
        arguments, environment = self.window_manager_command(openbox, xprop, command)
        return subprocess.run(
            arguments, env={**os.environ, **environment}, capture_output=True, text=True, timeout=30
        )

    @unittest.skipUnless(sys.platform == "linux", "the acceptance runner needs Linux")
    def test_the_scenarios_never_run_without_a_window_manager(self) -> None:
        running, ready = self.RUNNING_OPENBOX, self.READY_XPROP
        absent = "echo '_NET_SUPPORTING_WM_CHECK:  not found.'"
        for name, openbox, xprop, message in (
            ("stopped", "exit 1", absent, "openbox stopped"),
            ("never ready", running, absent, "did not take over the display"),
            ("no answer", running, "exit 1", "did not take over the display"),
        ):
            with self.subTest(window_manager=name):
                result = self.with_window_manager(openbox, xprop, "echo ran")
                self.assertEqual(1, result.returncode)
                self.assertNotIn("ran", result.stdout.split())
                self.assertIn(message, result.stdout)
        for code in (0, 3):
            with self.subTest(exit_code=code):
                result = self.with_window_manager(running, ready, f"echo ran; exit {code}")
                self.assertEqual((code, "ran\n"), (result.returncode, result.stdout))
                with self.assertRaises(ProcessLookupError):
                    os.kill(int(self.wm_pid.read_text()), 0)

    @unittest.skipUnless(sys.platform == "linux", "the acceptance runner needs Linux")
    def test_a_slow_display_does_not_extend_the_wait_for_the_window_manager(self) -> None:
        started = time.monotonic()
        # An openbox that waits for the X server does not act on a plain signal either.
        openbox = "trap '' TERM; " + self.RUNNING_OPENBOX
        result = self.with_window_manager(openbox, "exec /bin/sleep 25", "echo ran")
        self.assertLess(time.monotonic() - started, 20)
        self.assertEqual(1, result.returncode)
        self.assertIn("did not take over the display", result.stdout)

        result = self.with_window_manager("exec /bin/sleep 1", "exec /bin/sleep 25", "echo ran")
        self.assertEqual(1, result.returncode)
        self.assertIn("openbox stopped before", result.stdout)

    @unittest.skipUnless(sys.platform == "linux", "the acceptance runner needs Linux")
    def test_a_run_that_lost_its_window_manager_does_not_pass(self) -> None:
        for code, expected in ((0, 1), (3, 3)):
            with self.subTest(exit_code=code):
                result = self.with_window_manager(
                    self.RUNNING_OPENBOX, self.READY_XPROP, f"{self.STOP_OPENBOX}exit {code}"
                )
                self.assertEqual(expected, result.returncode)
                self.assertIn("openbox stopped during", result.stdout)

    @unittest.skipUnless(sys.platform == "linux", "the acceptance runner needs Linux")
    def test_the_reported_error_names_the_window_manager_failure(self) -> None:
        self.killpg_patch.stop()  # These are real processes, and a timeout has to end them.
        running, required, exceeded = self.RUNNING_OPENBOX, "Required JUnit execution", "Acceptance exceeded"
        hangs = "printf unfinished; exec /bin/sleep 30"
        for name, openbox, command, timeout, reason, original in (
            ("before", "exit 1", "exit 0", 30, "openbox stopped before", required),
            ("during", running, self.STOP_OPENBOX, 30, "openbox stopped during", required),
            ("never", running, "exit 1", 30, required, required),
            ("before-a-timeout", running, self.STOP_OPENBOX + hangs, 5, "openbox stopped before the run timed out", exceeded),
            ("never-before-a-timeout", running, hangs, 1, exceeded, exceeded),
        ):
            output = self.root / f"openbox-stopped-{name}"
            arguments, environment = self.window_manager_command(
                openbox, self.READY_XPROP, command, output
            )
            plan = MODULE.RunPlan(("search",), arguments, {}, MODULE._initial_scenario_results(("search",)))
            with (
                self.subTest(stopped=name),
                mock.patch.dict(os.environ, environment),
                mock.patch.object(MODULE.shutil, "which", side_effect=lambda tool: f"/usr/bin/{tool}"),
                mock.patch.object(MODULE, "git_output", return_value="clean"),
                mock.patch.object(MODULE, "resolve_maven", return_value="mvn"),
                mock.patch.object(MODULE, "java_major_version", return_value=(21, "21")),
                mock.patch.object(MODULE, "build_plan", return_value=plan),
            ):
                arguments = self.args(scenario=["search"], output=output, timeout=timeout)
                self.assertEqual(1, MODULE.run(arguments))
                record = json.loads((output / "acceptance.json").read_text(encoding="utf-8"))
                self.assertEqual("FAIL", record["result"])
                self.assertTrue(record["error"].startswith(reason), record["error"])
                self.assertIn(original, record["error"])

    def test_missing_display_tools_block_the_run_and_are_named(self) -> None:
        for absent in ("bash", "timeout", "xvfb-run", "Xvfb", "xauth", "openbox", "xprop"):
            output = self.root / f"without-{absent}"
            with (
                self.subTest(missing=absent),
                mock.patch.object(MODULE.platform, "platform", return_value="Linux-test"),
                mock.patch.object(MODULE.platform, "system", return_value="Linux"),
                mock.patch.object(
                    MODULE.shutil, "which",
                    side_effect=lambda tool: None if tool == absent else f"/usr/bin/{tool}",
                ),
                mock.patch.object(MODULE, "git_output", return_value="clean"),
                mock.patch.object(MODULE.subprocess, "Popen") as popen,
            ):
                self.assertEqual(1, MODULE.run(self.args(scenario=["search"], output=output)))
                popen.assert_not_called()
                record = json.loads((output / "acceptance.json").read_text(encoding="utf-8"))
                self.assertEqual("BLOCKED", record["result"])
                self.assertIn(f"missing {absent}", record["error"])


    def test_opt_in_scenarios_use_exact_methods_and_d3_needs_no_assets(self) -> None:
        d3 = MODULE.build_plan(
            self.args(scenario=["sgf-ui"], engine=None, model=None),
            self.root / "d3-evidence",
            "/usr/bin/xvfb-run",
            "/usr/bin/mvn",
        )

        self.assertEqual(("sgf-ui",), d3.selected)
        self.assertIn(
            "-Dtest=SgfUiAcceptanceIT#opensBranchesAnalyzesSavesCancelsOverwriteAndReopens",
            d3.command,
        )
        self.assertFalse(
            any(argument.startswith("-Dlizzie.acceptance.engine=") for argument in d3.command)
        )

        d4_cases = MODULE.SCENARIOS["real-cpu-engine"]
        self.assertEqual(
            (("RealCpuEngineAcceptanceIT", "analyzesPinnedCpuEngineThroughProductionOwnership"),),
            d4_cases,
        )
    def test_real_cpu_engine_preflight_requires_and_verifies_all_four_inputs(self) -> None:
        closure = self.d4_closure()
        complete = {
            "scenario": ["real-cpu-engine"],
            "engine": self.engine,
            "model": self.model,
            "engine_config": closure["config"],
            "engine_manifest": closure["manifest"],
        }
        with mock.patch.object(MODULE, "ASSET_CATALOG", closure["catalog"]):
            for field, option in (
                ("engine", "--engine"),
                ("model", "--model"),
                ("engine_config", "--engine-config"),
                ("engine_manifest", "--engine-manifest"),
            ):
                missing = dict(complete)
                missing[field] = None
                with self.subTest(missing=option), self.assertRaisesRegex(RuntimeError, option):
                    MODULE.build_plan(
                        self.args(**missing),
                        self.root / f"missing-{field}",
                        "/usr/bin/xvfb-run",
                        "/usr/bin/mvn",
                    )

            manifest_record = json.loads(closure["manifest"].read_text(encoding="utf-8"))
            manifest_record["model"]["sha256"] = "0" * 64
            closure["manifest"].write_text(json.dumps(manifest_record), encoding="utf-8")
            with self.assertRaisesRegex(RuntimeError, "model"):
                MODULE.build_plan(
                    self.args(**complete),
                    self.root / "mismatch",
                    "/usr/bin/xvfb-run",
                    "/usr/bin/mvn",
                )

    def test_mixed_plan_preserves_properties_and_controlled_real_identity(self) -> None:
        closure = self.d4_closure()
        with mock.patch.object(MODULE, "ASSET_CATALOG", closure["catalog"]):
            plan = MODULE.build_plan(
                self.args(
                    scenario=["sgf-ui", "real-cpu-engine"],
                    engine_config=closure["config"],
                    engine_manifest=closure["manifest"],
                ),
                self.root / "mixed",
                "/usr/bin/xvfb-run",
                "/usr/bin/mvn",
            )

        self.assertEqual(
            {
                "sgf-ui": ("controlled", "controlled-java"),
                "real-cpu-engine": ("real", "real-katago-cpu"),
            },
            {
                name: (details["execution"], details["peer_kind"])
                for name, details in plan.scenario_results.items()
            },
        )
        self.assertIn(
            "-Dtest="
            "SgfUiAcceptanceIT#opensBranchesAnalyzesSavesCancelsOverwriteAndReopens,"
            "RealCpuEngineAcceptanceIT#analyzesPinnedCpuEngineThroughProductionOwnership",
            plan.command,
        )
        self.assertIn(f"-Dlizzie.acceptance.engine={self.engine}", plan.command)
        self.assertIn(f"-Dlizzie.acceptance.model={self.model}", plan.command)
        self.assertIn(
            f"-Dlizzie.acceptance.engine.config={closure['config']}", plan.command
        )
        self.assertIn(
            f"-Dlizzie.acceptance.engine.manifest={closure['manifest']}", plan.command
        )

        quick = MODULE.build_plan(
            self.args(scenario=["quick-analysis"]),
            self.root / "quick",
            "/usr/bin/xvfb-run",
            "/usr/bin/mvn",
        )
        self.assertFalse(
            any("engine.config" in argument or "engine.manifest" in argument for argument in quick.command)
        )

    def test_missing_d4_input_is_blocked_before_maven_spawn(self) -> None:
        closure = self.d4_closure()
        output = self.root / "blocked"
        args = self.args(
            scenario=["real-cpu-engine"],
            output=output,
            engine_config=closure["config"],
            engine_manifest=None,
        )
        with (
            mock.patch.object(MODULE.platform, "platform", return_value="Linux-test"),
            mock.patch.object(MODULE.platform, "system", return_value="Linux"),
            mock.patch.object(MODULE.shutil, "which", side_effect=lambda name: f"/usr/bin/{name}"),
            mock.patch.object(MODULE, "resolve_maven", return_value="/usr/bin/mvn"),
            mock.patch.object(MODULE, "java_major_version", return_value=(21, "OpenJDK 21")),
            mock.patch.object(MODULE, "git_output", return_value="clean"),
            mock.patch.object(MODULE.subprocess, "Popen") as popen,
        ):
            self.assertEqual(1, MODULE.run(args))

        popen.assert_not_called()
        record = json.loads((output / "acceptance.json").read_text(encoding="utf-8"))
        self.assertEqual("BLOCKED", record["result"])
        self.assertEqual("BLOCKED", record["scenario_results"]["real-cpu-engine"]["status"])
        self.assertIn("--engine-manifest", record["error"])

    def test_required_junit_failures_and_timeout_remain_fail_with_evidence(self) -> None:
        classname = "featurecat.lizzie.gui.FunctionSearchInputTest"
        reports = {
            "missing": (
                f'<testsuite tests="1" failures="0" errors="0" skipped="0">'
                f'<testcase classname="{classname}" name="chineseInputChain"/>'
                "</testsuite>"
            ),
            "skipped": (
                f'<testsuite tests="3" failures="0" errors="0" skipped="1">'
                f'<testcase classname="{classname}" name="chineseInputChain"><skipped/></testcase>'
                f'<testcase classname="{classname}" name="englishInputChain"/>'
                f'<testcase classname="{classname}" name="koreanInputChain"/>'
                "</testsuite>"
            ),
            "failing": (
                f'<testsuite tests="3" failures="1" errors="0" skipped="0">'
                f'<testcase classname="{classname}" name="chineseInputChain"><failure/></testcase>'
                f'<testcase classname="{classname}" name="englishInputChain"/>'
                f'<testcase classname="{classname}" name="koreanInputChain"/>'
                "</testsuite>"
            ),
            "malformed": "<testsuite",
        }
        for name, xml in reports.items():
            with self.subTest(result=name):
                output = self.root / name

                def popen(*_args: object, **_kwargs: object) -> FakeChild:
                    reports_dir = output / "surefire-reports"
                    reports_dir.mkdir(parents=True)
                    (reports_dir / "TEST-search.xml").write_text(xml, encoding="utf-8")
                    return FakeChild()

                with (
                    mock.patch.object(MODULE.platform, "platform", return_value="Linux-test"),
                    mock.patch.object(MODULE.platform, "system", return_value="Linux"),
                    mock.patch.object(
                        MODULE.shutil, "which", side_effect=lambda tool: f"/usr/bin/{tool}"
                    ),
                    mock.patch.object(MODULE, "resolve_maven", return_value="/usr/bin/mvn"),
                    mock.patch.object(
                        MODULE, "java_major_version", return_value=(21, "OpenJDK 21")
                    ),
                    mock.patch.object(MODULE, "git_output", return_value="clean"),
                    mock.patch.object(MODULE.subprocess, "Popen", side_effect=popen),
                    mock.patch.object(MODULE.os, "killpg"),
                    mock.patch.object(MODULE.time, "sleep"),
                ):
                    self.assertEqual(1, MODULE.run(self.args(scenario=["search"], output=output)))

                record = json.loads((output / "acceptance.json").read_text(encoding="utf-8"))
                self.assertEqual("FAIL", record["result"])
                self.assertEqual("FAIL", record["scenario_results"]["search"]["status"])
                self.assertTrue((output / "maven.log").is_file())
                self.assertTrue((output / "surefire-reports" / "TEST-search.xml").is_file())

        output = self.root / "timeout"
        child = FakeChild(timeout=True)
        with (
            mock.patch.object(MODULE.platform, "platform", return_value="Linux-test"),
            mock.patch.object(MODULE.platform, "system", return_value="Linux"),
            mock.patch.object(MODULE.shutil, "which", side_effect=lambda tool: f"/usr/bin/{tool}"),
            mock.patch.object(MODULE, "resolve_maven", return_value="/usr/bin/mvn"),
            mock.patch.object(MODULE, "java_major_version", return_value=(21, "OpenJDK 21")),
            mock.patch.object(MODULE, "git_output", return_value="clean"),
            mock.patch.object(MODULE.subprocess, "Popen", return_value=child),
            mock.patch.object(MODULE.os, "killpg") as killpg,
            mock.patch.object(MODULE.time, "sleep"),
        ):
            self.assertEqual(
                1, MODULE.run(self.args(scenario=["search"], output=output, timeout=1))
            )

        record = json.loads((output / "acceptance.json").read_text(encoding="utf-8"))
        self.assertEqual("FAIL", record["result"])
        self.assertIn("Acceptance exceeded 1s", record["error"])
        self.assertEqual(
            [mock.call(child.pid, MODULE.signal.SIGTERM), mock.call(child.pid, MODULE.signal.SIGKILL)],
            killpg.call_args_list,
        )

    def test_opt_in_result_collection_rejects_missing_probe_records(self) -> None:
        output = self.root / "missing-probes"
        (output / "probes").mkdir(parents=True)
        scenario_results = MODULE._initial_scenario_results(("sgf-ui", "real-cpu-engine"))

        with self.assertRaisesRegex(RuntimeError, "sgf-ui.*result"):
            MODULE.collect_scenario_evidence(
                output, ("sgf-ui",), scenario_results, inputs={}
            )
        with self.assertRaisesRegex(RuntimeError, "real-cpu-engine.*result"):
            MODULE.collect_scenario_evidence(
                output, ("real-cpu-engine",), scenario_results, inputs={}
            )

if __name__ == "__main__":
    unittest.main()
