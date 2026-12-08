#!/usr/bin/env python3
"""Regression tests for tag-specific multi-language release notes."""

from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET


SCRIPT_PATH = Path(__file__).with_name("generate_release_notes.py")
SPEC = importlib.util.spec_from_file_location("generate_release_notes", SCRIPT_PATH)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError(f"Unable to load {SCRIPT_PATH}")
NOTES = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(NOTES)
topology = NOTES.topology


def release_asset_map(date_tag: str, release_tag: str) -> dict[str, object]:
    asset_map: dict[str, object] = {
        asset.key: asset.filename.render(date_tag, release_tag)
        for asset in topology.assets()
    }
    asset_map["windows_tensorrt_split_parts"] = [
        topology.asset_name("windows_tensorrt_split_001", date_tag, release_tag),
        topology.asset_name("windows_tensorrt_split_002", date_tag, release_tag),
    ]
    return asset_map


class GenerateReleaseNotesTest(unittest.TestCase):
    def setUp(self) -> None:
        self.asset_map = release_asset_map("2099-01-01", "next-2099-01-01.1")

    def build_notes(self, release_tag: str) -> str:
        date_tag = topology.RELEASE_TAG_PATTERN.fullmatch(release_tag).group("date")
        self.asset_map = release_asset_map(date_tag, release_tag)
        return NOTES.build_release_notes(
            self.asset_map,
            {
                "katago_version": "v1.16.5",
                "model_source": "test-model.bin.gz",
            },
            "wimi321/lizzieyzy-next",
            release_tag,
        )

    def assert_current_release_content(self, notes: str) -> None:
        for language in NOTES.RELEASE_LANGUAGES:
            self.assertEqual(1, notes.count(f"## {language}\n"))
        self.assertIn("PR #106", notes)
        self.assertIn("智子云算力", notes)
        self.assertIn("Zhizi Cloud", notes)
        self.assertIn("100% / 150% / 200%", notes)
        self.assertIn(self.asset_map["windows_nvidia_portable"], notes)
        self.assertIn(self.asset_map["windows_directml_experimental"], notes)
        self.assertNotIn("windows64.nvidia50.cuda.portable.zip", notes)
        self.assertIn(self.asset_map["windows_tensorrt_split_001"], notes)
        self.assertNotIn("知子", notes)
        self.assertNotIn("新增“腾讯棋谱”入口", notes)
        self.assertNotIn("新增“騰訊棋譜”入口", notes)

    def test_next_2026_07_13_1_notes_match_the_already_published_build(self) -> None:
        notes = self.build_notes("next-2026-07-13.1")

        self.assert_current_release_content(notes)
        self.assertIn("默认简体中文", notes)
        self.assertNotIn("自动匹配电脑的系统语言", notes)
        self.assertNotIn("matching system language", notes)

    def test_next_2026_07_13_2_notes_include_system_language_detection(self) -> None:
        notes = self.build_notes("next-2026-07-13.2")

        self.assert_current_release_content(notes)
        self.assertIn("自动匹配电脑的系统语言", notes)
        self.assertIn("matching system language", notes)

    def test_bundle_metadata_comes_from_the_shared_katago_asset_catalog(self) -> None:
        metadata = NOTES.load_bundle_metadata()

        self.assertEqual("v1.18.2", metadata["katago_version"])
        self.assertEqual(
            "kata1-tf3-b11c768-s12382M-d6533M.bin.gz", metadata["model_source"]
        )
        self.assertEqual(
            json.loads((Path(__file__).resolve().parents[1] / "src/main/resources/katago-assets.json").read_text())["assets"]["windows-nvidia"]["assetName"],
            metadata["windows_nvidia_bundle"],
        )
        self.assertNotIn("windows_nvidia50_cuda_bundle", metadata)
        self.assertEqual(
            json.loads((Path(__file__).resolve().parents[1] / "src/main/resources/katago-assets.json").read_text())["assets"]["windows-nvidia-cuda13"]["assetName"],
            metadata["windows_nvidia_cuda13_bundle"],
        )

    def test_default_repository_links_to_kg_next(self) -> None:
        with patch("sys.argv", [str(SCRIPT_PATH)]):
            self.assertEqual("22nsuk/KG-next", NOTES.parse_args().repo)

    def test_future_notes_offer_cuda13_separately_in_all_languages(self) -> None:
        notes = NOTES.build_release_notes(
            self.asset_map, NOTES.load_bundle_metadata(), "22nsuk/KG-next", "next-2099-01-01.1"
        )
        for language in NOTES.RELEASE_LANGUAGES:
            start = notes.index(f"## {language}\n")
            next_heading = notes.find("\n## ", start + 1)
            section = notes[start:] if next_heading < 0 else notes[start:next_heading]
            self.assertIn(self.asset_map["windows_nvidia_cuda13_portable"], section)
            self.assertIn("CUDA 13.2 / cuDNN 9.24", section)
            self.assertIn("CUDA 12.8", section)
            self.assertIn(self.asset_map["windows_nvidia_portable"], section)
            self.assertIn(self.asset_map["windows_tensorrt_split_001"], section)

    def test_future_notes_offer_only_the_apple_silicon_dmg(self) -> None:
        notes = NOTES.build_release_notes(
            self.asset_map, NOTES.load_bundle_metadata(), "22nsuk/KG-next", "next-2099-01-01.1"
        )
        for language in NOTES.RELEASE_LANGUAGES:
            with self.subTest(language=language):
                start = notes.index(f"## {language}\n")
                next_heading = notes.find("\n## ", start + 1)
                section = notes[start:] if next_heading < 0 else notes[start:next_heading]
                self.assertIn(self.asset_map["mac_arm64"], section)
                self.assertIn("Intel Mac", section)
        self.assertNotIn("mac-intel", notes)
        self.assertNotIn("macOS Intel", notes)

    def test_future_notes_only_offer_cuda13_when_published(self) -> None:
        cuda13_name = self.asset_map["windows_nvidia_cuda13_portable"]
        asset_map = dict(self.asset_map, windows_nvidia_cuda13_portable=None)
        notes = NOTES.build_release_notes(
            asset_map, NOTES.load_bundle_metadata(), "22nsuk/KG-next", "next-2099-01-01.1"
        )
        self.assertNotIn(cuda13_name, notes)
        self.assertNotIn("requires a CUDA 13 compatible", notes)

    def test_future_notes_explain_browser_runtime_upgrade_in_every_language(self) -> None:
        notes = NOTES.build_release_notes(
            self.asset_map, NOTES.load_bundle_metadata(), "22nsuk/KG-next", "next-2099-01-01.1"
        )
        pom = ET.parse(SCRIPT_PATH.parent.parent / "pom.xml")
        ns = {"m": "http://maven.apache.org/POM/4.0.0"}
        version = pom.findtext(
            ".//m:dependency[m:artifactId='jcefmaven']/m:version", namespaces=ns
        )
        self.assertIsNotNone(version)
        for language in NOTES.RELEASE_LANGUAGES:
            with self.subTest(language=language):
                start = notes.index(f"## {language}\n")
                next_heading = notes.find("\n## ", start + 1)
                section = notes[start:] if next_heading < 0 else notes[start:next_heading]
                self.assertIn(f"JCEF {version}", section)
                self.assertIn("JCEF 127", section)
                self.assertIn("Windows 10+", section)
                self.assertIn("macOS 13+", section)
                self.assertIn("`core-update.zip`", section)
        self.assertIn("Use a full package when upgrading from JCEF 127", notes)
        self.assertIn("only for installations that already have the matching", notes)
        self.assertNotIn("should prefer `windows64.core-update.zip` for routine updates", notes)

    def test_historical_notes_do_not_claim_the_new_browser_runtime(self) -> None:
        notes = self.build_notes("next-2026-07-13.1")
        self.assertNotIn("JCEF 152", notes)
        self.assertNotIn("macOS 13+", notes)


if __name__ == "__main__":
    unittest.main()
