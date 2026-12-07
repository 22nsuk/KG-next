#!/usr/bin/env python3
"""发布资产拓扑: public GitHub Release assets and their release relationships.

The topology describes a version's release results: each asset's stable identity,
filename rule, owning platform, publishing roles, and workflow unit. It does not
package, hash, or publish those assets.

It is the only definition of public asset filenames. Packaging, validation,
publishing, and tests refer to an asset by its key (its role, for example
``windows_portable``) and ask this module, or its ``name`` and
``expected-names`` commands, for the filename of a given release.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from enum import Enum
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
    notes: bool = False,
) -> ReleaseAsset:
    roles = {Role.PROVENANCE}
    if notes or notes_table is not None:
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
    _asset("windows_opencl_installer", "windows-x64-opencl-installer.exe", "windows", "x86_64", CandidateClass.INSTALLER_PRODUCT, True, public=0, notes_table=1, direct=2),
    _asset("windows_opencl_portable", "windows-x64-opencl-portable.zip", "windows", "x86_64", CandidateClass.PORTABLE_PRODUCT, True, public=1, notes_table=0, direct=0),
    _asset("windows_nvidia_installer", "windows-x64-nvidia-cuda12-installer.exe", "windows", "x86_64", CandidateClass.INSTALLER_PRODUCT, True, public=2, notes_table=5, direct=6),
    _asset("windows_nvidia_portable", "windows-x64-nvidia-cuda12-portable.zip", "windows", "x86_64", CandidateClass.PORTABLE_PRODUCT, True, public=3, notes_table=4, direct=5),
    _asset(
        "windows_directml_experimental",
        "windows-x64-experimental-directml-portable.zip",
        "windows",
        "x86_64",
        CandidateClass.PORTABLE_PRODUCT,
        True,
        public=4,
        notes_table=6,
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
        notes_table=7,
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
        notes_table=8,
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
        notes_table=9,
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
        notes_table=10,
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
        notes_table=11,
        direct=12,
    ),
    _asset("windows_installer", "windows-x64-cpu-installer.exe", "windows", "x86_64", CandidateClass.INSTALLER_PRODUCT, True, public=10, notes_table=3, direct=4),
    _asset("windows_portable", "windows-x64-cpu-portable.zip", "windows", "x86_64", CandidateClass.PORTABLE_PRODUCT, True, public=11, notes_table=2, direct=3),
    _asset(
        "windows_no_engine_installer",
        "windows-x64-without-engine-installer.exe",
        "windows",
        "x86_64",
        CandidateClass.INSTALLER_PRODUCT,
        True,
        public=12,
        notes_table=13,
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
        notes_table=12,
        direct=15,
    ),
    _asset("windows_core_update", "windows-x64-app-update.zip", "windows", "x86_64", CandidateClass.CORE_UPDATE, False, public=14, notes=True, direct=1),
    _asset(
        "windows_tensorrt_split_001",
        "windows-x64-nvidia-tensorrt-portable.7z.001",
        "windows",
        "x86_64",
        CandidateClass.SUPPORT,
        False,
        public=16,
        notes=True,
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
        notes=True,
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
        notes_table=19,
        direct=22,
    ),
)

_LINUX_ASSETS = (
    _asset("linux64_opencl", "linux-x64-opencl.zip", "linux", "x86_64", CandidateClass.LINUX_PRODUCT, True, public=0, notes_table=17, direct=20),
    _asset("linux64_nvidia", "linux-x64-nvidia-cuda12.zip", "linux", "x86_64", CandidateClass.LINUX_PRODUCT, True, public=1, notes_table=18, direct=21),
    _asset("linux64", "linux-x64-cpu.zip", "linux", "x86_64", CandidateClass.LINUX_PRODUCT, True, public=2, notes_table=16, direct=19),
)

_MAC_ARM64_ASSETS = (
    _asset("mac_arm64", "macos-arm64-metal.dmg", "mac-arm64", "arm64", CandidateClass.DMG_PRODUCT, True, public=0, notes_table=14, direct=17),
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


def release_notes_table_assets() -> tuple[ReleaseAsset, ...]:
    return tuple(
        sorted(
            (item for item in assets() if item.release_notes_order is not None),
            key=lambda item: item.release_notes_order or 0,
        )
    )


def release_notes_assets() -> tuple[ReleaseAsset, ...]:
    table = release_notes_table_assets()
    extras = tuple(
        item
        for item in assets()
        if Role.RELEASE_NOTES in item.roles and item.release_notes_order is None
    )
    return table + extras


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
    args = parser.parse_args(argv)
    try:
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
