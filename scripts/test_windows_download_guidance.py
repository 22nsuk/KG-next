#!/usr/bin/env python3
"""Regression tests for hardware-specific Windows download guidance."""

from __future__ import annotations

from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[1]


class WindowsDownloadGuidanceTest(unittest.TestCase):
    def test_current_user_guides_do_not_recommend_opencl_to_everyone(self) -> None:
        files = (
            ROOT / "README.md",
            ROOT / "docs" / "INSTALL.md",
            ROOT / "docs" / "PACKAGES.md",
            ROOT / "docs" / "PACKAGES_EN.md",
            ROOT / "docs" / "RELEASE_NOTES_TEMPLATE.md",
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


if __name__ == "__main__":
    unittest.main()
