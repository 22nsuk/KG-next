#!/usr/bin/env python3
"""Tests for the fail-closed generated release-notes gate."""

from __future__ import annotations

from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from scripts import publish_release_request as publisher
from scripts import validate_release_notes as validator


DATE_TAG = "2026-12-08"
RELEASE_TAG = f"next-{DATE_TAG}.1"
REPOSITORY = "wimi321/lizzieyzy-next"


def complete_notes() -> str:
    blocks: list[str] = []
    for heading in publisher.LOCALIZED_NOTE_HEADINGS:
        links = []
        for name in publisher.direct_download_names(DATE_TAG, RELEASE_TAG):
            url = (
                f"https://github.com/{REPOSITORY}/releases/download/"
                f"{RELEASE_TAG}/{name}"
            )
            links.append(f"- [`{name}`]({url})")
        blocks.append(
            "\n".join(
                (
                    heading,
                    RELEASE_TAG,
                    "### Updates",
                    "Reviewed changes.",
                    "### Before upgrading",
                    "Back up your settings.",
                    "### Downloads",
                    *links,
                    "### Contact",
                    "Community support.",
                )
            )
        )
    return "\n\n---\n\n".join(blocks)


class GeneratedReleaseNotesValidationTest(unittest.TestCase):
    def validate(self, body: str | None = None, **overrides: str) -> None:
        arguments = {
            "date_tag": DATE_TAG,
            "release_tag": RELEASE_TAG,
            "repository": REPOSITORY,
        }
        arguments.update(overrides)
        validator.validate_generated_release_notes(
            complete_notes() if body is None else body,
            **arguments,
        )

    def test_accepts_complete_notes_for_a_new_release_identity(self) -> None:
        self.validate()

    def test_refuses_to_overwrite_the_manually_audited_current_release(self) -> None:
        for protected in (
            "next-2026-08-19.1",
            "next-2026-08-19.2",
            "next-2026-08-19.3",
            "next-2026-08-19.4",
        ):
            with self.subTest(protected=protected):
                body = (
                    complete_notes()
                    .replace(RELEASE_TAG, protected)
                    .replace(DATE_TAG, "2026-08-19")
                )
                with self.assertRaisesRegex(
                    validator.NotesValidationError, "manually audited"
                ):
                    self.validate(body, date_tag="2026-08-19", release_tag=protected)

    def test_rejects_unresolved_markers(self) -> None:
        with self.assertRaisesRegex(validator.NotesValidationError, "FULL_TEST_COUNT"):
            self.validate(complete_notes() + "\nFULL_TEST_COUNT\n")

    def test_rejects_stale_date_or_invalid_repository(self) -> None:
        with self.assertRaisesRegex(validator.NotesValidationError, "match date_tag"):
            self.validate(release_tag="next-2026-12-09.1")
        with self.assertRaisesRegex(validator.NotesValidationError, "owner/name"):
            self.validate(repository="https://github.com/wimi321/lizzieyzy-next")

    def test_rejects_missing_direct_download_link(self) -> None:
        name = publisher.direct_download_names(DATE_TAG, RELEASE_TAG)[0]
        url = (
            f"https://github.com/{REPOSITORY}/releases/download/"
            f"{RELEASE_TAG}/{name}"
        )
        with self.assertRaisesRegex(validator.NotesValidationError, "directly link"):
            self.validate(complete_notes().replace(f"- [`{name}`]({url})\n", "", 1))


class ReleaseNotesUpdatePreflightTest(unittest.TestCase):
    def invoke(
        self, tag: str, *mode: str, date_tag: str | None = None
    ) -> subprocess.CompletedProcess[str]:
        date_tag = date_tag or tag.removeprefix("next-").split(".")[0]
        return subprocess.run(
            [
                sys.executable, str(Path(validator.__file__)), *mode,
                "--release-tag", tag, "--date-tag", date_tag, "--repository", REPOSITORY,
            ],
            capture_output=True, encoding="utf-8", timeout=30, check=False,
        )

    def test_refuses_the_last_legacy_release_and_earlier_releases(self) -> None:
        for tag in ("next-2026-12-07.2", "next-2026-12-07.1", "next-2026-12-06.10"):
            with self.subTest(tag=tag):
                result = self.invoke(tag, "--preflight")
                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn(f"Refusing to regenerate release notes for {tag}", result.stderr)
                self.assertIn("Keep the published notes and assets unchanged", result.stderr)

    def test_allows_later_numbered_tags_through_preflight(self) -> None:
        for tag in ("next-2026-12-07.3", "next-2026-12-07.10", "next-2026-12-08.1"):
            with self.subTest(tag=tag):
                result = self.invoke(tag, "--preflight")
                self.assertEqual(result.returncode, 0, result.stderr)

    def test_preflight_preserves_specific_protection_for_audited_tags(self) -> None:
        result = self.invoke("next-2026-08-19.1", "--preflight")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("manually audited", result.stderr)

    def test_full_validation_rejects_legacy_target_before_reading_notes(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "not-generated.md"
            result = self.invoke("next-2026-12-07.2", "--notes-file", str(path))
            self.assertEqual(result.returncode, 1, result.stderr)
            self.assertIn("Refusing to regenerate release notes", result.stderr)
            self.assertFalse(path.exists())

    def test_preflight_rejects_mismatched_requested_date(self) -> None:
        result = self.invoke("next-2026-12-08.1", "--preflight", date_tag="2026-12-07")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("must exactly match date_tag", result.stderr)


if __name__ == "__main__":
    unittest.main()
