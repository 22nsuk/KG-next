#!/usr/bin/env python3
"""Regression tests for hardware-specific Windows download guidance."""

from __future__ import annotations

from pathlib import Path
import re
import unittest

from scripts import release_asset_topology as topology


ROOT = Path(__file__).resolve().parents[1]
NOTES_TEMPLATE = ROOT / "docs" / "RELEASE_NOTES_TEMPLATE.md"
ISSUE_TEMPLATES = ROOT / ".github" / "ISSUE_TEMPLATE"
RELEASE_TAG = "next-2099-01-01.1"
# Words that call a build recommended, in each release notes language.
RECOMMENDED = ("推荐", "推薦", "recommend", "권장", "추천", "推奨")


def table_rows(table: str) -> list[list[str]]:
    lines = table.splitlines()
    return [line[len("| "):-len(" |")].split(" | ") for line in lines[2:]]


class WindowsDownloadGuidanceTest(unittest.TestCase):
    def test_current_user_guides_do_not_recommend_opencl_to_everyone(self) -> None:
        files = (
            ROOT / "README.md",
            ROOT / "docs" / "INSTALL.md",
            ROOT / "docs" / "PACKAGES.md",
            ROOT / "docs" / "PACKAGES_EN.md",
            NOTES_TEMPLATE,
            ROOT / "assets" / "package-guide-zh.svg",
            ROOT / "scripts" / "package_windows_exe.sh",
        )
        combined = "\n".join(path.read_text(encoding="utf-8") for path in files)

        forbidden = (
            "Windows 大多数用户",
            "大多数普通用户先下 `windows64.opencl.portable.zip`",
            "Windows：先下 `*windows64.opencl.portable.zip`",
            "Windows 用户先下载 `<date>-windows64.opencl.portable.zip`",
            "Most regular users should start with `windows64.opencl.portable.zip`",
            "Windows: choose `windows64.opencl.portable.zip`",
            "Recommended Windows build for most users",
            "main recommended Windows choice",
            "大多数 Windows 用户先选 opencl portable",
        )
        for phrase in forbidden:
            self.assertNotIn(phrase, combined)

        self.assertIn("RTX 20/30/40/50 NVIDIA", combined)
        self.assertIn("AMD、Intel 或较老 NVIDIA", combined)
        self.assertIn("CPU 兼容版", combined)

        workflow = (
            ROOT / ".github" / "workflows" / "build-windows-release.yml"
        ).read_text(encoding="utf-8")
        install_note_fragment = "NVIDIA CUDA package for RTX 20/30/40/50"
        self.assertIn(install_note_fragment, combined)
        self.assertIn(install_note_fragment, workflow)

    def test_release_notes_download_tables_put_nvidia_before_opencl(self) -> None:
        for language in topology.notes_table_languages():
            with self.subTest(language=language):
                names = [
                    row[1] for row in table_rows(topology.release_notes_table(language, RELEASE_TAG))
                ]
                for platform in ("windows", "linux"):
                    nvidia = next(
                        index for index, name in enumerate(names) if f"-{platform}-x64-nvidia-cuda12" in name
                    )
                    opencl = next(
                        index for index, name in enumerate(names) if f"-{platform}-x64-opencl" in name
                    )
                    self.assertLess(nvidia, opencl, platform)

    def test_release_notes_download_tables_never_recommend_opencl(self) -> None:
        for language in topology.notes_table_languages():
            rows = table_rows(topology.release_notes_table(language, RELEASE_TAG))
            opencl_rows = [row for row in rows if "-opencl" in row[1]]
            self.assertEqual(3, len(opencl_rows), language)
            for system, name, note in opencl_rows:
                with self.subTest(language=language, name=name):
                    for word in RECOMMENDED:
                        self.assertNotIn(word, f"{system} {note}".lower())

    def test_release_notes_template_tables_are_generated_from_the_topology(self) -> None:
        text = NOTES_TEMPLATE.read_text(encoding="utf-8")
        self.assertEqual(("zh", "en"), topology.notes_template_languages(text))
        self.assertEqual(
            topology.render_notes_template(text),
            text,
            "the download tables in docs/RELEASE_NOTES_TEMPLATE.md are out of date; run "
            "python3 scripts/release_asset_topology.py notes-template --write",
        )
        # Prose outside the generated tables may name assets too; each must exist.
        named = set(re.findall(r"`(KG-next-<date>\.<N>-[a-z0-9.-]+)`", text))
        published = {asset.filename.render_placeholder() for asset in topology.assets()}
        self.assertTrue(named)
        self.assertEqual(set(), named - published)

    def test_issue_template_examples_use_the_asset_name_format(self) -> None:
        # A dated example points at one release, and the old ones named files that release never had.
        published = {asset.filename.render_placeholder() for asset in topology.assets()}
        named = {
            (path.name, name)
            for path in ISSUE_TEMPLATES.glob("*.yml")
            for name in re.findall(r"KG-next-[^\s'\"]+", path.read_text(encoding="utf-8"))
        }
        self.assertTrue(named)
        self.assertEqual(set(), {item for item in named if item[1] not in published})


if __name__ == "__main__":
    unittest.main()
