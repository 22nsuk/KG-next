import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import katago_asset_catalog


class KataGoAssetCatalogTest(unittest.TestCase):
    def test_catalog_is_valid_and_b11_is_default(self):
        catalog = katago_asset_catalog.load_catalog(katago_asset_catalog.DEFAULT_CATALOG)
        default_model = catalog["models"][catalog["defaultModelId"]]

        self.assertEqual("1.18.2", catalog["katagoVersion"])
        self.assertEqual("project-source-build", catalog["origin"])
        self.assertEqual("47aadc08518b3e121f22539796c911002f699584", catalog["katagoSourceCommit"])
        self.assertEqual(15, len(catalog["assets"]))
        self.assertEqual("kata1-tf3-b11c768-s12382M-d6533M.bin.gz", default_model["fileName"])
        self.assertEqual(262041254, default_model["sizeBytes"])
        self.assertEqual("2026-11-01", default_model["publishedAt"])
        self.assertEqual(
            "956c98c653825131233ca63ffe39f2a2270db957faf8650cddc8a60165b438a1",
            default_model["sha256"],
        )
        self.assertTrue(default_model["bundled"])

    def test_cli_reads_a_scalar_path(self):
        completed = subprocess.run(
            [
                sys.executable,
                str(Path(katago_asset_catalog.__file__)),
                "get",
                "assets.windows-nvidia.runtimeProfile",
            ],
            check=True,
            capture_output=True,
            text=True,
        )

        self.assertEqual("cuda12.8-cudnn9", completed.stdout.strip())

    def test_cli_reports_the_version_each_asset_s_engine_reports(self):
        catalog = katago_asset_catalog.load_catalog(katago_asset_catalog.DEFAULT_CATALOG)

        def asset_version(asset_id):
            return subprocess.run(
                [sys.executable, str(Path(katago_asset_catalog.__file__)), "asset-version", asset_id],
                check=True, capture_output=True, text=True,
            ).stdout.strip()

        for asset_id in katago_asset_catalog.CUSTOM_CUDA_TARGETS:
            self.assertEqual(catalog["assets"][asset_id]["katagoVersion"], asset_version(asset_id))
        for asset_id in ("windows-tensorrt", "windows-cpu", "linux-nvidia", "macos-arm64"):
            self.assertEqual(catalog["katagoVersion"], asset_version(asset_id))
        missing = subprocess.run(
            [sys.executable, str(Path(katago_asset_catalog.__file__)), "asset-version", "windows-unknown"],
            capture_output=True, text=True,
        )
        self.assertNotEqual(0, missing.returncode)
        self.assertEqual("", missing.stdout)

    def test_only_fork_assets_state_their_own_katago_version(self):
        catalog = katago_asset_catalog.load_catalog(katago_asset_catalog.DEFAULT_CATALOG)
        for value in (None, "", "1.19", "v1.19.0", "1.19.0-rc1", 1.19):
            candidate = json.loads(json.dumps(catalog))
            if value is None:
                del candidate["assets"]["windows-nvidia-cuda13"]["katagoVersion"]
            else:
                candidate["assets"]["windows-nvidia-cuda13"]["katagoVersion"] = value
            with self.subTest(value=value), self.assertRaises(ValueError):
                katago_asset_catalog.validate_catalog(candidate)
        candidate = json.loads(json.dumps(catalog))
        candidate["assets"]["windows-tensorrt"]["katagoVersion"] = "1.19.0"
        with self.assertRaisesRegex(ValueError, "cannot override source identity"):
            katago_asset_catalog.validate_catalog(candidate)

    def test_only_windows_nvidia_records_the_executable_its_previous_pin_shipped(self):
        catalog = katago_asset_catalog.load_catalog(katago_asset_catalog.DEFAULT_CATALOG)
        nvidia = catalog["assets"]["windows-nvidia"]
        self.assertRegex(nvidia["previousExecutableSha256"], r"^[0-9a-f]{64}$")
        self.assertNotEqual(nvidia["executableSha256"], nvidia["previousExecutableSha256"])
        for asset_id, value in (("windows-nvidia", "0" * 63), ("windows-nvidia", "A" * 64),
                                ("windows-nvidia", nvidia["executableSha256"]),
                                ("windows-nvidia-cuda13", "0" * 64), ("windows-tensorrt", "0" * 64)):
            candidate = json.loads(json.dumps(catalog))
            candidate["assets"][asset_id]["previousExecutableSha256"] = value
            with self.subTest(asset_id=asset_id, value=value), \
                    self.assertRaisesRegex(ValueError, "invalid previousExecutableSha256"):
                katago_asset_catalog.validate_catalog(candidate)

    def test_optional_cuda13_uses_verified_official_asset(self):
        catalog = self.source_catalog()
        asset = catalog['assets']['windows-nvidia-cuda13']
        self.assertEqual('cuda13.2-cudnn9.24', asset['runtimeProfile'])
        self.assertEqual('dynamic', asset['zlibLinkage'])
        self.assertEqual('official-release', asset['origin'])
        self.assertEqual('https://github.com/lightvector/KataGo/releases/download/v1.18.2/'
                         + asset['assetName'], katago_asset_catalog.asset_download_url(catalog, 'windows-nvidia-cuda13'))
        for field, value in [('downloadUrl', 'https://example.com/engine.zip'),
                             ('inventorySha256', ''),
                             ('origin', 'unknown'), ('zlibLinkage', 'static'),
                             ('assetName', 'katago-v1.18.1-cuda13.zip')]:
            candidate = json.loads(json.dumps(catalog))
            candidate['assets']['windows-nvidia-cuda13'][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                katago_asset_catalog.validate_catalog(candidate)

    def test_model_urls_preserve_release_fallback(self):
        catalog = katago_asset_catalog.load_catalog(katago_asset_catalog.DEFAULT_CATALOG)
        self.assertEqual(
            "https://media.katagotraining.org/uploaded/networks/models/kata1/"
            "kata1-tf3-b11c768-s12382M-d6533M.bin.gz",
            katago_asset_catalog.model_download_url(catalog, "b11-flagship"),
        )
        self.assertIn("/v1.17.1/", katago_asset_catalog.model_download_url(catalog, "b10-balanced"))

    def test_validation_rejects_untrusted_model_origin(self):
        catalog = katago_asset_catalog.load_catalog(katago_asset_catalog.DEFAULT_CATALOG)
        catalog["models"]["b11-flagship"]["downloadUrl"] = "https://example.com/model.bin.gz"
        with self.assertRaisesRegex(ValueError, "unsupported official downloadUrl"):
            katago_asset_catalog.validate_catalog(catalog)

    def test_validation_rejects_unpinned_asset(self):
        catalog = katago_asset_catalog.load_catalog(katago_asset_catalog.DEFAULT_CATALOG)
        catalog["assets"]["windows-cpu"]["sha256"] = "missing"
        with tempfile.TemporaryDirectory() as temp_dir:
            path = Path(temp_dir) / "catalog.json"
            path.write_text(json.dumps(catalog), encoding="utf-8")

            with self.assertRaisesRegex(ValueError, "invalid sha256"):
                katago_asset_catalog.load_catalog(path)

    def test_validation_requires_unified_nvidia_executable_digest(self):
        catalog = katago_asset_catalog.load_catalog(katago_asset_catalog.DEFAULT_CATALOG)
        del catalog["assets"]["windows-nvidia"]["executableSha256"]
        with tempfile.TemporaryDirectory() as temp_dir:
            path = Path(temp_dir) / "catalog.json"
            path.write_text(json.dumps(catalog), encoding="utf-8")

            with self.assertRaisesRegex(ValueError, "requires executableSha256"):
                katago_asset_catalog.load_catalog(path)

    def test_static_zlib_linkage_is_limited_to_pinned_project_windows_gpu_assets(self):
        catalog = katago_asset_catalog.load_catalog(katago_asset_catalog.DEFAULT_CATALOG)
        self.assertEqual("static", catalog["assets"]["windows-nvidia"]["zlibLinkage"])
        self.assertEqual("static", catalog["assets"]["windows-tensorrt"]["zlibLinkage"])

        for asset_id, linkage in (("windows-nvidia", None), ("windows-cpu", "static")):
            with self.subTest(asset_id=asset_id, linkage=linkage):
                candidate = json.loads(json.dumps(catalog))
                if linkage is None:
                    candidate["assets"][asset_id].pop("zlibLinkage")
                else:
                    candidate["assets"][asset_id]["zlibLinkage"] = linkage
                with self.assertRaisesRegex(ValueError, "origin-aware zlibLinkage"):
                    katago_asset_catalog.validate_catalog(candidate)

    def source_catalog(self):
        catalog = katago_asset_catalog.load_catalog(katago_asset_catalog.DEFAULT_CATALOG)
        catalog.update(origin="project-source-build", engineReleaseRepository="wimi321/lizzieyzy-next",
                       engineReleaseTag="next-2026-09-17.1")
        for asset in catalog["assets"].values():
            for field in katago_asset_catalog.SOURCE_OVERRIDE_FIELDS + ("sourceMetadataSha256",):
                asset.pop(field, None)
        cuda12 = catalog["assets"]["windows-nvidia"]
        cuda12.pop("origin", None)
        cuda13 = catalog["assets"]["windows-nvidia-cuda13"]
        cuda13.update(origin="official-release", zlibLinkage="dynamic", inventorySha256="a" * 64,
                      assetName="katago-v1.18.2-cuda13.2-cudnn9.24.0-windows-x64.zip")
        cuda13["downloadUrl"] = "https://github.com/lightvector/KataGo/releases/download/v1.18.2/" + cuda13["assetName"]
        for asset_id, asset in catalog["assets"].items():
            if asset.get('origin') == 'official-release':
                continue
            asset["assetName"] = f"katago-source-{catalog['katagoSourceCommit'][:12]}-{asset_id}.zip"
        return catalog

    def test_source_downloads_use_project_but_models_stay_official(self):
        catalog = self.source_catalog()
        katago_asset_catalog.validate_catalog(catalog)
        self.assertTrue(katago_asset_catalog.asset_download_url(catalog, "windows-tensorrt").startswith(
            "https://github.com/wimi321/lizzieyzy-next/releases/download/next-2026-09-17.1/"))
        self.assertIn("lightvector/KataGo", katago_asset_catalog.model_download_url(catalog, "b10-balanced"))

    def test_source_downloads_reject_foreign_repository_mutable_tag_and_wrong_commit(self):
        for field, value in (("engineReleaseRepository", "evil/KataGo"), ("engineReleaseTag", "latest"),
                             ("engineReleaseTag", "next-2026-09-17.1/../other"),
                             ("katagoSourceCommit", "master"), ("origin", "unknown")):
            with self.subTest(field=field, value=value):
                catalog = self.source_catalog()
                catalog[field] = value
                with self.assertRaises(ValueError):
                    katago_asset_catalog.validate_catalog(catalog)

    def test_source_downloads_reject_wrong_asset_name(self):
        for name in ("../engine.zip", "old-engine.zip", "folder\\engine.zip"):
            catalog = self.source_catalog()
            catalog["assets"]["windows-cpu"]["assetName"] = name
            with self.assertRaises(ValueError):
                katago_asset_catalog.validate_catalog(catalog)

    def test_official_origin_cannot_override_repository(self):
        catalog = katago_asset_catalog.load_catalog(katago_asset_catalog.DEFAULT_CATALOG)
        catalog["origin"] = "official-release"
        catalog["engineReleaseRepository"] = "wimi321/lizzieyzy-next"
        with self.assertRaises(ValueError):
            katago_asset_catalog.validate_catalog(catalog)


if __name__ == "__main__":
    unittest.main()
