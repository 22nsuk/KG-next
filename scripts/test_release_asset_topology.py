#!/usr/bin/env python3
"""Contract tests for the 发布资产拓扑."""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from scripts import release_asset_provenance as provenance
from scripts import release_asset_topology as topology


DATE_TAG = "2026-08-19"
RELEASE_TAG = f"next-{DATE_TAG}.2"
# Every public filename of RELEASE_TAG starts with this prefix.
PREFIX = f"KG-next-{DATE_TAG}.2-"
SCRIPT = Path(__file__).with_name("release_asset_topology.py")

WINDOWS_PUBLIC = (
    f"{PREFIX}windows-x64-opencl-installer.exe",
    f"{PREFIX}windows-x64-opencl-portable.zip",
    f"{PREFIX}windows-x64-nvidia-cuda12-installer.exe",
    f"{PREFIX}windows-x64-nvidia-cuda12-portable.zip",
    f"{PREFIX}windows-x64-experimental-openvino-portable.zip",
    f"{PREFIX}windows-x64-experimental-rocm-gfx103x-portable.zip",
    f"{PREFIX}windows-x64-experimental-rocm-gfx110x-portable.zip",
    f"{PREFIX}windows-x64-experimental-rocm-gfx1151-portable.zip",
    f"{PREFIX}windows-x64-experimental-rocm-gfx120x-portable.zip",
    f"{PREFIX}windows-x64-cpu-installer.exe",
    f"{PREFIX}windows-x64-cpu-portable.zip",
    f"{PREFIX}windows-x64-without-engine-installer.exe",
    f"{PREFIX}windows-x64-without-engine-portable.zip",
    f"{PREFIX}windows-x64-app-update.zip",
    f"{PREFIX}windows-x64-nvidia-tensorrt-portable.7z.001",
    f"{PREFIX}windows-x64-nvidia-tensorrt-portable.7z.002",
    f"{PREFIX}windows-x64-nvidia-tensorrt-portable.README.txt",
    f"{PREFIX}windows-x64-nvidia-tensorrt-portable.manifest.json",
    f"{PREFIX}windows-x64-nvidia-tensorrt-portable.sha256.txt",
    f"{PREFIX}windows-x64-nvidia-cuda13-portable.zip",
)
LINUX_PUBLIC = (
    f"{PREFIX}linux-x64-opencl.zip",
    f"{PREFIX}linux-x64-nvidia-cuda12.zip",
    f"{PREFIX}linux-x64-cpu.zip",
)
MAC_ARM64_PUBLIC = (f"{PREFIX}macos-arm64-metal.dmg",)
DIRECT_DOWNLOAD = (
    f"{PREFIX}windows-x64-opencl-portable.zip",
    f"{PREFIX}windows-x64-app-update.zip",
    f"{PREFIX}windows-x64-opencl-installer.exe",
    f"{PREFIX}windows-x64-cpu-portable.zip",
    f"{PREFIX}windows-x64-cpu-installer.exe",
    f"{PREFIX}windows-x64-nvidia-cuda12-portable.zip",
    f"{PREFIX}windows-x64-nvidia-cuda12-installer.exe",
    f"{PREFIX}windows-x64-experimental-openvino-portable.zip",
    f"{PREFIX}windows-x64-experimental-rocm-gfx103x-portable.zip",
    f"{PREFIX}windows-x64-experimental-rocm-gfx110x-portable.zip",
    f"{PREFIX}windows-x64-experimental-rocm-gfx1151-portable.zip",
    f"{PREFIX}windows-x64-experimental-rocm-gfx120x-portable.zip",
    f"{PREFIX}windows-x64-nvidia-tensorrt-portable.7z.001",
    f"{PREFIX}windows-x64-nvidia-tensorrt-portable.7z.002",
    f"{PREFIX}windows-x64-without-engine-portable.zip",
    f"{PREFIX}windows-x64-without-engine-installer.exe",
    f"{PREFIX}macos-arm64-metal.dmg",
    f"{PREFIX}linux-x64-cpu.zip",
    f"{PREFIX}linux-x64-opencl.zip",
    f"{PREFIX}linux-x64-nvidia-cuda12.zip",
    f"{PREFIX}windows-x64-nvidia-cuda13-portable.zip",
)
# The release notes download table, in row order. The TensorRT README, manifest and
# SHA-256 files are verification metadata of the split, not downloads of their own.
NOTES_KEYS = (
    "windows_nvidia_portable",
    "windows_nvidia_installer",
    "windows_nvidia_cuda13_portable",
    "windows_opencl_portable",
    "windows_opencl_installer",
    "windows_portable",
    "windows_installer",
    "windows_tensorrt_split_001",
    "windows_tensorrt_split_002",
    "windows_no_engine_portable",
    "windows_no_engine_installer",
    "windows_openvino_experimental",
    "windows_rocm_gfx103x_experimental",
    "windows_rocm_gfx110x_experimental",
    "windows_rocm_gfx1151_experimental",
    "windows_rocm_gfx120x_experimental",
    "windows_core_update",
    "mac_arm64",
    "linux64",
    "linux64_nvidia",
    "linux64_opencl",
)
WORKFLOW_UNITS = (
    (
        "windows",
        "Windows",
        "build-windows-release.yml",
        "Windows release {release_tag} | {date_tag} | prerelease={prerelease}",
    ),
    (
        "linux",
        "Linux",
        "build-linux-release.yml",
        "Linux release {release_tag} | {date_tag} | prerelease={prerelease}",
    ),
    (
        "mac-arm64",
        "macOS Apple Silicon",
        "build-macos-arm64-release.yml",
        "macOS Apple Silicon release {release_tag} | {date_tag} | prerelease={prerelease}",
    ),
)


class ReleaseAssetTopologyContractTest(unittest.TestCase):
    def test_universe_has_exactly_the_current_24_public_assets(self) -> None:
        keys = tuple(asset.key for asset in topology.assets())
        names = tuple(asset.filename.render(DATE_TAG, RELEASE_TAG) for asset in topology.assets())

        self.assertEqual(24, len(keys))
        self.assertEqual(24, len(set(keys)))
        self.assertEqual(
            WINDOWS_PUBLIC + LINUX_PUBLIC + MAC_ARM64_PUBLIC,
            names,
        )
        self.assertEqual(
            0,
            sum(asset.filename.kind is topology.FilenameKind.LITERAL for asset in topology.assets()),
        )
        self.assertEqual(
            (
                f"{PREFIX}windows-x64-nvidia-tensorrt-portable.7z.001",
                f"{PREFIX}windows-x64-nvidia-tensorrt-portable.7z.002",
            ),
            (
                topology.asset_name("windows_tensorrt_split_001", DATE_TAG, RELEASE_TAG),
                topology.asset_name("windows_tensorrt_split_002", DATE_TAG, RELEASE_TAG),
            ),
        )

    def test_platform_inventories_match_current_public_sets(self) -> None:
        self.assertEqual(WINDOWS_PUBLIC, topology.public_inventory("windows", DATE_TAG, RELEASE_TAG))
        self.assertEqual(LINUX_PUBLIC, topology.public_inventory("linux", DATE_TAG, RELEASE_TAG))
        self.assertEqual(
            MAC_ARM64_PUBLIC, topology.public_inventory("mac-arm64", DATE_TAG, RELEASE_TAG)
        )

    def test_intel_mac_is_not_a_release_unit(self) -> None:
        self.assertEqual(("windows", "linux", "mac-arm64"), topology.platforms())
        with self.assertRaisesRegex(topology.TopologyError, "Unsupported platform"):
            topology.release_unit("mac-amd64")
        with self.assertRaisesRegex(topology.TopologyError, "Unknown release asset"):
            topology.asset("mac_amd64")
        names = {asset.filename.render(DATE_TAG, RELEASE_TAG) for asset in topology.assets()}
        self.assertFalse(any("intel" in name or "amd64" in name for name in names), names)
        self.assertFalse(
            (SCRIPT.parents[1] / ".github" / "workflows" / "build-macos-amd64-release.yml").exists()
        )
        self.assertNotIn(
            "build-macos-amd64-release.yml",
            [unit.workflow_file for unit in topology.release_units()],
        )
        # #229: a retired Intel DMG left in a release is an unexpected asset on every platform.
        retired = f"{DATE_TAG}-mac-intel.with-katago.dmg"
        for platform in topology.platforms():
            with self.subTest(platform=platform):
                self.assertNotIn(retired, topology.public_inventory(platform, DATE_TAG, RELEASE_TAG))
                with self.assertRaisesRegex(topology.TopologyError, "does not belong"):
                    topology.asset_for_name(platform, DATE_TAG, RELEASE_TAG, retired)

    def test_directml_is_not_a_release_package(self) -> None:
        # The engine stays in the catalog: the app installs it from KataGo Auto Setup.
        with self.assertRaisesRegex(topology.TopologyError, "Unknown release asset"):
            topology.asset("windows_directml_experimental")
        catalog = json.loads(
            (SCRIPT.parents[1] / "src/main/resources/katago-assets.json").read_text(encoding="utf-8")
        )
        self.assertIn("windows-directml", catalog["assets"])
        for name in (
            ".github/workflows/build-windows-release.yml",
            "scripts/package_windows_exe.sh",
            "scripts/prepare_bundled_katago.sh",
        ):
            with self.subTest(name=name):
                self.assertNotIn(
                    "directml", (SCRIPT.parents[1] / name).read_text(encoding="utf-8").lower()
                )

    def test_cuda13_portable_is_a_separate_runnable_release_candidate(self) -> None:
        name = WINDOWS_PUBLIC[19]
        item = topology.asset_for_name("windows", DATE_TAG, RELEASE_TAG, name)
        self.assertEqual("windows_nvidia_cuda13_portable", item.key)
        self.assertIs(topology.CandidateClass.PORTABLE_PRODUCT, item.candidate_class)
        self.assertTrue(item.runnable)
        self.assertEqual(frozenset(topology.Role), item.roles)
        self.assertIn(name, topology.direct_download_names(DATE_TAG, RELEASE_TAG))
        self.assertIn(name, provenance.expected_asset_names("windows", DATE_TAG, RELEASE_TAG))

    def test_asset_identity_lookup_round_trips_canonical_metadata(self) -> None:
        cases = (
            (
                "windows",
                WINDOWS_PUBLIC[10],
                "windows_portable",
                "x86_64",
                topology.CandidateClass.PORTABLE_PRODUCT,
                True,
            ),
            (
                "windows",
                WINDOWS_PUBLIC[9],
                "windows_installer",
                "x86_64",
                topology.CandidateClass.INSTALLER_PRODUCT,
                True,
            ),
            (
                "windows",
                WINDOWS_PUBLIC[13],
                "windows_core_update",
                "x86_64",
                topology.CandidateClass.CORE_UPDATE,
                False,
            ),
            (
                "windows",
                WINDOWS_PUBLIC[14],
                "windows_tensorrt_split_001",
                "x86_64",
                topology.CandidateClass.SUPPORT,
                False,
            ),
            (
                "linux",
                LINUX_PUBLIC[2],
                "linux64",
                "x86_64",
                topology.CandidateClass.LINUX_PRODUCT,
                True,
            ),
            (
                "mac-arm64",
                MAC_ARM64_PUBLIC[0],
                "mac_arm64",
                "arm64",
                topology.CandidateClass.DMG_PRODUCT,
                True,
            ),
        )

        for platform, name, key, architecture, candidate_class, runnable in cases:
            with self.subTest(key=key):
                item = topology.asset_for_name(platform, DATE_TAG, RELEASE_TAG, name)
                self.assertIs(topology.asset(key), item)
                self.assertEqual(architecture, item.architecture)
                self.assertIs(candidate_class, item.candidate_class)
                self.assertIs(runnable, item.runnable)

        with self.assertRaisesRegex(topology.TopologyError, "does not belong"):
            topology.asset_for_name("linux", DATE_TAG, RELEASE_TAG, WINDOWS_PUBLIC[10])


    def test_role_queries_preserve_current_subsets_and_order(self) -> None:
        self.assertEqual(DIRECT_DOWNLOAD, topology.direct_download_names(DATE_TAG, RELEASE_TAG))
        self.assertEqual(
            NOTES_KEYS,
            tuple(asset.key for asset in topology.release_notes_assets()),
        )
        self.assertEqual(
            {
                "windows_tensorrt_split_readme",
                "windows_tensorrt_split_manifest",
                "windows_tensorrt_split_sha256",
            },
            {asset.key for asset in topology.assets()} - set(NOTES_KEYS),
        )
        self.assertEqual(
            tuple(sorted(WINDOWS_PUBLIC)),
            topology.provenance_names("windows", DATE_TAG, RELEASE_TAG),
        )
        self.assertEqual(
            tuple(sorted(LINUX_PUBLIC)),
            topology.provenance_names("linux", DATE_TAG, RELEASE_TAG),
        )

    def test_release_units_own_workflow_and_platform_identity(self) -> None:
        units = topology.release_units()
        self.assertEqual(
            WORKFLOW_UNITS,
            tuple(
                (
                    unit.platform,
                    unit.publisher_identity,
                    unit.workflow_file,
                    unit.run_name_template,
                )
                for unit in units
            ),
        )
        self.assertEqual(
            WINDOWS_PUBLIC,
            tuple(
                asset.filename.render(DATE_TAG, RELEASE_TAG)
                for asset in topology.release_unit("windows").assets
            ),
        )
        for unit in units:
            self.assertEqual((("release_prerelease", "true"),), unit.dispatch_inputs)

    def test_unsupported_platform_or_invalid_date_tag_fails(self) -> None:
        with self.assertRaisesRegex(topology.TopologyError, "Unsupported platform"):
            topology.public_inventory("win32", DATE_TAG, RELEASE_TAG)
        with self.assertRaisesRegex(topology.TopologyError, "YYYY-MM-DD"):
            topology.public_inventory("linux", "20260819", RELEASE_TAG)
        with self.assertRaisesRegex(topology.TopologyError, "YYYY-MM-DD"):
            topology.public_inventory("linux", "", RELEASE_TAG)

    def test_release_tag_must_be_a_numbered_release_of_the_date_or_dev(self) -> None:
        for release_tag in (
            "",
            "2026-08-19.2",
            "next-2026-08-18.2",
            f"next-{DATE_TAG}",
            f"next-{DATE_TAG}.0",
            f"next-{DATE_TAG}.02",
            f"v{DATE_TAG}.2",
            "dev",
        ):
            with self.subTest(release_tag=release_tag):
                with self.assertRaisesRegex(topology.TopologyError, "release-tag"):
                    topology.public_inventory("linux", DATE_TAG, release_tag)
        self.assertEqual(
            len(LINUX_PUBLIC),
            len(topology.public_inventory("linux", DATE_TAG, topology.DEVELOPMENT_RELEASE_TAG)),
        )
        self.assertEqual(
            len(LINUX_PUBLIC), len(topology.public_inventory("linux", DATE_TAG, f"next-{DATE_TAG}.12"))
        )

    def test_filename_rule_matches_only_its_own_rendered_names(self) -> None:
        rule = topology.asset("linux64").filename
        name = rule.render(DATE_TAG, RELEASE_TAG)
        self.assertTrue(rule.matches(name))
        self.assertTrue(rule.matches(name, date_tag=DATE_TAG))
        self.assertTrue(rule.matches(name, release_tag=RELEASE_TAG))
        self.assertFalse(rule.matches(name, release_tag=f"next-{DATE_TAG}.1"))
        self.assertFalse(rule.matches(name, release_tag=f"next-{DATE_TAG}.12"))
        self.assertFalse(rule.matches(name, date_tag="2026-08-18"))
        self.assertFalse(rule.matches(name, release_tag="next-2026-08-18.2"))
        self.assertFalse(rule.matches(name, release_tag="not-a-tag"))
        self.assertFalse(rule.matches(topology.asset_name("linux64_opencl", DATE_TAG, RELEASE_TAG)))
        self.assertFalse(rule.matches("x" + name))
        self.assertFalse(rule.matches(name + ".sha256"))
        self.assertEqual(
            "linux64",
            topology.asset_for_name("linux", DATE_TAG, RELEASE_TAG, name).key,
        )
        development = rule.render(DATE_TAG, topology.DEVELOPMENT_RELEASE_TAG)
        self.assertEqual("KG-next-dev-linux-x64-cpu.zip", development)
        self.assertFalse(rule.matches(development))


class ExpectedNamesCliTest(unittest.TestCase):
    def run_cli(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, str(SCRIPT), *args],
            check=False,
            capture_output=True,
            text=True,
            encoding="utf-8",
        )

    def test_prints_one_filename_per_line_in_public_order(self) -> None:
        result = self.run_cli(
            "expected-names",
            "--platform",
            "linux",
            "--date-tag",
            DATE_TAG,
            "--release-tag",
            RELEASE_TAG,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("\n".join(LINUX_PUBLIC) + "\n", result.stdout)

    def test_prints_asset_names_by_key_and_the_release_prefix(self) -> None:
        names = self.run_cli(
            "name",
            "--date-tag",
            DATE_TAG,
            "--release-tag",
            RELEASE_TAG,
            "windows_core_update",
            "mac_arm64",
        )
        self.assertEqual(0, names.returncode, names.stderr)
        self.assertEqual(
            f"{WINDOWS_PUBLIC[13]}\n{MAC_ARM64_PUBLIC[0]}\n",
            names.stdout,
        )
        prefix = self.run_cli("prefix", "--date-tag", DATE_TAG, "--release-tag", RELEASE_TAG)
        self.assertEqual(0, prefix.returncode, prefix.stderr)
        self.assertEqual(f"{PREFIX}\n", prefix.stdout)
        unknown = self.run_cli(
            "name", "--date-tag", DATE_TAG, "--release-tag", RELEASE_TAG, "windows64"
        )
        self.assertNotEqual(0, unknown.returncode)
        self.assertIn("Unknown release asset", unknown.stderr)
        self.assertEqual("", unknown.stdout)

    def test_rejects_unsupported_platform_and_invalid_date_tag(self) -> None:
        unsupported = self.run_cli(
            "expected-names",
            "--platform",
            "win32",
            "--date-tag",
            DATE_TAG,
            "--release-tag",
            RELEASE_TAG,
        )
        self.assertNotEqual(0, unsupported.returncode)
        self.assertIn("Unsupported platform", unsupported.stderr)
        invalid = self.run_cli(
            "expected-names",
            "--platform",
            "linux",
            "--date-tag",
            "19-08-2026",
            "--release-tag",
            RELEASE_TAG,
        )
        self.assertNotEqual(0, invalid.returncode)
        mismatched = self.run_cli(
            "expected-names",
            "--platform",
            "linux",
            "--date-tag",
            DATE_TAG,
            "--release-tag",
            "next-2026-08-18.1",
        )
        self.assertNotEqual(0, mismatched.returncode)
        self.assertIn("release-tag", mismatched.stderr)
        missing = self.run_cli("expected-names", "--platform", "linux", "--date-tag", DATE_TAG)
        self.assertNotEqual(0, missing.returncode)
        self.assertEqual("", missing.stdout)

    def test_prints_the_release_notes_table_of_a_release(self) -> None:
        # Raw bytes: the table is pasted into a notes file compared byte for byte,
        # so it is UTF-8 with LF line ends on every platform.
        result = subprocess.run(
            [sys.executable, str(SCRIPT), "notes-table", "--language", "ko", "--release-tag", RELEASE_TAG],
            check=False,
            capture_output=True,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(topology.release_notes_table("ko", RELEASE_TAG).encode("utf-8"), result.stdout)
        self.assertIn(f"`{PREFIX}windows-x64-nvidia-cuda12-portable.zip`".encode("utf-8"), result.stdout)
        development = self.run_cli("notes-table", "--language", "ko", "--release-tag", "next-dev")
        self.assertNotEqual(0, development.returncode)
        self.assertIn("next-YYYY-MM-DD.N", development.stderr)
        self.assertEqual("", development.stdout)
        unsupported = self.run_cli("notes-table", "--language", "th")
        self.assertNotEqual(0, unsupported.returncode)
        self.assertEqual("", unsupported.stdout)

    def test_notes_template_checks_and_refreshes_generated_tables(self) -> None:
        begin = "<!-- BEGIN generated notes-table en: generated -->\n"
        end = "<!-- END generated notes-table en -->\n"
        with tempfile.TemporaryDirectory() as directory:
            template = Path(directory) / "notes.md"
            stale = f"# Notes\n\n{begin}\n| old |\n\n{end}\nprose\n"
            template.write_bytes(stale.encode("utf-8"))

            check = self.run_cli("notes-template", str(template))
            self.assertEqual(1, check.returncode)
            self.assertIn("notes-template --write", check.stderr)
            self.assertEqual(stale.encode("utf-8"), template.read_bytes())

            write = self.run_cli("notes-template", "--write", str(template))
            self.assertEqual(0, write.returncode, write.stderr)
            self.assertEqual(
                f"# Notes\n\n{begin}\n{topology.release_notes_table('en')}\n{end}\nprose\n".encode("utf-8"),
                template.read_bytes(),
            )
            self.assertEqual(0, self.run_cli("notes-template", str(template)).returncode)

            for text, message in (
                ("# Notes\n", "no generated notes-table block"),
                (f"{begin}| old |\n", "unmatched"),
            ):
                with self.subTest(message=message):
                    template.write_bytes(text.encode("utf-8"))
                    result = self.run_cli("notes-template", "--write", str(template))
                    self.assertEqual(1, result.returncode)
                    self.assertIn(message, result.stderr)
                    self.assertEqual(text.encode("utf-8"), template.read_bytes())


class ReleaseNotesTableTest(unittest.TestCase):
    @staticmethod
    def rows(table: str) -> list[list[str]]:
        lines = table.splitlines()
        return [line[len("| "):-len(" |")].split(" | ") for line in lines[2:]]

    def test_each_language_lists_every_release_notes_asset_exactly_once(self) -> None:
        table_assets = topology.release_notes_assets()
        left_out = [asset for asset in topology.assets() if asset not in table_assets]
        self.assertEqual(("zh", "en", "ko"), topology.notes_table_languages())
        for language in topology.notes_table_languages():
            for release_tag in (RELEASE_TAG, None):
                with self.subTest(language=language, release_tag=release_tag):
                    table = topology.release_notes_table(language, release_tag)
                    rows = self.rows(table)
                    self.assertTrue(all(len(row) == 3 and all(row) for row in rows), rows)
                    if release_tag is None:
                        expected = [asset.filename.render_placeholder() for asset in table_assets]
                        hidden = [asset.filename.render_placeholder() for asset in left_out]
                    else:
                        expected = [asset.filename.render(DATE_TAG, RELEASE_TAG) for asset in table_assets]
                        hidden = [asset.filename.render(DATE_TAG, RELEASE_TAG) for asset in left_out]
                    self.assertEqual(expected, [row[1].strip("`") for row in rows])
                    for name in expected:
                        self.assertEqual(1, table.count(name), name)
                    for name in hidden:
                        self.assertNotIn(name, table)
        self.assertEqual(
            f"{PREFIX}windows-x64-nvidia-cuda12-portable.zip",
            self.rows(topology.release_notes_table("en", RELEASE_TAG))[0][1].strip("`"),
        )
        self.assertEqual(
            "KG-next-<date>.<N>-linux-x64-opencl.zip",
            self.rows(topology.release_notes_table("en"))[-1][1].strip("`"),
        )

    def test_labels_must_cover_exactly_the_release_notes_assets(self) -> None:
        labels = topology._NOTES_TABLE_LABELS["en"]
        missing = {key: value for key, value in labels.items() if key != "mac_arm64"}
        extra = {**labels, "windows_tensorrt_split_readme": ("Windows x64", "README")}
        for changed in (missing, extra):
            with self.subTest(keys=len(changed)), patch.dict(topology._NOTES_TABLE_LABELS, {"en": changed}):
                with self.assertRaisesRegex(topology.TopologyError, "cover exactly"):
                    topology.release_notes_table("en", RELEASE_TAG)

    def test_rejects_unknown_language_and_non_release_tags(self) -> None:
        with self.assertRaisesRegex(topology.TopologyError, "Unsupported release notes language"):
            topology.release_notes_table("ja")
        for release_tag in ("next-dev", DATE_TAG, f"next-{DATE_TAG}.01", f"next-{DATE_TAG}"):
            with self.subTest(release_tag=release_tag):
                with self.assertRaisesRegex(topology.TopologyError, "next-YYYY-MM-DD.N"):
                    topology.release_notes_table("en", release_tag)


class TopologyDeletionTest(unittest.TestCase):
    def test_consumers_have_no_independent_asset_catalog(self) -> None:
        self.assertFalse(hasattr(provenance, "PLATFORM_ASSET_SUFFIXES"))
        self.assertEqual(
            topology.provenance_names("linux", DATE_TAG, RELEASE_TAG),
            provenance.expected_asset_names("linux", DATE_TAG, RELEASE_TAG),
        )


class LinuxValidatorSmokeTest(unittest.TestCase):
    validator = Path(__file__).with_name("validate_release_assets.sh")

    def test_validator_stays_compatible_with_macos_bash_3(self) -> None:
        validator_text = self.validator.read_text(encoding="utf-8")
        self.assertNotRegex(validator_text, r"\b(?:mapfile|readarray)\b")

    def run_validator(
        self, release_dir: Path, release_tag: str = RELEASE_TAG
    ) -> subprocess.CompletedProcess[str]:
        bash = os.environ.get("LIZZIE_BASH") or shutil.which("bash") or "bash"
        env = os.environ.copy()
        if os.name == "nt" and Path(bash).is_absolute():
            env.update(
                {
                    "DATE_TAG": DATE_TAG,
                    "RELEASE_TAG": release_tag,
                    "LIZZIE_PYTHON": os.environ.get("LIZZIE_PYTHON", sys.executable),
                    "RELEASE_DIR_PATH": str(release_dir),
                    "VALIDATOR_PATH": str(self.validator),
                }
            )
            command = [
                bash,
                "-lc",
                (
                    'export PYTHON_BIN="$(cygpath -u "$LIZZIE_PYTHON")"; '
                    'bash "$(cygpath -u "$VALIDATOR_PATH")" linux '
                    '"$(cygpath -u "$RELEASE_DIR_PATH")" "$DATE_TAG" "$RELEASE_TAG"'
                ),
            ]
        else:
            command = [
                bash,
                str(self.validator),
                "linux",
                str(release_dir),
                DATE_TAG,
                release_tag,
            ]
        return subprocess.run(
            command,
            check=False,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            env=env,
        )

    def write_linux_inventory(self, release_dir: Path, names: tuple[str, ...]) -> None:
        release_dir.mkdir(parents=True, exist_ok=True)
        for name in names:
            (release_dir / name).write_bytes(b"asset")

    def test_accepts_exact_linux_inventory(self) -> None:
        with tempfile.TemporaryDirectory() as temp:
            release_dir = Path(temp)
            self.write_linux_inventory(release_dir, LINUX_PUBLIC)
            result = self.run_validator(release_dir)
            self.assertEqual(0, result.returncode, result.stderr + result.stdout)
            self.assertIn("Validated public release assets for linux", result.stdout)

    def test_requires_a_release_tag_of_the_date(self) -> None:
        with tempfile.TemporaryDirectory() as temp:
            release_dir = Path(temp)
            self.write_linux_inventory(release_dir, LINUX_PUBLIC)
            for release_tag in ("", "next-2026-08-18.2"):
                with self.subTest(release_tag=release_tag):
                    result = self.run_validator(release_dir, release_tag)
                    self.assertNotEqual(0, result.returncode, result.stdout)
                    self.assertNotIn("Validated public release assets", result.stdout)

    def test_rejects_missing_expected_linux_asset(self) -> None:
        with tempfile.TemporaryDirectory() as temp:
            release_dir = Path(temp)
            self.write_linux_inventory(release_dir, LINUX_PUBLIC[1:])
            result = self.run_validator(release_dir)
            self.assertNotEqual(0, result.returncode)
            combined = result.stdout + result.stderr
            self.assertTrue(
                "Missing expected asset" in combined or "Unexpected asset count" in combined,
                combined,
            )

    def test_rejects_unexpected_helper_asset(self) -> None:
        with tempfile.TemporaryDirectory() as temp:
            release_dir = Path(temp)
            self.write_linux_inventory(release_dir, LINUX_PUBLIC)
            (release_dir / f"{PREFIX}linux-x64-sha256.txt").write_text("deadbeef\n")
            result = self.run_validator(release_dir)
            self.assertNotEqual(0, result.returncode)
            combined = result.stdout + result.stderr
            self.assertTrue(
                "Unexpected helper file" in combined or "Unexpected asset" in combined,
                combined,
            )


if __name__ == "__main__":
    unittest.main()
