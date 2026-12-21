#!/usr/bin/env python3
"""Exercise the Windows CI supervisor against real owned process trees."""

import ctypes
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import unittest


@unittest.skipUnless(os.name == "nt", "requires native Windows process ownership")
class WindowsCiDiagnosticsTest(unittest.TestCase):
    def setUp(self):
        self.pwsh = shutil.which("pwsh")
        if not self.pwsh:
            self.fail("PowerShell 7 is required for Windows CI supervision checks")
        self.temporary = tempfile.TemporaryDirectory(prefix="ci supervisor ")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.output = self.root / "evidence"
        self.driver = self.root / "invoke.ps1"
        self.driver.write_text(
            "$ErrorActionPreference = 'Stop'\n"
            "$options = $env:CI_SUPERVISOR_TEST_OPTIONS | ConvertFrom-Json -AsHashtable\n"
            "& $env:CI_SUPERVISOR_TEST_SCRIPT @options\n"
            "exit $LASTEXITCODE\n",
            encoding="utf-8",
        )

    def invoke(self, code, *, timeout=15, stall=2, deadline=None, arguments=()):
        environment = os.environ.copy()
        environment.pop("LIZZIE_CI_DEADLINE_UNIX_SECONDS", None)
        if deadline is not None:
            environment["LIZZIE_CI_DEADLINE_UNIX_SECONDS"] = str(deadline)
        environment["CI_SUPERVISOR_TEST_SCRIPT"] = str(
            Path(__file__).resolve().with_name("run_windows_ci_diagnostics.ps1")
        )
        environment["CI_SUPERVISOR_TEST_OPTIONS"] = json.dumps({
            "Executable": sys.executable,
            "CommandArguments": ["-c", code, *arguments],
            "WorkingDirectory": str(self.root),
            "OutputDirectory": str(self.output),
            "TimeoutSeconds": timeout,
            "StallSeconds": stall,
            "DumpIntervalSeconds": 1,
            "DumpTimeoutSeconds": 1,
        })
        return subprocess.run(
            [self.pwsh, "-NoLogo", "-NoProfile", "-NonInteractive", "-File", str(self.driver)],
            env=environment, capture_output=True, text=True, timeout=timeout + 30,
        )

    def summary(self):
        return json.loads((self.output / "summary.json").read_text(encoding="utf-8-sig"))

    def assert_process_stopped(self, pid):
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel.OpenProcess.argtypes = [ctypes.c_ulong, ctypes.c_int, ctypes.c_ulong]
        kernel.OpenProcess.restype = ctypes.c_void_p
        kernel.WaitForSingleObject.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
        kernel.CloseHandle.argtypes = [ctypes.c_void_p]
        handle = kernel.OpenProcess(0x00100000, False, pid)
        if not handle:
            self.assertEqual(87, ctypes.get_last_error(), "unable to verify child process exit")
            return
        try:
            self.assertEqual(0, kernel.WaitForSingleObject(handle, 0), "owned child survived cleanup")
        finally:
            kernel.CloseHandle(handle)

    def test_expired_job_deadline_does_not_start_work(self):
        marker = self.root / "started"
        result = self.invoke(
            f"from pathlib import Path; Path({str(marker)!r}).touch()", deadline=1,
        )
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertFalse(marker.exists(), "expired job deadline still started work")
        self.assertNotEqual("completed", self.summary()["status"])

    def test_preserves_failure_arguments_and_drains_both_output_streams(self):
        arguments = ["argument with spaces", "", 'quoted"value', "trailing\\", 'slash\\"quote', "围棋"]
        result = self.invoke(
            "import json,sys; print(json.dumps(sys.argv[1:])); print('o'*200000); "
            "sys.stderr.write('e'*200000+'\\nerror-tail\\n'); print('output-tail'); sys.exit(7)",
            arguments=arguments,
        )
        self.assertEqual(7, result.returncode, result.stdout + result.stderr)
        self.assertEqual(7, self.summary()["exitCode"])
        stdout = (self.output / "console.stdout.log").read_text()
        self.assertEqual(arguments, json.loads(stdout.splitlines()[0]))
        self.assertIn("output-tail", stdout)
        self.assertIn("error-tail", (self.output / "console.stderr.log").read_text())

    def test_failed_run_prints_unsuccessful_junit_cases_from_both_report_folders(self):
        # The job log is the only output read without downloading artifacts, so it must name the
        # test cases that the reports record as failed or errored.
        result = self.invoke(
            "import pathlib; "
            "suite=lambda cases: '<?xml version=\"1.0\" encoding=\"UTF-8\"?><testsuite>'+cases+'</testsuite>'; "
            "case=lambda c,n,body='': f'<testcase classname=\"{c}\" name=\"{n}\">{body}</testcase>'; "
            "surefire=pathlib.Path('target/surefire-reports'); surefire.mkdir(parents=True); "
            "failsafe=pathlib.Path('target/failsafe-reports'); failsafe.mkdir(parents=True); "
            "(surefire/'TEST-a.ExporterTest.xml').write_text(suite("
            "case('a.ExporterTest','waits(String)[3]','<error message=\"first line&#10;second line\" "
            "type=\"java.util.concurrent.TimeoutException\">trace</error>')"
            "+case('a.ExporterTest','passes()')"
            "+case('a.ExporterTest','skipped()','<skipped/>')),encoding='utf-8'); "
            "(failsafe/'TEST-b.SmokeIT.xml').write_text(suite("
            "case('b.SmokeIT','asserts()','<failure message=\"expected: &lt;0&gt; but was: &lt;1&gt;\" "
            "type=\"org.opentest4j.AssertionFailedError\"/>')),encoding='utf-8'); "
            "(surefire/'notes.txt').write_text('not a report'); "
            "raise SystemExit(1)",
        )
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn("JUnit reports list 2 unsuccessful test cases", result.stdout)
        self.assertIn(
            "ERROR a.ExporterTest.waits(String)[3]: java.util.concurrent.TimeoutException: first line",
            result.stdout,
        )
        self.assertIn(
            "FAILURE b.SmokeIT.asserts(): org.opentest4j.AssertionFailedError: expected: <0> but was: <1>",
            result.stdout,
        )
        self.assertNotIn("second line", result.stdout)
        self.assertNotIn("passes()", result.stdout)
        self.assertNotIn("skipped()", result.stdout)

    def test_failed_run_without_unsuccessful_cases_says_so(self):
        result = self.invoke(
            "import pathlib; surefire=pathlib.Path('target/surefire-reports'); "
            "surefire.mkdir(parents=True); (surefire/'TEST-a.PassTest.xml').write_text("
            "'<testsuite><testcase classname=\"a.PassTest\" name=\"passes()\"/></testsuite>'); "
            "raise SystemExit(3)",
        )
        self.assertEqual(3, result.returncode, result.stdout + result.stderr)
        self.assertIn(
            "JUnit reports list no failed or errored test cases; the cause is in the diagnostics "
            "artifact: console.stdout.log (Maven errors such as a failed compilation), "
            "console.stderr.log and summary.json.",
            result.stdout,
        )

    def test_failed_run_lists_only_reports_written_by_this_run(self):
        # A local rerun reuses target/: an earlier run's failed report is not this run's result,
        # however close to this run's start it was written.
        reports = self.root / "target" / "surefire-reports"
        reports.mkdir(parents=True)

        def report(classname, name, outcome):
            path = reports / f"TEST-{classname}.xml"
            path.write_text(
                f'<testsuite><testcase classname="{classname}" name="{name}">{outcome}'
                "</testcase></testsuite>",
                encoding="utf-8",
            )
            return path

        earlier = time.time() - 3600
        os.utime(report("old.StaleTest", "failedBefore()", "<failure/>"), (earlier, earlier))
        # Written a moment before the run: its file time can fall at or after the run's start, as
        # file times trail the clock by a timer tick. Dated ahead so that it always does here.
        moment = time.time() + 30
        os.utime(report("old.JustBeforeTest", "failedJustBefore()", "<failure/>"), (moment, moment))
        os.utime(report("a.RewrittenTest", "passedBefore()", ""), (earlier, earlier))
        with self.subTest(command="rewrites a report"):
            result = self.invoke(
                "import pathlib; pathlib.Path('target/surefire-reports/TEST-a.RewrittenTest.xml')"
                ".write_text('<testsuite><testcase classname=\"a.RewrittenTest\" name=\"failsNow()\">"
                "<failure/></testcase></testsuite>'); raise SystemExit(1)"
            )
            self.assertEqual(1, result.returncode, result.stdout + result.stderr)
            self.assertIn("JUnit reports list 1 unsuccessful test cases", result.stdout)
            self.assertIn("FAILURE a.RewrittenTest.failsNow()", result.stdout)
            self.assertIn(
                "Ignored 2 JUnit reports left unchanged from before this run started.", result.stdout
            )
            self.assertNotIn("failedBefore", result.stdout)
            self.assertNotIn("failedJustBefore", result.stdout)
        shutil.rmtree(self.output)
        with self.subTest(command="quick rerun fails before writing reports"):
            result = self.invoke("raise SystemExit(1)")
            self.assertEqual(1, result.returncode, result.stdout + result.stderr)
            self.assertIn("This run wrote no JUnit reports", result.stdout)
            self.assertIn(
                "Ignored 3 JUnit reports left unchanged from before this run started.", result.stdout
            )
            self.assertNotIn("failsNow", result.stdout)
        shutil.rmtree(self.output)
        with self.subTest(command="not started"):
            result = self.invoke("raise SystemExit(1)", deadline=1)
            self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertIn(
                "The command did not start: The effective CI deadline has already passed",
                result.stdout,
            )
            self.assertNotIn("failedBefore", result.stdout)
            self.assertNotIn("JUnit reports list", result.stdout)

    def test_report_listing_runs_before_the_deadline_check(self):
        # The deadline is checked once, just before the command starts. Listing the JUnit reports
        # takes time, so it must run before that check: after it, an expired deadline could still
        # start the command. No timing makes this deterministic, so the order is checked in source.
        script = Path(__file__).resolve().with_name("run_windows_ci_diagnostics.ps1").read_text(
            encoding="utf-8"
        )
        snapshot = "$junitReportFoldersBefore = @(Get-JunitReportFolders)"
        listing = script.index(snapshot)
        check = script.index("if ($absoluteDeadlineUtc -le [datetime]::UtcNow)")
        start = script.index("[WindowsCiChild]::Start(")
        self.assertEqual(1, script.count(snapshot), "list the reports once before the start")
        self.assertLess(listing, check, "list the JUnit reports before the deadline check")
        self.assertLess(check, start)

    def test_unreadable_reports_are_not_reported_as_no_failures(self):
        # One report is not XML; the other is past the per-report size bound that keeps a single
        # report from running far past the 20-second reading budget.
        result = self.invoke(
            "import pathlib; surefire=pathlib.Path('target/surefire-reports'); "
            "surefire.mkdir(parents=True); "
            "(surefire/'TEST-a.BrokenTest.xml').write_text('<testsuite><testcase'); "
            "(surefire/'TEST-b.HugeTest.xml').write_text("
            "'<testsuite><testcase classname=\"b.HugeTest\" name=\"fails()\"><failure/>"
            "<system-out>'+'x'*(17*1024*1024)+'</system-out></testcase></testsuite>'); "
            "raise SystemExit(1)",
            timeout=60,
        )
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn(
            "JUnit check incomplete (reasons below); "
            "the 0 reports read list no failed or errored test cases.",
            result.stdout,
        )
        self.assertIn("Could not read JUnit report TEST-a.BrokenTest.xml", result.stdout)
        self.assertIn("Could not read JUnit report TEST-b.HugeTest.xml", result.stdout)
        self.assertIn("MaxCharactersInDocument", result.stdout)
        self.assertFalse(
            [line for line in result.stdout.splitlines() if line.startswith("JUnit reports list")],
            result.stdout,
        )
        self.assertNotIn("This run wrote no JUnit reports", result.stdout)

    def test_report_folder_that_cannot_be_listed_is_not_taken_as_empty(self):
        # An earlier run left a failed report in a folder that the current user may not list.
        # The supervisor lists the folder before the start and again after the failure.
        system = Path(os.environ["SystemRoot"]) / "System32"
        user = subprocess.run(
            [str(system / "whoami.exe"), "/user", "/fo", "csv", "/nh"],
            capture_output=True, text=True, check=True,
        )
        sid = "*" + user.stdout.strip().split(",")[-1].strip('"')
        reports = self.root / "target" / "surefire-reports"
        reports.mkdir(parents=True)
        (reports / "TEST-old.StaleTest.xml").write_text(
            '<testsuite><testcase classname="old.StaleTest" name="failedBefore()">'
            "<failure/></testcase></testsuite>",
            encoding="utf-8",
        )
        earlier = time.time() - 3600
        os.utime(reports / "TEST-old.StaleTest.xml", (earlier, earlier))
        icacls = [str(system / "icacls.exe"), str(reports)]
        allow = icacls + ["/remove:d", sid]
        self.addCleanup(subprocess.run, allow, capture_output=True, check=False)

        with self.subTest(listed="only after the start"):
            subprocess.run(icacls + ["/deny", f"{sid}:(RD)"], capture_output=True, check=True)
            result = self.invoke(
                f"import subprocess; subprocess.run({allow!r}, capture_output=True, check=True); "
                "raise SystemExit(1)"
            )
            self.assertEqual(1, result.returncode, result.stdout + result.stderr)
            self.assertIn(
                "JUnit check incomplete (reasons below); "
                "the 0 reports read list no failed or errored test cases.",
                result.stdout,
            )
            self.assertIn(
                "Did not read 1 JUnit reports in", result.stdout,
            )
            self.assertIn("cannot be told from an earlier run's", result.stdout)
            self.assertNotIn("failedBefore", result.stdout)
        shutil.rmtree(self.output)
        with self.subTest(listed="never"):
            subprocess.run(icacls + ["/deny", f"{sid}:(RD)"], capture_output=True, check=True)
            result = self.invoke("raise SystemExit(1)")
            subprocess.run(allow, capture_output=True, check=True)
            self.assertEqual(1, result.returncode, result.stdout + result.stderr)
            self.assertIn("JUnit check incomplete (reasons below)", result.stdout)
            self.assertIn(f"Could not list JUnit reports in {reports}", result.stdout)
            self.assertNotIn("This run wrote no JUnit reports", result.stdout)

    def test_quiet_work_gets_two_snapshots_without_being_failed(self):
        result = self.invoke("import time; time.sleep(7)", stall=1)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual("completed", self.summary()["status"])
        self.assertEqual(2, len(list(self.output.glob("snapshot-*.json"))))

    def test_nested_active_plan_ignores_console_noise_for_stall_detection(self):
        result = self.invoke(
            "import json,os,pathlib,time; "
            "p=pathlib.Path(os.environ['LIZZIE_CI_EVIDENCE_DIR'])/f'junit-{os.getpid()}.jsonl'; "
            "events=['PLAN_STARTED','PLAN_STARTED','PLAN_FINISHED']; "
            "p.write_text(''.join(json.dumps({'event':e,'pid':os.getpid()})+'\\n' "
            "for e in events),encoding='utf-8'); "
            "[(print('output while outer plan is blocked',flush=True),time.sleep(.1)) "
            "for _ in range(70)]",
            stall=1,
        )
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        snapshots = sorted(self.output.glob("snapshot-*.json"))
        self.assertEqual(2, len(snapshots), result.stdout + result.stderr)
        for path in snapshots:
            self.assertEqual("stall", json.loads(path.read_text(encoding="utf-8-sig"))["reason"])

    def test_timeout_keeps_evidence_and_terminates_owned_descendants(self):
        marker = self.root / "child.pid"
        result = self.invoke(
            "import subprocess,sys,time,pathlib; "
            "child=subprocess.Popen([sys.executable,'-c','import time; time.sleep(120)']); "
            f"pathlib.Path({str(marker)!r}).write_text(str(child.pid)); "
            "time.sleep(120)",
            timeout=8, stall=1,
        )
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual("timed_out", self.summary()["status"])
        self.assertEqual(2, len(list(self.output.glob("snapshot-*.json"))))
        self.assert_process_stopped(int(marker.read_text()))

    def test_parent_exit_cannot_hide_a_stranded_descendant(self):
        marker = self.root / "orphan.pid"
        result = self.invoke(
            "import subprocess,sys,pathlib; "
            "child=subprocess.Popen([sys.executable,'-c','import time; time.sleep(120)']); "
            f"pathlib.Path({str(marker)!r}).write_text(str(child.pid))"
        )
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertNotEqual("completed", self.summary()["status"])
        self.assert_process_stopped(int(marker.read_text()))


if __name__ == "__main__":
    unittest.main()
