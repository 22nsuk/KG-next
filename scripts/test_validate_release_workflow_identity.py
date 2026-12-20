#!/usr/bin/env python3
"""Regression tests for release-mutating workflow identity guards."""

from __future__ import annotations

import io
import json
from pathlib import Path
import re
import unittest
from unittest import mock

from scripts import release_asset_topology as topology
from scripts import validate_release_workflow_identity as identity


DATE_TAG = "2026-08-19"
RELEASE_TAG = f"next-{DATE_TAG}.1"
TARGET_SHA = "a" * 40
REPOSITORY = "wimi321/lizzieyzy-next"


def release(**overrides: object) -> dict[str, object]:
    value: dict[str, object] = {
        "tag_name": RELEASE_TAG,
        "target_commitish": TARGET_SHA,
        "draft": True,
        "prerelease": True,
    }
    value.update(overrides)
    return value


class ReleaseWorkflowIdentityTest(unittest.TestCase):
    def validate(self, **overrides: object) -> dict[str, object]:
        arguments: dict[str, object] = {
            "date_tag": DATE_TAG,
            "release_tag": RELEASE_TAG,
            "prerelease": True,
            "repository": REPOSITORY,
            "tag_sha": TARGET_SHA,
            "releases": [release()],
            "require_draft": True,
            "target_sha": TARGET_SHA,
            "github_ref": f"refs/tags/{RELEASE_TAG}",
        }
        arguments.update(overrides)
        return identity.validate_requested_identity(**arguments)

    def test_accepts_exact_draft_tag_date_prerelease_and_target(self) -> None:
        self.assertEqual(RELEASE_TAG, self.validate()["tag_name"])

    def test_rejects_stale_or_invalid_date_tag_pair(self) -> None:
        for date_tag, release_tag in (
            ("2026-08-18", RELEASE_TAG),
            ("2026-02-30", "next-2026-02-30.1"),
            (DATE_TAG, f"next-{DATE_TAG}.0"),
        ):
            with self.subTest(date_tag=date_tag, release_tag=release_tag):
                with self.assertRaises(identity.IdentityError):
                    self.validate(date_tag=date_tag, release_tag=release_tag)

    def test_rejects_ambiguous_or_missing_release(self) -> None:
        for releases in ([], [release(), release()]):
            with self.subTest(count=len(releases)):
                with self.assertRaisesRegex(identity.IdentityError, "exactly one"):
                    self.validate(releases=releases)

    def test_rejects_release_target_or_tag_commit_mismatch(self) -> None:
        with self.assertRaisesRegex(identity.IdentityError, "target_commitish"):
            self.validate(releases=[release(target_commitish="b" * 40)])
        with self.assertRaisesRegex(identity.IdentityError, "target SHA"):
            self.validate(target_sha="b" * 40)

    def test_rejects_prerelease_mismatch(self) -> None:
        with self.assertRaisesRegex(identity.IdentityError, "prerelease"):
            self.validate(releases=[release(prerelease=False)])

    def test_rejects_non_draft_upload_target(self) -> None:
        with self.assertRaisesRegex(identity.IdentityError, "existing draft"):
            self.validate(releases=[release(draft=False)])

    def test_rejects_dispatch_from_non_tag_ref(self) -> None:
        with self.assertRaisesRegex(identity.IdentityError, "exact release tag ref"):
            self.validate(github_ref="refs/heads/main")

    def test_published_release_can_be_validated_without_build_ref(self) -> None:
        validated = self.validate(
            releases=[release(draft=False)],
            require_draft=False,
            target_sha=None,
            github_ref=None,
        )
        self.assertFalse(validated["draft"])


class GitHubIdentityRetryTest(unittest.TestCase):
    class Response:
        def __enter__(self) -> "GitHubIdentityRetryTest.Response":
            return self

        def __exit__(self, *_args: object) -> None:
            return None

        def read(self, _limit: int | None = None) -> bytes:
            return b'{"ok": true}'

    def test_retries_429_5xx_and_rate_limited_403(self) -> None:
        for status, headers in (
            (429, {"Retry-After": "0"}),
            (502, {}),
            (403, {"X-RateLimit-Remaining": "0", "Retry-After": "0"}),
        ):
            with self.subTest(status=status):
                delays: list[float] = []
                client = identity.GitHubIdentityClient(
                    REPOSITORY,
                    "token",
                    "https://api.github.test",
                    sleep=delays.append,
                    retry_attempts=2,
                )
                failure = identity.HTTPError(
                    "https://api.github.test/example",
                    status,
                    "transient",
                    headers,
                    io.BytesIO(b"try again"),
                )
                with mock.patch.object(
                    identity,
                    "urlopen",
                    side_effect=[failure, self.Response()],
                ) as request:
                    self.assertEqual({"ok": True}, client.get_json("/example"))
                self.assertEqual(2, request.call_count)
                self.assertEqual(1, len(delays))


class ReleaseWorkflowIdentityWiringTest(unittest.TestCase):
    root = Path(__file__).resolve().parents[1]
    build_workflows = (
        "build-windows-release.yml",
        "build-linux-release.yml",
        "build-macos-arm64-release.yml",
    )

    def workflow(self, name: str) -> str:
        return (self.root / ".github/workflows" / name).read_text(encoding="utf-8")

    @staticmethod
    def shell_bodies(workflow: str) -> tuple[str, ...]:
        """Extract run values well enough to audit expressions without a YAML dependency."""
        lines = workflow.splitlines()
        bodies: list[str] = []
        for index, line in enumerate(lines):
            match = re.match(r"^(\s*)run:\s*(.*)$", line)
            if match is None:
                continue
            indent = len(match.group(1))
            value = match.group(2)
            if value not in {"|", "|-", "|+", ">", ">-", ">+"}:
                bodies.append(value)
                continue
            block: list[str] = []
            for nested in lines[index + 1 :]:
                if nested.strip() and len(nested) - len(nested.lstrip()) <= indent:
                    break
                block.append(nested)
            bodies.append("\n".join(block))
        return tuple(bodies)

    def test_release_mutating_workflows_have_no_stale_date_or_tag_defaults(self) -> None:
        for name in self.build_workflows:
            with self.subTest(workflow=name):
                workflow = self.workflow(name)
                self.assertNotIn("default: 2026-", workflow)
                self.assertNotRegex(workflow, r"default:\s+next-")
                self.assertIn("release_prerelease:", workflow)
                self.assertIn("validate_release_workflow_identity.py", workflow)

    def test_build_run_names_attest_exact_dispatch_inputs(self) -> None:
        expected_names = {
            unit.workflow_file: unit.run_name_template.format(
                date_tag="${{ inputs.date_tag }}",
                release_tag="${{ inputs.release_tag }}",
                prerelease="${{ inputs.release_prerelease }}",
            )
            for unit in topology.release_units()
        }
        for name in self.build_workflows:
            with self.subTest(workflow=name):
                workflow = self.workflow(name)
                self.assertIn(f'run-name: "{expected_names[name]}"', workflow)
                self.assertIn("--target-sha \"$RELEASE_TARGET_SHA\"", workflow)
                self.assertIn("--github-ref \"$RELEASE_GITHUB_REF\"", workflow)
                self.assertIn("--require-draft", workflow)

    def test_dispatch_inputs_are_env_isolated_from_every_shell(self) -> None:
        # A payload such as `next-$(touch owned).1` must only become inert env data;
        # GitHub must never splice it into generated Bash or PowerShell source.
        for name in self.build_workflows:
            with self.subTest(workflow=name):
                workflow = self.workflow(name)
                self.assertIn("RELEASE_DATE_TAG: ${{ inputs.date_tag }}", workflow)
                self.assertIn("RELEASE_TAG: ${{ inputs.release_tag }}", workflow)
                self.assertIn(
                    "RELEASE_PRERELEASE: ${{ inputs.release_prerelease }}", workflow
                )
                for line in workflow.splitlines():
                    if "${{ inputs." not in line:
                        continue
                    self.assertTrue(
                        line.startswith("run-name:")
                        or re.match(r"^\s+RELEASE_[A-Z_]+:", line) is not None
                        or line.strip()
                        == "group: release-${{ github.workflow }}-${{ inputs.release_tag }}",
                        f"dispatch input escapes env isolation in {name}: {line}",
                    )
                for body in self.shell_bodies(workflow):
                    self.assertNotIn("${{ inputs.", body)
                    self.assertNotIn("eval ", body)
                    self.assertNotIn("bash -c", body)
                    self.assertNotIn("sh -c", body)

    def test_token_bearing_shells_use_quoted_env_identity(self) -> None:
        for name in self.build_workflows:
            with self.subTest(workflow=name):
                workflow = self.workflow(name)
                self.assertIn('--date-tag "$RELEASE_DATE_TAG"', workflow)
                self.assertIn('--release-tag "$RELEASE_TAG"', workflow)
                self.assertIn('--prerelease "$RELEASE_PRERELEASE"', workflow)
                self.assertIn('--repository "$RELEASE_REPOSITORY"', workflow)

    def test_builds_publish_run_bound_provenance_after_platform_gates(self) -> None:
        platforms = {
            "build-windows-release.yml": "windows",
            "build-linux-release.yml": "linux",
            "build-macos-arm64-release.yml": "mac-arm64",
        }
        validation_steps = {
            "build-windows-release.yml": "Validate public Windows assets",
            "build-linux-release.yml": "Validate public Linux assets",
            "build-macos-arm64-release.yml": "Validate public macOS arm64 assets",
        }
        for name, platform in platforms.items():
            with self.subTest(workflow=name):
                workflow = self.workflow(name)
                create = workflow.index("Create run-bound release asset provenance")
                provenance_upload = workflow.index(
                    "Upload run-bound release asset provenance"
                )
                release_upload = workflow.index(
                    "Upload verified assets to draft release"
                )
                self.assertLess(workflow.index(validation_steps[name]), create)
                self.assertLess(create, provenance_upload)
                self.assertLess(provenance_upload, release_upload)
                self.assertIn(f"--platform {platform}", workflow)
                self.assertIn('--target-sha "$RELEASE_TARGET_SHA"', workflow)
                self.assertIn('--run-id "$RELEASE_RUN_ID"', workflow)
                self.assertIn('--run-attempt "$RELEASE_RUN_ATTEMPT"', workflow)
                self.assertIn(
                    f"name: release-asset-provenance-{platform}-attempt-"
                    "${{ github.run_attempt }}",
                    workflow,
                )
                self.assertIn("if-no-files-found: error", workflow[create:release_upload])

    def test_every_upload_is_guarded_immutable_and_windows_upload_is_last(self) -> None:
        for name in self.build_workflows:
            with self.subTest(workflow=name):
                workflow = self.workflow(name)
                self.assertNotIn("--clobber", workflow)
                self.assertEqual(1, workflow.count("upload_release_assets.py"))
                self.assertEqual(2, workflow.count("validate_release_workflow_identity.py"))
                upload = workflow.index("Upload verified assets to draft release")
                final_guard = workflow.index(
                    "validate_release_workflow_identity.py", upload
                )
                self.assertLess(
                    final_guard,
                    workflow.index("upload_release_assets.py"),
                )
                self.assertIn("timeout-minutes: 90", workflow[upload:])

        windows = self.workflow("build-windows-release.yml")
        upload = windows.index("Upload verified assets to draft release")
        self.assertLess(windows.index("Smoke test bundled Windows app images"), upload)
        self.assertLess(windows.index("Smoke test Windows upgrade install path"), upload)
        self.assertLess(windows.index("Upload Windows smoke logs"), upload)
        provenance = windows.index("Create run-bound release asset provenance")
        self.assertLess(windows.index("Smoke test bundled Windows app images"), provenance)
        self.assertLess(windows.index("Smoke test Windows upgrade install path"), provenance)
        self.assertLess(windows.index("Upload Windows smoke logs"), provenance)

    def test_windows_build_job_timeout_stays_bounded(self) -> None:
        workflow = self.workflow("build-windows-release.yml")
        self.assertRegex(
            workflow,
            r"runs-on: windows-latest\s+timeout-minutes: 190",
        )
        self.assertNotIn("timeout-minutes: 300", workflow)

    def test_windows_katago_version_audit_uses_runtime_checks_when_possible(self) -> None:
        workflow = self.workflow("build-windows-release.yml")
        runtime_start = workflow.index("runtime_version_engines=(")
        static_start = workflow.index("driver_gated_static_engines=(")
        runtime_block = workflow[runtime_start:static_start]
        static_end = workflow.index("\n          )\n", static_start)
        static_block = workflow[static_start:static_end]

        for flavor in (
            "app-image-with-katago",
            "app-image-opencl",
            "app-image-experimental.directml",
            "app-image-experimental.openvino",
            "app-image-experimental.rocm.gfx103x",
            "app-image-experimental.rocm.gfx110x",
            "app-image-experimental.rocm.gfx1151",
            "app-image-experimental.rocm.gfx120x",
        ):
            self.assertIn(flavor, runtime_block)
        self.assertNotIn("app-image-nvidia/", runtime_block)
        self.assertNotIn("app-image-nvidia.tensorrt", runtime_block)

        self.assertIn("app-image-nvidia/", static_block)
        self.assertIn("katago-human-sl-cuda.exe", static_block)
        self.assertNotIn("app-image-experimental", static_block)
        self.assertIn('for engine in "${runtime_version_engines[@]}"', workflow)
        self.assertIn('version_output="$("$engine" version 2>&1)"', workflow)
        self.assertIn(
            '"${driver_gated_static_engines[@]}"',
            workflow,
        )

    def test_windows_static_version_audit_expects_each_binary_s_own_catalog_asset(self) -> None:
        # The fork CUDA engines report their own release's version (1.19.0 for kg-next-a51f2e034a27)
        # while TensorRT stays on the catalog-wide one, so one shared expected version would fail.
        workflow = self.workflow("build-windows-release.yml")
        static_start = workflow.index("driver_gated_static_engines=(")
        static_end = workflow.index("\n          )\n", static_start)
        entries = re.findall(r'^            "([^"|]+)\|([^"]+)"$', workflow[static_start:static_end], re.M)
        catalog = json.loads((self.root / "src/main/resources/katago-assets.json").read_text(encoding="utf-8"))
        self.assertEqual(
            [
                ("windows-nvidia", "app-image-nvidia/KG-next NVIDIA/app/engines/katago/windows-x64/katago.exe"),
                ("windows-nvidia-cuda13",
                 "app-image-nvidia.cuda13/KG-next NVIDIA CUDA13/app/engines/katago/windows-x64/katago.exe"),
                ("windows-nvidia",
                 "app-image-nvidia.tensorrt/KG-next NVIDIA TensorRT/app/engines/katago/windows-x64/"
                 "katago-human-sl-cuda.exe"),
                ("windows-tensorrt",
                 "app-image-nvidia.tensorrt/KG-next NVIDIA TensorRT/app/engines/katago/windows-x64/katago.exe"),
            ],
            [(asset_id, path.removeprefix("dist/windows/")) for asset_id, path in entries],
        )
        for asset_id, _ in entries:
            self.assertIn(asset_id, catalog["assets"])
        loop = workflow[static_end:workflow.index("audit_katago_package_metadata.py", static_end)]
        self.assertIn('for spec in "${driver_gated_static_engines[@]}"; do', loop)
        self.assertIn('IFS=\'|\' read -r asset_id engine <<<"$spec"', loop)
        self.assertIn(
            'expected_version="$(python3 scripts/katago_asset_catalog.py asset-version "$asset_id")"', loop)
        self.assertIn('--expected-version "$expected_version"', loop)
        self.assertNotIn("get katagoVersion", loop)


CHECKLIST =Path(__file__).resolve().parents[1] / "docs" / "RELEASE_CHECKLIST.md"
# How a checklist step learns which release to write: the id of TAG's release, which gh prints
# only while that release is a draft. A published, missing or unreadable release leaves it empty.
DRAFT_ID_LOOKUP = (
    'RELEASE_ID="$(gh release view "${TAG:?}" --repo 22nsuk/KG-next '
    "--json databaseId,isDraft --jq 'select(.isDraft) | .databaseId')\""
)
DRAFT_RELEASE_PATH = "repos/22nsuk/KG-next/releases/${RELEASE_ID:?}"
# What every PATCH of the draft sends again. In R3 a PATCH of only the body turned the draft's
# tag_name into untagged-..., so the lookup by TAG in the next step no longer found the draft.
DRAFT_TAG_FIELD = '-f tag_name="${TAG:?}"'
HEADING = re.compile(r"^#{1,6} ", re.MULTILINE)


def checklist_commands(text: str) -> list[tuple[str, str]]:
    """(section heading, command) pairs in document order.

    A command is a line of a fenced block, with backslash continuations joined and spaces
    collapsed, or an inline code span of the prose; the notes write R2p fixed was a span.
    """
    commands: list[tuple[str, str]] = []
    heading = ""
    fenced = False
    pending = ""
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith("```"):
            fenced, pending = not fenced, ""
        elif fenced and stripped.endswith("\\"):
            pending += stripped[:-1] + " "
        elif fenced:
            commands.append((heading, " ".join((pending + stripped).split())))
            pending = ""
        elif HEADING.match(line):
            heading = stripped
        else:
            commands.extend((heading, span) for span in re.findall(r"`([^`\n]+)`", line))
    return commands


def api_method(command: str) -> str | None:
    method = re.search(r"(?:-X|--method)[ =]\"?([A-Za-z]+)", command)
    return None if method is None else method.group(1).upper()


def writes_release(command: str) -> bool:
    # The build workflows that gh workflow run and gh run rerun start check the draft themselves
    # (--require-draft, see ReleaseWorkflowIdentityWiringTest); only direct writes are counted here.
    if re.search(r"\bgh release (create|edit|upload|delete|delete-asset)\b", command):
        return True
    if not re.search(r"\bgh api\b", command) or "/releases" not in command:
        return False
    method = api_method(command)
    if method is not None:
        return method != "GET"
    # Without a method, gh api sends POST whenever it has parameters.
    return re.search(r"(?:^| )(?:-[fF]|--field|--raw-field|--input)(?: |=)", command) is not None


def release_write_problems(text: str) -> list[str]:
    """Checklist release writes that do not use a draft id looked up earlier in the same step,
    or that PATCH the draft without sending its tag again."""
    problems: list[str] = []
    checked: set[str] = set()
    for heading, command in checklist_commands(text):
        if re.match(r"(?:export )?RELEASE_ID=", command):
            if command == DRAFT_ID_LOOKUP:
                checked.add(heading)
            else:
                problems.append(f"{heading}: RELEASE_ID must come from the draft lookup: {command}")
        elif not writes_release(command):
            continue
        elif re.search(r"\bgh release create\b", command):
            # Creating the draft is the one write that has no draft to check yet.
            if "--draft" not in command.split():
                problems.append(f"{heading}: the release must be created as a draft: {command}")
        elif DRAFT_RELEASE_PATH not in command:
            problems.append(f"{heading}: write by the checked draft id {DRAFT_RELEASE_PATH}: {command}")
        elif heading not in checked:
            problems.append(f"{heading}: look up the draft id in this step before writing: {command}")
        elif api_method(command) == "PATCH" and f" {DRAFT_TAG_FIELD} " not in f" {command} ":
            problems.append(f"{heading}: a PATCH of the draft must send {DRAFT_TAG_FIELD}: {command}")
    return problems


def replace_in_step(text: str, step: str, old: str, new: str) -> str:
    start = text.index(f"\n### {step}. ") + 1
    next_heading = HEADING.search(text, start + 1)
    end = next_heading.start() if next_heading else len(text)
    body = text[start:end]
    if body.count(old) != 1:
        raise AssertionError(f"step {step} must contain {old!r} exactly once")
    return text[:start] + body.replace(old, new) + text[end:]


class ReleaseChecklistWriteGuardTest(unittest.TestCase):
    """R2h, R2j and R2p each found a manual checklist command that could write to a release other
    than the new draft, such as one still named by an old TAG left in the shell. R3 found that the
    notes write of step 7 untagged the draft it wrote."""

    text = CHECKLIST.read_text(encoding="utf-8")
    lookup = (
        '  RELEASE_ID="$(gh release view "${TAG:?}" --repo 22nsuk/KG-next \\\n'
        "    --json databaseId,isDraft --jq 'select(.isDraft) | .databaseId')\"\n"
    )
    notes_write = (
        '  gh api -X PATCH "repos/22nsuk/KG-next/releases/${RELEASE_ID:?}" \\\n'
        '    -f tag_name="${TAG:?}" -F body=@<说明文件>\n'
    )

    def test_checklist_writes_releases_only_by_a_draft_id_checked_in_the_same_step(self) -> None:
        self.assertEqual([], release_write_problems(self.text))
        writes = [(heading, command) for heading, command in checklist_commands(self.text)
                  if writes_release(command)]
        # The notes and both ways of publishing are among the guarded writes.
        self.assertTrue(any(heading.startswith("### 7.") and "-F body=@" in command
                            for heading, command in writes))
        self.assertEqual(2, sum(heading.startswith("### 8.") and "draft=false" in command
                                for heading, command in writes))

    def test_rejects_release_writes_without_a_prior_draft_lookup(self) -> None:
        old_notes_write = '- 用 `gh release edit "${TAG:?}" --repo 22nsuk/KG-next --notes-file <说明文件>` 写入正文。\n'
        mutations = {
            "lookup removed from step 7": replace_in_step(self.text, "7", self.lookup, ""),
            "notes written before the lookup": replace_in_step(
                replace_in_step(self.text, "7", self.notes_write, ""),
                "7", self.lookup, self.notes_write + self.lookup,
            ),
            "notes written by tag, as before R2p": replace_in_step(
                self.text, "7", self.notes_write, "  ```\n" + old_notes_write + "  ```bash\n",
            ),
            "step 8 relying on the lookup of step 7": replace_in_step(self.text, "8", self.lookup, ""),
            "lookup that also returns published releases": replace_in_step(
                self.text, "7", "select(.isDraft) | .databaseId", ".databaseId",
            ),
            "write by an id set by hand": replace_in_step(
                self.text, "7", self.notes_write, "  RELEASE_ID=1234\n" + self.notes_write,
            ),
            "write without -X, which gh api sends as POST": replace_in_step(
                replace_in_step(self.text, "7", self.lookup, ""),
                "7", "gh api -X PATCH ", "gh api ",
            ),
            "release created already published": replace_in_step(
                self.text, "3", "--draft --prerelease", "--prerelease",
            ),
        }
        for name, mutated in mutations.items():
            with self.subTest(mutation=name):
                self.assertNotEqual(self.text, mutated)
                self.assertTrue(release_write_problems(mutated))

    def test_rejects_draft_patches_that_do_not_send_the_tag(self) -> None:
        r3_notes_write = '  gh api -X PATCH "repos/22nsuk/KG-next/releases/${RELEASE_ID:?}" -F body=@<说明文件>\n'
        mutations = {
            "notes written without the tag, as in R3": replace_in_step(
                self.text, "7", self.notes_write, r3_notes_write,
            ),
            "published as a pre-release without the tag": replace_in_step(
                self.text, "8", '    -f tag_name="${TAG:?}" -F draft=false\n', "    -F draft=false\n",
            ),
            "published as Latest without the tag": replace_in_step(
                self.text, "8", '-f tag_name="${TAG:?}" -F draft=false -F prerelease=false',
                "-F draft=false -F prerelease=false",
            ),
            "tag written out instead of TAG": replace_in_step(
                self.text, "7", '    -f tag_name="${TAG:?}" -F body=@',
                "    -f tag_name=next-2026-12-16.2 -F body=@",
            ),
        }
        for name, mutated in mutations.items():
            with self.subTest(mutation=name):
                self.assertNotEqual(self.text, mutated)
                problems = release_write_problems(mutated)
                self.assertEqual(1, len(problems), problems)
                self.assertIn(DRAFT_TAG_FIELD, problems[0])


if __name__ == "__main__":
    unittest.main()
