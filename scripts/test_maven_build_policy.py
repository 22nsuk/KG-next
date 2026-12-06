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

# Release builds still install Maven and use setup-java's shared cache. Remove each file from
# this set when its workflow moves to the wrapper; the test fails if an entry is no longer needed.
RELEASE_WORKFLOWS_NOT_YET_ON_WRAPPER = frozenset({
    "build-linux-release.yml",
    "build-macos-amd64-release.yml",
    "build-macos-arm64-release.yml",
    "build-windows-release.yml",
})

BARE_MVN = re.compile(r"(?<![\w./\\-])mvn(?![\w.-])")
WRAPPER_CALL = re.compile(r"(?<![\w-])mvnw(\.cmd)?(?![\w-])")
WINDOWS_SHELL = re.compile(r"(?m)^        shell: (pwsh|powershell|cmd)\s*$")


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
    def test_release_exemptions_are_still_needed(self):
        for name in sorted(RELEASE_WORKFLOWS_NOT_YET_ON_WRAPPER):
            with self.subTest(workflow=name):
                self.assertRegex(read(WORKFLOWS / name), r"(?m)^\s+cache: '?maven'?\s*$")

    def test_java_jobs_set_up_maven_once_and_save_after_their_last_maven_command(self):
        for path in workflow_files():
            if path.name in RELEASE_WORKFLOWS_NOT_YET_ON_WRAPPER:
                continue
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
                        match = re.search(r"(?m)^          name: (.+?)\s*$", step)
                        self.assertIsNotNone(match, "give maven-setup a cache name")
                        name = match.group(1)
                        self.assertNotIn(name, seen, f"cache name also used by {seen.get(name)}")
                        seen[name] = where
                        if re.search(r"(?m)^    strategy:\n", job):
                            self.assertIn("${{ matrix.", name, "give each matrix leg its own cache")

    def test_no_job_uses_the_shared_setup_java_maven_cache(self):
        for path in workflow_files():
            if path.name in RELEASE_WORKFLOWS_NOT_YET_ON_WRAPPER:
                continue
            with self.subTest(workflow=path.name):
                self.assertNotRegex(code_lines(read(path)), r"(?m)^\s+cache: '?maven'?\s*$")

    def test_workflows_run_maven_only_through_the_wrapper(self):
        for path in workflow_files():
            if path.name in RELEASE_WORKFLOWS_NOT_YET_ON_WRAPPER:
                continue
            for number, line in enumerate(code_lines(read(path)).splitlines(), start=1):
                if BARE_MVN.search(line):
                    self.fail(f"{path.name}: run ./mvnw or ./mvnw.cmd, not mvn: {line.strip()}")

    def test_windows_shells_run_mvnw_cmd_and_other_shells_run_mvnw(self):
        # mvnw and mvnw.cmd unpack Maven into differently named folders, and maven-setup prepares
        # the one that fits the OS: mvnw.cmd on Windows, mvnw elsewhere.
        for path in workflow_files():
            for job_name, job in workflow_jobs(read(path)).items():
                windows_job = re.search(r"(?m)^    runs-on: windows", job) is not None
                for step in job_steps(job):
                    calls = {match.group(0) for match in WRAPPER_CALL.finditer(code_lines(step))}
                    if not calls:
                        continue
                    windows_shell = WINDOWS_SHELL.search(step) is not None or (
                        windows_job and "\n        shell: bash" not in step)
                    with self.subTest(workflow=path.name, job=job_name, step=step.splitlines()[0]):
                        self.assertEqual({"mvnw.cmd"} if windows_shell else {"mvnw"}, calls)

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
        if rule is None:
            self.skipTest("requireMavenVersion waits until the release workflows use the wrapper")
        self.assertRegex(rule.group(1), rf"^\[{re.escape(wrapper_maven_version())},")


if __name__ == "__main__":
    unittest.main()
