#!/usr/bin/env python3
"""Repository rules for how Maven is chosen, cached and pinned.

The Maven version is set in one place, .mvn/wrapper/maven-wrapper.properties. CI jobs, release
builds and local scripts run it through the Maven Wrapper, and every CI job keeps its own
repository cache. These tests read the files as text, because PyYAML is not installed on every
runner that runs the script tests.
"""

from __future__ import annotations

from pathlib import Path
import re
import subprocess
import unittest


ROOT = Path(__file__).resolve().parents[1]
WORKFLOWS = ROOT / ".github" / "workflows"
WRAPPER_PROPERTIES = ROOT / ".mvn" / "wrapper" / "maven-wrapper.properties"
SETUP_ACTION = "./.github/actions/maven-setup"
SAVE_ACTION = "./.github/actions/maven-cache-save"

BARE_MVN = re.compile(r"(?<![\w./\\-])mvn(?![\w.-])")
MAVEN_PACKAGE_INSTALL = re.compile(r"(?m)^\s*(sudo )?(apt-get|apt|brew|choco) install\b.*\bmaven\b")
WRAPPER_CALL = re.compile(r"(?<![\w-])mvnw(\.cmd)?(?![\w-])")
RUNS_ON = re.compile(r"(?m)^    runs-on: (\S+)")
STEP_OS_CONDITION = re.compile(r"(?m)^        if: .*runner\.os (==|!=) '(\w+)'")
RUNNER_OS_BY_LABEL = (("ubuntu-", "Linux"), ("windows-", "Windows"), ("macos-", "macOS"))
RELEASE_WORKFLOW = re.compile(r"^build-.+-release\.ya?ml$")


def read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def wrapper_properties() -> dict[str, str]:
    values = {}
    for line in read(WRAPPER_PROPERTIES).splitlines():
        line = line.strip()
        if line and not line.startswith("#"):
            key, _, value = line.partition("=")
            values[key.strip()] = value.strip()
    return values


def wrapper_maven_version() -> str:
    url = wrapper_properties()["distributionUrl"]
    match = re.fullmatch(
        r"https://repo\.maven\.apache\.org/maven2/org/apache/maven/apache-maven/"
        r"([0-9][0-9A-Za-z.-]*)/apache-maven-\1-bin\.zip",
        url,
    )
    if not match:
        raise AssertionError(f"distributionUrl is not a Maven Central apache-maven zip: {url}")
    return match.group(1)


def code_lines(text: str) -> str:
    """Drop YAML comment lines, which may name commands without running them."""
    return "\n".join(line for line in text.splitlines() if not line.lstrip().startswith("#"))


def workflow_jobs(text: str) -> dict[str, str]:
    body = text.split("\njobs:\n", 1)[1]
    return dict(re.findall(r"(?ms)^  ([A-Za-z0-9_-]+):\n(.*?)(?=^  [A-Za-z0-9_-]+:\n|\Z)", body))


def job_steps(job: str) -> list[str]:
    return re.findall(r"(?ms)^      - .*?(?=^      - |\Z)", job)


def workflow_files() -> list[Path]:
    return sorted(WORKFLOWS.glob("*.yml")) + sorted(WORKFLOWS.glob("*.yaml"))


def job_runner_os(job: str) -> str | None:
    """Return runner.os for a job whose runs-on names one OS, or None for a matrix of them."""
    match = RUNS_ON.search(job)
    label = match.group(1) if match else ""
    return next((name for prefix, name in RUNNER_OS_BY_LABEL if label.startswith(prefix)), None)


def step_runner_os(job: str, step: str) -> str | None:
    """Return runner.os for a step from its runner.os == condition or its job's runs-on."""
    condition = STEP_OS_CONDITION.search(step)
    if condition and condition.group(1) == "==":
        return condition.group(2)
    return job_runner_os(job)


def step_runs_on_windows(job: str, step: str) -> bool | None:
    """Tell from runs-on or the step's runner.os condition whether a step runs on Windows."""
    runner_os = step_runner_os(job, step)
    if runner_os is not None:
        return runner_os == "Windows"
    condition = STEP_OS_CONDITION.search(step)
    return False if condition and condition.groups() == ("!=", "Windows") else None


def wrapper_call_shells(paths) -> dict[tuple[str | None, str], str]:
    """Map each (runner.os, shell) pair that calls the wrapper to the first job that does."""
    shells: dict[tuple[str | None, str], str] = {}
    for path in paths:
        for job_name, job in workflow_jobs(read(path)).items():
            for step in job_steps(job):
                if not WRAPPER_CALL.search(code_lines(step)):
                    continue
                runner_os = step_runner_os(job, step)
                explicit = re.search(r"(?m)^        shell: (\S+)", step)
                # GitHub runs steps without a shell in pwsh on Windows and in bash elsewhere.
                shell = explicit.group(1) if explicit else ("pwsh" if runner_os == "Windows" else "bash")
                shells.setdefault((runner_os, shell), f"{path.name}:{job_name}")
    return shells


def matrix_legs(job: str) -> list[dict[str, str]]:
    """The include entries of a job's matrix, or one empty leg for a job without them."""
    body = re.search(r"(?ms)^        include:\n(.*?)(?=^ {0,8}\S)", job)
    entries = re.split(r"(?m)^          - ", body.group(1))[1:] if body else []
    return [dict(re.findall(r"(?m)^\s*([\w-]+): (.+?)\s*$", entry)) for entry in entries] or [{}]


def cache_names(job: str, name: str) -> list[str]:
    """The cache name of every matrix leg, with the leg's own values filled in."""
    return [re.sub(r"\$\{\{ matrix\.([\w-]+) \}\}", lambda value: leg.get(value.group(1), value.group(0)), name)
            for leg in matrix_legs(job)]


def maven_setup_inputs(step: str) -> dict[str, str]:
    return dict(re.findall(r"(?m)^          (name|seed): (.+?)\s*$", step))


class MavenWrapperTest(unittest.TestCase):
    def test_wrapper_pins_a_checked_maven_distribution(self):
        properties = wrapper_properties()
        self.assertRegex(properties.get("wrapperVersion", ""), r"^\d+\.\d+\.\d+$")
        self.assertEqual("only-script", properties.get("distributionType"))
        self.assertRegex(wrapper_maven_version(), r"^\d+\.\d+\.\d+$")
        self.assertRegex(properties.get("distributionSha256Sum", ""), r"^[0-9a-f]{64}$")
        self.assertNotIn("wrapperUrl", properties, "only-script keeps no wrapper jar to download")

    def test_wrapper_scripts_are_committed_and_mvnw_is_executable(self):
        for name in ("mvnw", "mvnw.cmd"):
            self.assertTrue((ROOT / name).is_file(), name)
        listed = subprocess.run(
            ["git", "ls-files", "-s", "--", "mvnw"], cwd=ROOT, check=True,
            capture_output=True, text=True,
        ).stdout
        self.assertTrue(listed.startswith("100755 "), listed)


class WorkflowMavenTest(unittest.TestCase):
    def test_java_jobs_set_up_maven_once_and_save_after_their_last_maven_command(self):
        for path in workflow_files():
            for job_name, job in workflow_jobs(read(path)).items():
                if "actions/setup-java@" not in job:
                    continue
                with self.subTest(workflow=path.name, job=job_name):
                    steps = job_steps(job)
                    setup = [i for i, step in enumerate(steps) if f"uses: {SETUP_ACTION}\n" in step]
                    save = [i for i, step in enumerate(steps) if f"uses: {SAVE_ACTION}\n" in step]
                    self.assertEqual(1, len(setup), "use maven-setup exactly once")
                    self.assertEqual(1, len(save), "use maven-cache-save exactly once")
                    java = min(i for i, step in enumerate(steps) if "actions/setup-java@" in step)
                    maven = [i for i, step in enumerate(steps) if WRAPPER_CALL.search(code_lines(step))]
                    self.assertLess(java, setup[0], "set up Java before Maven")
                    self.assertTrue(all(setup[0] < i < save[0] for i in maven),
                                    "run Maven between maven-setup and maven-cache-save")

    def test_cache_names_are_unique_and_matrix_jobs_name_their_leg(self):
        seen: dict[str, str] = {}
        for path in workflow_files():
            for job_name, job in workflow_jobs(read(path)).items():
                for step in job_steps(job):
                    if f"uses: {SETUP_ACTION}\n" not in step:
                        continue
                    where = f"{path.name}:{job_name}"
                    with self.subTest(job=where):
                        name = maven_setup_inputs(step).get("name")
                        self.assertIsNotNone(name, "give maven-setup a cache name")
                        for leg_name in cache_names(job, name):
                            self.assertNotIn(leg_name, seen, f"cache name also used by {seen.get(leg_name)}")
                            seen[leg_name] = where
                        if re.search(r"(?m)^    strategy:\n", job):
                            self.assertIn("${{ matrix.", name, "give each matrix leg its own cache")

    def test_seeds_name_another_job_on_the_same_os(self):
        # A seed that names no cache restores nothing, so a renamed CI job would silently send
        # release builds back to Maven Central.
        cache_os: dict[str, str | None] = {}
        seeded: list[tuple[str, str, str | None]] = []
        for path in workflow_files():
            for job_name, job in workflow_jobs(read(path)).items():
                for step in job_steps(job):
                    if f"uses: {SETUP_ACTION}\n" not in step:
                        continue
                    inputs = maven_setup_inputs(step)
                    for leg_name in cache_names(job, inputs.get("name", "")):
                        cache_os[leg_name] = job_runner_os(job)
                    if "seed" in inputs:
                        seeded.append((f"{path.name}:{job_name}", inputs["seed"], job_runner_os(job)))
        self.assertTrue(seeded, "release builds start from a CI job's repository")
        for where, seed, runner_os in seeded:
            with self.subTest(job=where, seed=seed):
                self.assertIn(seed, cache_os, "seed with the cache name of another job")
                self.assertIsNotNone(runner_os, "seed only a job whose runs-on names its OS")
                self.assertEqual(runner_os, cache_os[seed], "seed from a job on the same OS")

    def test_no_job_uses_the_shared_setup_java_maven_cache(self):
        for path in workflow_files():
            with self.subTest(workflow=path.name):
                self.assertNotRegex(code_lines(read(path)), r"(?m)^\s+cache: '?maven'?\s*$")

    def test_workflows_run_maven_only_through_the_wrapper(self):
        for path in workflow_files():
            code = code_lines(read(path))
            for line in code.splitlines():
                if BARE_MVN.search(line):
                    self.fail(f"{path.name}: run ./mvnw or ./mvnw.cmd, not mvn: {line.strip()}")
            install = MAVEN_PACKAGE_INSTALL.search(code)
            if install:
                self.fail(f"{path.name}: the wrapper brings Maven; do not install it: "
                          f"{install.group(0).strip()}")

    def test_windows_steps_run_mvnw_cmd_and_other_steps_run_mvnw(self):
        # mvnw and mvnw.cmd unpack Maven into differently named folders, and maven-setup prepares
        # the one that fits the OS: mvnw.cmd on Windows, mvnw elsewhere. The OS decides, not the
        # shell: a Git Bash step on Windows that ran ./mvnw would download Maven again.
        for path in workflow_files():
            for job_name, job in workflow_jobs(read(path)).items():
                for step in job_steps(job):
                    calls = {match.group(0) for match in WRAPPER_CALL.finditer(code_lines(step))}
                    if not calls:
                        continue
                    windows = step_runs_on_windows(job, step)
                    with self.subTest(workflow=path.name, job=job_name, step=step.splitlines()[0]):
                        self.assertIsNotNone(
                            windows, "give a matrix step an if: on runner.os to pick its wrapper")
                        self.assertEqual({"mvnw.cmd"} if windows else {"mvnw"}, calls)

    def test_ci_calls_the_wrapper_the_way_each_release_does(self):
        # A release builds the commit its tag points to, so a wrapper call that first fails on
        # release day needs a new release number. PR CI runs each OS and shell pair first.
        files = workflow_files()
        releases = wrapper_call_shells(p for p in files if RELEASE_WORKFLOW.match(p.name))
        ci = wrapper_call_shells(p for p in files if not RELEASE_WORKFLOW.match(p.name))
        self.assertTrue(releases, "release workflows run the wrapper")
        for (runner_os, shell), where in releases.items():
            with self.subTest(release=where, runner_os=runner_os, shell=shell):
                self.assertIn((runner_os, shell), ci, "call the wrapper this way in a CI job too")

    def test_maven_setup_keys_follow_the_wrapper(self):
        action = read(ROOT / ".github" / "actions" / "maven-setup" / "action.yml")
        self.assertIn("hashFiles('pom.xml', '.mvn/wrapper/maven-wrapper.properties')", action)
        self.assertIn("maven-wrapper-${{ runner.os }}-${{ runner.arch }}-"
                      "${{ hashFiles('.mvn/wrapper/maven-wrapper.properties') }}-", action)
        self.assertIn("./mvnw --version", action)
        self.assertIn("./mvnw.cmd --version", action)


class PomMavenTest(unittest.TestCase):
    def test_enforcer_requires_plugin_versions(self):
        pom = read(ROOT / "pom.xml")
        self.assertIn("<artifactId>maven-enforcer-plugin</artifactId>", pom)
        self.assertIn("<requirePluginVersions>", pom)

    def test_required_maven_version_starts_at_the_wrapper_version(self):
        pom = read(ROOT / "pom.xml")
        rule = re.search(r"(?s)<requireMavenVersion>.*?<version>\s*([^<]+?)\s*</version>", pom)
        self.assertIsNotNone(rule, "require the wrapper's Maven version in the enforcer rules")
        self.assertEqual(f"[{wrapper_maven_version()},)", rule.group(1))


if __name__ == "__main__":
    unittest.main()
