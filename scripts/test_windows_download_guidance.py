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
PACKAGE_OVERVIEWS = {"zh": ROOT / "docs" / "PACKAGES.md", "en": ROOT / "docs" / "PACKAGES_EN.md"}
# How each package overview words its split of a release's files, and the numbers in other
# sentences that must agree with it.
OVERVIEW_COUNTS = {
    "zh": (
        ("每次发布公开 {files} 个文件", "{stable} 个首次下载稳定资产",
         "{cuda13} 个 Windows NVIDIA CUDA 13.2 可选便携包", "{volumes} 个 TensorRT 可选离线分卷",
         "共 {volume_files} 个文件", "{experimental} 个 Windows 实验便携包",
         "{update} 个 Windows 免安装小更新包"),
        {"stable": r"(\d+) 个(?:首次下载)?稳定", "experimental": r"(\d+) 个 \S+ ?实验便携包"},
    ),
    "en": (
        ("Each release publishes {files} files", "{stable} stable first-download assets",
         "{cuda13} optional Windows NVIDIA CUDA 13.2 portable package",
         "{volumes} optional TensorRT offline split volumes",
         "{volume_files} README, manifest, and SHA-256 files",
         "{experimental} Windows experimental portable packages",
         "{update} Windows portable app-update package"),
        {"stable": r"(?i)(\d+) stable", "experimental": r"(\d+) (?:Windows )?experimental"},
    ),
}


# The issue forms' Platform choice for each (platform, architecture) the topology publishes.
ISSUE_FORM_PLATFORMS = {
    ("windows", "x86_64"): "Windows x64",
    ("mac-arm64", "arm64"): "macOS Apple Silicon",
    ("linux", "x86_64"): "Linux x64",
}
# The guides outside the issue forms that tell a reporter what to include, and their sections
# that do.
REPORT_GUIDES = {
    "SUPPORT.md": ("Before You Open A Report", "English Notes"),
    "SECURITY.md": ("Packaging Notes",),
    "CONTRIBUTING.md": ("Before You Open An Issue", "What Makes A Good Bug Report"),
}
# The package names used before #244 (their variants and platform prefixes), and the Intel Mac,
# whose DMG was retired in #229.
RETIRED_PACKAGE_NAMES = (
    r"with[-.]katago",
    r"without\.engine",
    r"`nvidia`",
    r"windows64|windows32|linux64|mac-apple-silicon|mac-intel",
    r"(?i)macos intel|intel mac|apple silicon\W+(?:\w+\W+)?intel",
)


def table_rows(table: str) -> list[list[str]]:
    lines = table.splitlines()
    return [line[len("| "):-len(" |")].split(" | ") for line in lines[2:]]


def dropdown_options(form: str, field_id: str) -> list[str] | None:
    """The options of an issue form field, or None if the form has no such field."""
    lines = [line.strip() for line in form.splitlines()]
    if f"id: {field_id}" not in lines:
        return None
    options: list[str] | None = None
    for line in lines[lines.index(f"id: {field_id}") + 1:]:
        if line.startswith("- type:"):
            break
        if line == "options:":
            options = []
        elif options is not None and line.startswith("- "):
            options.append(line[2:].strip('"'))
        elif options is not None and line:
            break
    return options


def form_fields(form: str) -> list[tuple[str, str | None, str | None, bool]]:
    """Each field of an issue form: its type, id, label, and whether it is required.

    Option labels and option requirements of checkboxes are not the field's.
    """
    fields: list[list] = []
    section = None
    for line in (line.strip() for line in form.splitlines()):
        if line.startswith("- type: "):
            fields.append([line[len("- type: "):], None, None, False])
            section = None
        elif not fields:
            continue
        elif line in ("attributes:", "validations:"):
            section = line[:-1]
        elif section is None and line.startswith("id: "):
            fields[-1][1] = line[len("id: "):]
        elif section == "attributes" and line.startswith("label: "):
            fields[-1][2] = line[len("label: "):]
        elif section == "validations" and line == "required: true":
            fields[-1][3] = True
    return [tuple(field) for field in fields]


def markdown_sections(text: str) -> dict[str, str]:
    """Each level-2 section of a Markdown document by its title, up to the next level-2 heading."""
    parts = re.split(r"^## ", text, flags=re.MULTILINE)[1:]
    return {part.split("\n", 1)[0].strip(): part for part in parts}


def package_overview_counts() -> dict[str, int]:
    """How the package overviews split a release's files, counted from the topology.

    Each release notes asset is one file a user downloads; the TensorRT README, manifest and
    SHA-256 files are the published files outside the release notes table.
    """
    published = topology.assets()
    listed = topology.release_notes_assets()
    names = [item.filename.value for item in listed]
    counts = {
        "files": len(published),
        "cuda13": sum("-nvidia-cuda13-" in name for name in names),
        "volumes": sum(".7z." in name for name in names),
        "volume_files": len(published) - len(listed),
        "experimental": sum("-experimental-" in name for name in names),
        "update": sum(item.candidate_class is topology.CandidateClass.CORE_UPDATE for item in listed),
    }
    counts["stable"] = len(listed) - sum(
        counts[key] for key in ("cuda13", "volumes", "experimental", "update")
    )
    return counts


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

    def test_release_notes_template_images_come_from_this_repository_at_the_release_tag(self) -> None:
        # R2u: the template loaded its picture from the upstream repository's main branch, so a
        # published note would show whatever that branch held later. Every image is this
        # repository's file, at the release tag the note is for, and the file exists here.
        text = NOTES_TEMPLATE.read_text(encoding="utf-8")
        images = re.findall(r"!\[[^\]]*\]\(([^)\s]+)\)", text) + re.findall(r'<img\b[^>]*\bsrc="([^"]+)"', text)
        self.assertTrue(images)
        prefix = "https://raw.githubusercontent.com/22nsuk/KG-next/next-<date>.<N>/"
        for url in images:
            with self.subTest(url=url):
                self.assertTrue(url.startswith(prefix), url)
                self.assertTrue((ROOT / url[len(prefix):]).is_file(), url)

    def test_package_overviews_count_every_published_file(self) -> None:
        # R2m: they once split the files into 12 + 6 + 1, without the CUDA 13 package and the
        # TensorRT volumes; a topology change fails here until the sentences are rewritten.
        counts = package_overview_counts()
        self.assertEqual(len(topology.release_notes_assets()), sum(
            counts[key] for key in ("stable", "cuda13", "volumes", "experimental", "update")
        ))
        for language, path in PACKAGE_OVERVIEWS.items():
            text = path.read_text(encoding="utf-8")
            phrases, numbers = OVERVIEW_COUNTS[language]
            for phrase in phrases:
                with self.subTest(document=path.name, phrase=phrase):
                    self.assertIn(phrase.format(**counts), text)
            for key, pattern in numbers.items():
                with self.subTest(document=path.name, count=key):
                    found = re.findall(pattern, text)
                    self.assertTrue(found)
                    self.assertEqual({str(counts[key])}, set(found))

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

    def test_issue_form_platforms_are_the_published_platforms(self) -> None:
        # R2o: the forms offered Windows x86, which never had an asset, and macOS Intel, whose
        # DMG was retired in #229.
        published = {(item.platform, item.architecture) for item in topology.assets()}
        self.assertEqual(published, set(ISSUE_FORM_PLATFORMS))
        forms = {
            path.name: dropdown_options(path.read_text(encoding="utf-8"), "platform")
            for path in ISSUE_TEMPLATES.glob("*.yml")
        }
        forms = {name: options for name, options in forms.items() if options is not None}
        self.assertEqual({"bug_report.yml", "installation_report.yml"}, set(forms))
        for name, options in forms.items():
            with self.subTest(form=name):
                self.assertEqual([*ISSUE_FORM_PLATFORMS.values(), "Other"], options)

    def test_issue_forms_ask_for_the_package_only_by_its_file_name(self) -> None:
        # R2q: the installation form also asked for a Package Type, offering the package names used
        # before #244 (with-katago, without.engine). The file name says the variant and the form,
        # and test_issue_template_examples_use_the_asset_name_format checks the example it shows.
        questions = {
            path.name: [
                field for field in form_fields(path.read_text(encoding="utf-8"))
                if "package" in f"{field[1]} {field[2]}".lower()
            ]
            for path in ISSUE_TEMPLATES.glob("*.yml")
        }
        questions = {name: fields for name, fields in questions.items() if fields}
        self.assertEqual({"bug_report.yml", "installation_report.yml"}, set(questions))
        for name, fields in questions.items():
            with self.subTest(form=name):
                self.assertEqual([("input", "package_name", "Package Name", True)], fields)

    def test_report_guides_ask_for_the_package_only_by_its_file_name(self) -> None:
        # R2s: SUPPORT, SECURITY and CONTRIBUTING also asked which package a reporter used by the
        # names before #244 (with-katago, nvidia, without.engine), and whether their Mac was Intel.
        # Like the issue forms, they ask for the file name, which says the platform and variant;
        # each guide shows an example, and every example must be a published name.
        published = {asset.filename.render_placeholder() for asset in topology.assets()}
        for name, titles in REPORT_GUIDES.items():
            sections = markdown_sections((ROOT / name).read_text(encoding="utf-8"))
            with self.subTest(guide=name):
                self.assertLessEqual(set(titles), set(sections))
                text = "\n".join(sections[title] for title in titles)
                examples = set(re.findall(r"`(KG-next-[^`\s]+)`", text))
                self.assertTrue(examples)
                self.assertEqual(set(), examples - published)
                for pattern in RETIRED_PACKAGE_NAMES:
                    self.assertIsNone(re.search(pattern, text), pattern)


if __name__ == "__main__":
    unittest.main()
