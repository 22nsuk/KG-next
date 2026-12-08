#!/usr/bin/env python3
"""发布资产拓扑: public GitHub Release assets and their release relationships.

The topology describes a version's release results: each asset's stable identity,
filename rule, owning platform, publishing roles, and workflow unit. It does not
package, hash, or publish those assets.

It is the only definition of public asset filenames. Packaging, validation,
publishing, and tests refer to an asset by its key (its role, for example
``windows_portable``) and ask this module, or its ``name`` and
``expected-names`` commands, for the filename of a given release.

The download table of the release notes is generated here too: ``notes-table``
prints it for a release, and ``notes-template`` keeps the copies in
docs/RELEASE_NOTES_TEMPLATE.md current.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from enum import Enum
from pathlib import Path
import re
import sys


DATE_TAG_PATTERN = re.compile(r"\d{4}-\d{2}-\d{2}")
RELEASE_TAG_PATTERN = re.compile(r"next-(?P<date>\d{4}-\d{2}-\d{2})\.(?P<serial>[1-9][0-9]*)")
# Packaging scripts default to this display version for a local build without a release tag.
DEVELOPMENT_RELEASE_TAG = "next-dev"


class TopologyError(RuntimeError):
    """Unsupported platform or invalid required topology input."""


class Role(Enum):
    RELEASE_NOTES = "release_notes"
    DIRECT_DOWNLOAD = "direct_download"
    PROVENANCE = "provenance"


class FilenameKind(Enum):
    RELEASE_PREFIXED = "release_prefixed"
    LITERAL = "literal"


class CandidateClass(Enum):
    PORTABLE_PRODUCT = "portable-product"
    INSTALLER_PRODUCT = "installer-product"
    LINUX_PRODUCT = "linux-product"
    DMG_PRODUCT = "dmg-product"
    CORE_UPDATE = "core-update"
    SUPPORT = "support"


@dataclass(frozen=True)
class FilenameRule:
    kind: FilenameKind
    value: str

    def render(self, date_tag: str, release_tag: str) -> str:
        prefix = release_prefix(date_tag, release_tag)
        if self.kind is FilenameKind.LITERAL:
            return self.value
        return f"{prefix}{self.value}"

    def render_placeholder(self) -> str:
        """The filename as documentation writes it for any numbered release."""
        if self.kind is FilenameKind.LITERAL:
            return self.value
        return f"{PLACEHOLDER_PREFIX}{self.value}"

    def matches(
        self,
        name: str,
        *,
        date_tag: str | None = None,
        release_tag: str | None = None,
    ) -> bool:
        """Whether a numbered release renders this rule as name.

        date_tag and release_tag, when given, narrow the match to that release.
        """
        if self.kind is FilenameKind.LITERAL:
            return name == self.value
        match = re.fullmatch(RELEASE_PREFIX_PATTERN + re.escape(self.value), name)
        if match is None:
            return False
        if date_tag is not None and match.group("date") != date_tag:
            return False
        if release_tag is not None:
            tag = RELEASE_TAG_PATTERN.fullmatch(release_tag)
            if tag is None or tag.group("date", "serial") != match.group("date", "serial"):
                return False
        return True


@dataclass(frozen=True)
class ReleaseAsset:
    key: str
    filename: FilenameRule
    platform: str
    architecture: str
    candidate_class: CandidateClass
    runnable: bool
    roles: frozenset[Role]
    public_order: int
    release_notes_order: int | None = None
    direct_download_order: int | None = None


@dataclass(frozen=True)
class ReleaseUnit:
    platform: str
    publisher_identity: str
    workflow_file: str
    run_name_template: str
    dispatch_inputs: tuple[tuple[str, str], ...]
    assets: tuple[ReleaseAsset, ...]


def require_date_tag(date_tag: str) -> None:
    if DATE_TAG_PATTERN.fullmatch(date_tag) is None:
        raise TopologyError("date-tag must use YYYY-MM-DD")


def require_release_tag(date_tag: str, release_tag: str) -> None:
    """Accept a numbered release of date_tag, or the local development build."""
    require_date_tag(date_tag)
    if release_tag == DEVELOPMENT_RELEASE_TAG:
        return
    match = RELEASE_TAG_PATTERN.fullmatch(release_tag)
    if match is None or match.group("date") != date_tag:
        raise TopologyError(
            f"release-tag must be next-{date_tag}.N or {DEVELOPMENT_RELEASE_TAG}"
        )


# The prefix every release-prefixed public filename of one release shares, and the
# pattern that recognizes it in a numbered release's filename. The label is the
# release tag without "next-": 2026-12-07.2 for next-2026-12-07.2, dev for next-dev.
PRODUCT_PREFIX = "KG-next-"
# Documentation writes the prefix of any numbered release this way.
PLACEHOLDER_PREFIX = f"{PRODUCT_PREFIX}<date>.<N>-"
RELEASE_PREFIX_PATTERN = (
    re.escape(PRODUCT_PREFIX) + r"(?P<date>\d{4}-\d{2}-\d{2})\.(?P<serial>[1-9][0-9]*)-"
)


def release_prefix(date_tag: str, release_tag: str) -> str:
    require_release_tag(date_tag, release_tag)
    return f"{PRODUCT_PREFIX}{release_tag[len('next-'):]}-"


def _asset(
    key: str,
    name: str,
    platform: str,
    architecture: str,
    candidate_class: CandidateClass,
    runnable: bool,
    *,
    public: int,
    literal: bool = False,
    notes_table: int | None = None,
    direct: int | None = None,
) -> ReleaseAsset:
    roles = {Role.PROVENANCE}
    if notes_table is not None:
        roles.add(Role.RELEASE_NOTES)
    if direct is not None:
        roles.add(Role.DIRECT_DOWNLOAD)
    return ReleaseAsset(
        key=key,
        filename=FilenameRule(
            FilenameKind.LITERAL if literal else FilenameKind.RELEASE_PREFIXED,
            name,
        ),
        platform=platform,
        architecture=architecture,
        candidate_class=candidate_class,
        runnable=runnable,
        roles=frozenset(roles),
        public_order=public,
        release_notes_order=notes_table,
        direct_download_order=direct,
    )


_WINDOWS_ASSETS = (
    _asset("windows_opencl_installer", "windows-x64-opencl-installer.exe", "windows", "x86_64", CandidateClass.INSTALLER_PRODUCT, True, public=0, notes_table=4, direct=2),
    _asset("windows_opencl_portable", "windows-x64-opencl-portable.zip", "windows", "x86_64", CandidateClass.PORTABLE_PRODUCT, True, public=1, notes_table=3, direct=0),
    _asset("windows_nvidia_installer", "windows-x64-nvidia-cuda12-installer.exe", "windows", "x86_64", CandidateClass.INSTALLER_PRODUCT, True, public=2, notes_table=1, direct=6),
    _asset("windows_nvidia_portable", "windows-x64-nvidia-cuda12-portable.zip", "windows", "x86_64", CandidateClass.PORTABLE_PRODUCT, True, public=3, notes_table=0, direct=5),
    _asset(
        "windows_directml_experimental",
        "windows-x64-experimental-directml-portable.zip",
        "windows",
        "x86_64",
        CandidateClass.PORTABLE_PRODUCT,
        True,
        public=4,
        notes_table=11,
        direct=7,
    ),
    _asset(
        "windows_openvino_experimental",
        "windows-x64-experimental-openvino-portable.zip",
        "windows",
        "x86_64",
        CandidateClass.PORTABLE_PRODUCT,
        True,
        public=5,
        notes_table=12,
        direct=8,
    ),
    _asset(
        "windows_rocm_gfx103x_experimental",
        "windows-x64-experimental-rocm-gfx103x-portable.zip",
        "windows",
        "x86_64",
        CandidateClass.PORTABLE_PRODUCT,
        True,
        public=6,
        notes_table=13,
        direct=9,
    ),
    _asset(
        "windows_rocm_gfx110x_experimental",
        "windows-x64-experimental-rocm-gfx110x-portable.zip",
        "windows",
        "x86_64",
        CandidateClass.PORTABLE_PRODUCT,
        True,
        public=7,
        notes_table=14,
        direct=10,
    ),
    _asset(
        "windows_rocm_gfx1151_experimental",
        "windows-x64-experimental-rocm-gfx1151-portable.zip",
        "windows",
        "x86_64",
        CandidateClass.PORTABLE_PRODUCT,
        True,
        public=8,
        notes_table=15,
        direct=11,
    ),
    _asset(
        "windows_rocm_gfx120x_experimental",
        "windows-x64-experimental-rocm-gfx120x-portable.zip",
        "windows",
        "x86_64",
        CandidateClass.PORTABLE_PRODUCT,
        True,
        public=9,
        notes_table=16,
        direct=12,
    ),
    _asset("windows_installer", "windows-x64-cpu-installer.exe", "windows", "x86_64", CandidateClass.INSTALLER_PRODUCT, True, public=10, notes_table=6, direct=4),
    _asset("windows_portable", "windows-x64-cpu-portable.zip", "windows", "x86_64", CandidateClass.PORTABLE_PRODUCT, True, public=11, notes_table=5, direct=3),
    _asset(
        "windows_no_engine_installer",
        "windows-x64-without-engine-installer.exe",
        "windows",
        "x86_64",
        CandidateClass.INSTALLER_PRODUCT,
        True,
        public=12,
        notes_table=10,
        direct=16,
    ),
    _asset(
        "windows_no_engine_portable",
        "windows-x64-without-engine-portable.zip",
        "windows",
        "x86_64",
        CandidateClass.PORTABLE_PRODUCT,
        True,
        public=13,
        notes_table=9,
        direct=15,
    ),
    _asset("windows_core_update", "windows-x64-app-update.zip", "windows", "x86_64", CandidateClass.CORE_UPDATE, False, public=14, notes_table=17, direct=1),
    _asset(
        "windows_tensorrt_split_001",
        "windows-x64-nvidia-tensorrt-portable.7z.001",
        "windows",
        "x86_64",
        CandidateClass.SUPPORT,
        False,
        public=16,
        notes_table=7,
        direct=13,
    ),
    _asset(
        "windows_tensorrt_split_002",
        "windows-x64-nvidia-tensorrt-portable.7z.002",
        "windows",
        "x86_64",
        CandidateClass.SUPPORT,
        False,
        public=17,
        notes_table=8,
        direct=14,
    ),
    _asset("windows_tensorrt_split_readme", "windows-x64-nvidia-tensorrt-portable.README.txt", "windows", "x86_64", CandidateClass.SUPPORT, False, public=18),
    _asset(
        "windows_tensorrt_split_manifest",
        "windows-x64-nvidia-tensorrt-portable.manifest.json",
        "windows",
        "x86_64",
        CandidateClass.SUPPORT,
        False,
        public=19,
    ),
    _asset("windows_tensorrt_split_sha256", "windows-x64-nvidia-tensorrt-portable.sha256.txt", "windows", "x86_64", CandidateClass.SUPPORT, False, public=20),
    _asset(
        "windows_nvidia_cuda13_portable",
        "windows-x64-nvidia-cuda13-portable.zip",
        "windows",
        "x86_64",
        CandidateClass.PORTABLE_PRODUCT,
        True,
        public=21,
        notes_table=2,
        direct=22,
    ),
)

_LINUX_ASSETS = (
    _asset("linux64_opencl", "linux-x64-opencl.zip", "linux", "x86_64", CandidateClass.LINUX_PRODUCT, True, public=0, notes_table=21, direct=20),
    _asset("linux64_nvidia", "linux-x64-nvidia-cuda12.zip", "linux", "x86_64", CandidateClass.LINUX_PRODUCT, True, public=1, notes_table=20, direct=21),
    _asset("linux64", "linux-x64-cpu.zip", "linux", "x86_64", CandidateClass.LINUX_PRODUCT, True, public=2, notes_table=19, direct=19),
)

_MAC_ARM64_ASSETS = (
    _asset("mac_arm64", "macos-arm64-metal.dmg", "mac-arm64", "arm64", CandidateClass.DMG_PRODUCT, True, public=0, notes_table=18, direct=17),
)

_DISPATCH_INPUTS = (("release_prerelease", "true"),)

_UNITS = (
    ReleaseUnit(
        "windows",
        "Windows",
        "build-windows-release.yml",
        "Windows release {release_tag} | {date_tag} | prerelease={prerelease}",
        _DISPATCH_INPUTS,
        _WINDOWS_ASSETS,
    ),
    ReleaseUnit(
        "linux",
        "Linux",
        "build-linux-release.yml",
        "Linux release {release_tag} | {date_tag} | prerelease={prerelease}",
        _DISPATCH_INPUTS,
        _LINUX_ASSETS,
    ),
    ReleaseUnit(
        "mac-arm64",
        "macOS Apple Silicon",
        "build-macos-arm64-release.yml",
        "macOS Apple Silicon release {release_tag} | {date_tag} | prerelease={prerelease}",
        _DISPATCH_INPUTS,
        _MAC_ARM64_ASSETS,
    ),
)


def platforms() -> tuple[str, ...]:
    return tuple(unit.platform for unit in _UNITS)


def release_units() -> tuple[ReleaseUnit, ...]:
    return _UNITS


def release_unit(platform: str) -> ReleaseUnit:
    for unit in _UNITS:
        if unit.platform == platform:
            return unit
    raise TopologyError(f"Unsupported platform: {platform}")


def assets() -> tuple[ReleaseAsset, ...]:
    return tuple(asset for unit in _UNITS for asset in unit.assets)


def asset(key: str) -> ReleaseAsset:
    for item in assets():
        if item.key == key:
            return item
    raise TopologyError(f"Unknown release asset: {key}")


def asset_name(key: str, date_tag: str, release_tag: str) -> str:
    return asset(key).filename.render(date_tag, release_tag)


def asset_for_name(platform: str, date_tag: str, release_tag: str, name: str) -> ReleaseAsset:
    unit = release_unit(platform)
    require_release_tag(date_tag, release_tag)
    for item in unit.assets:
        if item.filename.render(date_tag, release_tag) == name:
            return item
    raise TopologyError(f"Release asset {name!r} does not belong to platform {platform!r}")


def public_inventory(platform: str, date_tag: str, release_tag: str) -> tuple[str, ...]:
    unit = release_unit(platform)
    return tuple(item.filename.render(date_tag, release_tag) for item in unit.assets)


def provenance_names(platform: str, date_tag: str, release_tag: str) -> tuple[str, ...]:
    return tuple(sorted(public_inventory(platform, date_tag, release_tag)))


def direct_download_names(date_tag: str, release_tag: str) -> tuple[str, ...]:
    ordered = sorted(
        (item for item in assets() if Role.DIRECT_DOWNLOAD in item.roles),
        key=lambda item: item.direct_download_order or 0,
    )
    return tuple(item.filename.render(date_tag, release_tag) for item in ordered)


def release_notes_assets() -> tuple[ReleaseAsset, ...]:
    """The assets of the release notes download table, in table order."""
    return tuple(
        sorted(
            (item for item in assets() if Role.RELEASE_NOTES in item.roles),
            key=lambda item: item.release_notes_order or 0,
        )
    )


# 发布说明下载表: the release notes download table.
#
# It has one row per RELEASE_NOTES asset, in release_notes_order. Each language
# labels an asset with the system it is for and a short note; the rest of the notes
# is written by hand. Name the hardware each package is for, keep the NVIDIA CUDA 12
# packages ahead of OpenCL, and never call OpenCL the recommended build:
# scripts/test_windows_download_guidance.py checks the generated tables.
# docs/RELEASE_NOTES_TEMPLATE.md embeds tables between generated-block markers.
_NOTES_TABLE_HEADERS = {
    "zh": ("你的系统", "直接下载这个", "说明"),
    "en": ("Your system", "Download", "Notes"),
    "ko": ("내 컴퓨터", "파일", "설명"),
}

_NOTES_TABLE_LABELS: dict[str, dict[str, tuple[str, str]]] = {
    "zh": {
        "windows_nvidia_portable": ("Windows 64 位，RTX 20/30/40/50 NVIDIA", "推荐 CUDA 12.8 包，免安装"),
        "windows_nvidia_installer": ("Windows 64 位，RTX 20/30/40/50 NVIDIA", "推荐 CUDA 12.8 包，安装器"),
        "windows_nvidia_cuda13_portable": ("Windows 64 位，NVIDIA", "可选 CUDA 13.2 + cuDNN 9.24 包，免安装"),
        "windows_opencl_portable": ("Windows 64 位，AMD / Intel / 较老 NVIDIA", "OpenCL 兼容版，免安装"),
        "windows_opencl_installer": ("Windows 64 位，AMD / Intel / 较老 NVIDIA", "OpenCL 兼容版，安装器"),
        "windows_portable": ("Windows 64 位，没有合适 GPU", "CPU 兼容版，GPU 版无法启动时也用它，免安装"),
        "windows_installer": ("Windows 64 位，没有合适 GPU", "CPU 兼容版，安装器"),
        "windows_tensorrt_split_001": (
            "Windows 64 位，RTX 30 系及以下 TensorRT",
            "可选离线分卷 1/2。一般先用 NVIDIA 包，在 `KataGo 一键设置` 里按需安装；"
            "离线预装时下载全部分卷及其 README、manifest、SHA-256 文件，从 `.001` 解压",
        ),
        "windows_tensorrt_split_002": ("Windows 64 位，RTX 30 系及以下 TensorRT", "可选离线分卷 2/2"),
        "windows_no_engine_portable": ("Windows 64 位", "想自己决定分析引擎时再选，免安装"),
        "windows_no_engine_installer": ("Windows 64 位", "想保留安装流程，但自己决定分析引擎"),
        "windows_directml_experimental": ("Windows 64 位，支持 DirectX 12 的 GPU", "DirectML 实验版，未在全部真实硬件上验证，免安装"),
        "windows_openvino_experimental": ("Windows 64 位，Intel CPU / 核显 / NPU", "OpenVINO 实验版，未在全部真实硬件上验证，免安装"),
        "windows_rocm_gfx103x_experimental": ("Windows 64 位，AMD RX 6000（RDNA2）", "ROCm 实验版，未在全部真实硬件上验证；先移到 `C:\\KG` 这类短路径再解压"),
        "windows_rocm_gfx110x_experimental": ("Windows 64 位，AMD RX 7000（RDNA3）", "ROCm 实验版，未在全部真实硬件上验证；先移到 `C:\\KG` 这类短路径再解压"),
        "windows_rocm_gfx1151_experimental": ("Windows 64 位，AMD Ryzen AI Max（RDNA3.5）", "ROCm 实验版，未在全部真实硬件上验证；先移到 `C:\\KG` 这类短路径再解压"),
        "windows_rocm_gfx120x_experimental": ("Windows 64 位，AMD RX 9000（RDNA4）", "ROCm 实验版，未在全部真实硬件上验证；先移到 `C:\\KG` 这类短路径再解压"),
        "windows_core_update": (
            "Windows 64 位，已有免安装版",
            "日常升级小包，只替换程序 JAR 和启动配置；需要已有匹配的 JCEF 运行库，否则请用完整包",
        ),
        "mac_arm64": ("macOS Apple Silicon", "M1 / M2 / M3 / M4 等机器"),
        "linux64": ("Linux 64 位", "CPU 整合包"),
        "linux64_nvidia": ("Linux 64 位，NVIDIA", "CUDA 12 整合包"),
        "linux64_opencl": ("Linux 64 位，AMD / Intel GPU", "OpenCL 整合包"),
    },
    "en": {
        "windows_nvidia_portable": ("Windows x64, RTX 20/30/40/50 NVIDIA GPU", "Recommended CUDA 12.8 package, no install"),
        "windows_nvidia_installer": ("Windows x64, RTX 20/30/40/50 NVIDIA GPU", "Recommended CUDA 12.8 package, installer"),
        "windows_nvidia_cuda13_portable": ("Windows x64, NVIDIA GPU", "Optional CUDA 13.2 + cuDNN 9.24 package, no install"),
        "windows_opencl_portable": ("Windows x64, AMD / Intel / older NVIDIA GPU", "OpenCL compatibility build, no install"),
        "windows_opencl_installer": ("Windows x64, AMD / Intel / older NVIDIA GPU", "OpenCL compatibility build, installer"),
        "windows_portable": ("Windows x64, no suitable GPU", "CPU fallback, also when GPU builds cannot start, no install"),
        "windows_installer": ("Windows x64, no suitable GPU", "CPU fallback, installer"),
        "windows_tensorrt_split_001": (
            "Windows x64, RTX 30 series and earlier TensorRT",
            "Optional offline split, part 1/2. Most users start with the NVIDIA package and install "
            "TensorRT from KataGo Auto Setup; for an offline install, download every part with its "
            "README, manifest and SHA-256 file and extract from `.001`",
        ),
        "windows_tensorrt_split_002": ("Windows x64, RTX 30 series and earlier TensorRT", "Optional offline split, part 2/2"),
        "windows_no_engine_portable": ("Windows x64", "Configure your own engine, no install"),
        "windows_no_engine_installer": ("Windows x64", "Configure your own engine, installer"),
        "windows_directml_experimental": ("Windows x64, DirectX 12 GPU", "DirectML experimental build, not verified on all real hardware, no install"),
        "windows_openvino_experimental": ("Windows x64, Intel CPU / integrated GPU / NPU", "OpenVINO experimental build, not verified on all real hardware, no install"),
        "windows_rocm_gfx103x_experimental": ("Windows x64, AMD RX 6000 (RDNA2)", "ROCm experimental build, not verified on all real hardware; move it to a short folder such as `C:\\KG` before extracting"),
        "windows_rocm_gfx110x_experimental": ("Windows x64, AMD RX 7000 (RDNA3)", "ROCm experimental build, not verified on all real hardware; move it to a short folder such as `C:\\KG` before extracting"),
        "windows_rocm_gfx1151_experimental": ("Windows x64, AMD Ryzen AI Max (RDNA3.5)", "ROCm experimental build, not verified on all real hardware; move it to a short folder such as `C:\\KG` before extracting"),
        "windows_rocm_gfx120x_experimental": ("Windows x64, AMD RX 9000 (RDNA4)", "ROCm experimental build, not verified on all real hardware; move it to a short folder such as `C:\\KG` before extracting"),
        "windows_core_update": (
            "Windows x64, existing portable install",
            "Small routine update that replaces only the app JAR and launcher settings; "
            "it needs the matching JCEF runtime, otherwise use a full package",
        ),
        "mac_arm64": ("macOS Apple Silicon", "M1 / M2 / M3 / M4 Macs"),
        "linux64": ("Linux x64", "CPU bundle"),
        "linux64_nvidia": ("Linux x64, NVIDIA GPU", "CUDA 12 bundle"),
        "linux64_opencl": ("Linux x64, AMD / Intel GPU", "OpenCL bundle"),
    },
    "ko": {
        "windows_nvidia_portable": ("Windows, NVIDIA RTX 20/30/40/50", "권장. CUDA 12.8 패키지, 무설치"),
        "windows_nvidia_installer": ("Windows, NVIDIA RTX 20/30/40/50", "권장. CUDA 12.8 패키지, 설치형"),
        "windows_nvidia_cuda13_portable": ("Windows, NVIDIA", "선택. CUDA 13.2 + cuDNN 9.24 패키지, 무설치"),
        "windows_opencl_portable": ("Windows, AMD · Intel · 구형 NVIDIA", "OpenCL 호환판, 무설치"),
        "windows_opencl_installer": ("Windows, AMD · Intel · 구형 NVIDIA", "OpenCL 호환판, 설치형"),
        "windows_portable": ("Windows, 알맞은 GPU 없음", "CPU 패키지. GPU판이 시작되지 않을 때도 씁니다. 무설치"),
        "windows_installer": ("Windows, 알맞은 GPU 없음", "CPU 패키지, 설치형"),
        "windows_tensorrt_split_001": (
            "Windows, RTX 30 이하 TensorRT",
            "선택. 오프라인 분할 패키지 1/2. 보통은 NVIDIA 패키지의 `KataGo 자동 설정`에서 설치합니다. "
            "오프라인으로 설치하려면 모든 조각과 README·manifest·SHA-256 파일을 받아 `.001`부터 풉니다",
        ),
        "windows_tensorrt_split_002": ("Windows, RTX 30 이하 TensorRT", "선택. 오프라인 분할 패키지 2/2"),
        "windows_no_engine_portable": ("Windows, 엔진 직접 설정", "무설치"),
        "windows_no_engine_installer": ("Windows, 엔진 직접 설정", "설치형"),
        "windows_directml_experimental": ("Windows, DirectX 12 GPU", "DirectML 실험판(모든 하드웨어에서 확인하지 않음), 무설치"),
        "windows_openvino_experimental": ("Windows, Intel CPU · 내장 GPU · NPU", "OpenVINO 실험판(모든 하드웨어에서 확인하지 않음), 무설치"),
        "windows_rocm_gfx103x_experimental": ("Windows, AMD RX 6000 (RDNA2)", "ROCm 실험판(모든 하드웨어에서 확인하지 않음). `C:\\KG`처럼 짧은 폴더로 옮긴 뒤 푸세요"),
        "windows_rocm_gfx110x_experimental": ("Windows, AMD RX 7000 (RDNA3)", "ROCm 실험판(모든 하드웨어에서 확인하지 않음). `C:\\KG`처럼 짧은 폴더로 옮긴 뒤 푸세요"),
        "windows_rocm_gfx1151_experimental": ("Windows, AMD Ryzen AI Max (RDNA3.5)", "ROCm 실험판(모든 하드웨어에서 확인하지 않음). `C:\\KG`처럼 짧은 폴더로 옮긴 뒤 푸세요"),
        "windows_rocm_gfx120x_experimental": ("Windows, AMD RX 9000 (RDNA4)", "ROCm 실험판(모든 하드웨어에서 확인하지 않음). `C:\\KG`처럼 짧은 폴더로 옮긴 뒤 푸세요"),
        "windows_core_update": (
            "Windows, 기존 무설치판",
            "작은 업데이트. 앱 JAR와 실행 설정만 바꿉니다. "
            "맞는 JCEF 런타임이 이미 있어야 하고, 아니면 전체 패키지를 쓰세요",
        ),
        "mac_arm64": ("macOS Apple Silicon", "M1 / M2 / M3 / M4"),
        "linux64": ("Linux x64", "CPU 패키지"),
        "linux64_nvidia": ("Linux x64, NVIDIA", "CUDA 12 패키지"),
        "linux64_opencl": ("Linux x64, AMD · Intel GPU", "OpenCL 패키지"),
    },
}


def notes_table_languages() -> tuple[str, ...]:
    return tuple(_NOTES_TABLE_LABELS)


def release_notes_table(language: str, release_tag: str | None = None) -> str:
    """The release notes download table in Markdown, one row per release notes asset.

    Filenames are those of release_tag, a numbered release. Without release_tag they
    keep the KG-next-<date>.<N>- placeholder that release documentation uses.
    """
    labels = _NOTES_TABLE_LABELS.get(language)
    if labels is None:
        raise TopologyError(f"Unsupported release notes language: {language}")
    date_tag = None
    if release_tag is not None:
        match = RELEASE_TAG_PATTERN.fullmatch(release_tag)
        if match is None:
            raise TopologyError("release-tag must be next-YYYY-MM-DD.N")
        date_tag = match.group("date")
    table = release_notes_assets()
    if set(labels) != {item.key for item in table}:
        raise TopologyError(f"{language} release notes labels must cover exactly the release notes assets")
    rows = [_NOTES_TABLE_HEADERS[language], ("---", "---", "---")]
    for item in table:
        system, note = labels[item.key]
        if date_tag is None:
            name = item.filename.render_placeholder()
        else:
            name = item.filename.render(date_tag, release_tag)
        rows.append((system, f"`{name}`", note))
    return "".join(f"| {' | '.join(row)} |\n" for row in rows)


NOTES_TEMPLATE = Path(__file__).resolve().parents[1] / "docs" / "RELEASE_NOTES_TEMPLATE.md"
_NOTES_BLOCK_BEGIN = "<!-- BEGIN generated notes-table "
_NOTES_BLOCK_END = "<!-- END generated notes-table "
_NOTES_BLOCK = re.compile(
    r"(?P<begin><!-- BEGIN generated notes-table (?P<language>[a-z]+)[^\n]*-->\n)"
    r".*?"
    r"(?P<end><!-- END generated notes-table (?P=language) -->)",
    re.DOTALL,
)


def notes_template_languages(text: str) -> tuple[str, ...]:
    """The languages of the generated download-table blocks in a notes template."""
    blocks = tuple(match.group("language") for match in _NOTES_BLOCK.finditer(text))
    if len(blocks) != text.count(_NOTES_BLOCK_BEGIN) or len(blocks) != text.count(_NOTES_BLOCK_END):
        raise TopologyError("release notes template has an unmatched generated notes-table marker")
    return blocks


def render_notes_template(text: str) -> str:
    """text with every generated download-table block replaced by the current table."""
    if not notes_template_languages(text):
        raise TopologyError("release notes template has no generated notes-table block")
    return _NOTES_BLOCK.sub(
        lambda match: (
            f"{match.group('begin')}\n{release_notes_table(match.group('language'))}\n{match.group('end')}"
        ),
        text,
    )


def sync_notes_template(path: Path, *, write: bool) -> bool:
    """Whether the template's generated tables are current; with write, make them so."""
    text = path.read_text(encoding="utf-8")
    current = render_notes_template(text)
    if current == text:
        return True
    if not write:
        return False
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        handle.write(current)
    return True


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)
    expected = subparsers.add_parser(
        "expected-names",
        help="Print public inventory filenames, one per line, in topology order",
    )
    expected.add_argument("--platform", required=True)
    expected.add_argument("--date-tag", required=True)
    expected.add_argument("--release-tag", required=True)
    named = subparsers.add_parser(
        "name",
        help="Print the filename of each asset key, one per line, in argument order",
    )
    named.add_argument("--date-tag", required=True)
    named.add_argument("--release-tag", required=True)
    named.add_argument("keys", nargs="+", metavar="KEY")
    prefixed = subparsers.add_parser(
        "prefix",
        help="Print the filename prefix shared by the release's public assets",
    )
    prefixed.add_argument("--date-tag", required=True)
    prefixed.add_argument("--release-tag", required=True)
    notes_table = subparsers.add_parser(
        "notes-table",
        help="Print the release notes download table in Markdown",
    )
    notes_table.add_argument("--language", required=True, choices=notes_table_languages())
    notes_table.add_argument(
        "--release-tag",
        help="Numbered release tag; without it, filenames keep the <date>.<N> placeholder",
    )
    notes_template = subparsers.add_parser(
        "notes-template",
        help="Check the generated download tables of a release notes template; --write refreshes them",
    )
    notes_template.add_argument("template", nargs="?", type=Path, default=NOTES_TEMPLATE)
    notes_template.add_argument("--write", action="store_true")
    args = parser.parse_args(argv)
    # Every command writes UTF-8 with LF. The notes table goes into files compared byte for byte;
    # build-windows-release.yml already strips the CR that `name` used to print on Windows.
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", newline="\n")
    try:
        if args.command == "notes-template":
            if sync_notes_template(args.template, write=args.write):
                return 0
            print(
                f"{args.template}: generated download tables are out of date; run "
                "python3 scripts/release_asset_topology.py notes-template --write",
                file=sys.stderr,
            )
            return 1
        if args.command == "notes-table":
            sys.stdout.write(release_notes_table(args.language, args.release_tag))
            return 0
        if args.command == "name":
            names = tuple(
                asset_name(key, args.date_tag, args.release_tag) for key in args.keys
            )
        elif args.command == "prefix":
            names = (release_prefix(args.date_tag, args.release_tag),)
        else:
            names = public_inventory(args.platform, args.date_tag, args.release_tag)
    except TopologyError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    for name in names:
        print(name)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
