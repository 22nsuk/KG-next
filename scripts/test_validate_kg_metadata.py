from contextlib import contextmanager
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from validate_kg_metadata import CATALOG, DOCUMENTS, PROOF, documented_values, validate

ROOT = Path(__file__).resolve().parents[1]
FORK_COMMIT = 'a51f2e034a2735d7310fd7aafe38f15b0c29fa8d'
# kg-next-a51f2e034a27 is upstream v1.19.0 plus fork changes; the other 13 engines stay on v1.18.2.
FORK_VERSION = '1.19.0'
# Documents that say which commit each engine is built from (the README links the catalog instead).
SOURCE_DOCUMENTS = tuple(name for name in DOCUMENTS if name != 'README.md')
# The default weight INSTALL and PACKAGES still described before R2a (#248).
WEIGHT_BEFORE_R2A = {
    'fileName': 'kata1-tf3-b11c768-s12002M-d6304M.bin.gz',
    'size': '262,017,809',
    'published': '· 2026-09-25',
    'sha256': '4a6312e80faadee7b7dd28689a2e87a1efb4640c10132f16290da7a17b4c6d9e',
}
# The default weight values each installation document states.
WEIGHT_STATED = {
    'docs/INSTALL.md': ('fileName', 'size', 'published'),
    'docs/INSTALL_EN.md': ('fileName', 'size', 'published'),
    'docs/PACKAGES.md': ('fileName', 'size', 'published', 'sha256'),
    'docs/PACKAGES_EN.md': ('fileName', 'size', 'published', 'sha256'),
}


class MetadataTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        for name in (CATALOG, PROOF, *DOCUMENTS):
            dst = self.root / name
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(ROOT / name, dst)

    @contextmanager
    def replaced(self, name, old, new):
        path = self.root / name
        text = path.read_text(encoding='utf-8')
        self.assertIn(old, text)
        path.write_text(text.replace(old, new), encoding='utf-8')
        try:
            yield
        finally:
            path.write_text(text, encoding='utf-8')

    def assert_outdated(self, name, value):
        message = f'^{re.escape(name)} metadata missing or outdated: {re.escape(value)}$'
        with self.assertRaisesRegex(ValueError, message):
            validate(self.root)

    def test_current_metadata_matches_verified_model(self):
        validate(self.root)

    def test_every_document_but_the_readme_names_both_engine_sources(self):
        catalog = json.loads((ROOT / CATALOG).read_text(encoding='utf-8'))
        proof = json.loads((ROOT / PROOF).read_text(encoding='utf-8'))[0]
        values = documented_values(catalog, proof)
        self.assertEqual(DOCUMENTS, tuple(values))
        for name in SOURCE_DOCUMENTS:
            with self.subTest(document=name):
                self.assertIn(catalog['katagoSourceCommit'], values[name])
                self.assertIn(FORK_COMMIT, values[name])

    def test_rejects_the_default_weight_installation_docs_had_before_r2a(self):
        # Current values come from the catalog, so this keeps checking after the default changes.
        catalog = json.loads((self.root / CATALOG).read_text(encoding='utf-8'))
        model = catalog['models'][catalog['defaultModelId']]
        current = {'fileName': model['fileName'], 'size': f"{model['sizeBytes']:,}",
                   'published': f"· {model['publishedAt']}", 'sha256': model['sha256']}
        for name, keys in WEIGHT_STATED.items():
            for key in keys:
                with self.subTest(document=name, value=key), \
                        self.replaced(name, current[key], WEIGHT_BEFORE_R2A[key]):
                    self.assert_outdated(name, current[key])

    def test_rejects_engine_sources_without_the_fork_commit(self):
        for name in SOURCE_DOCUMENTS:
            with self.subTest(document=name), self.replaced(name, FORK_COMMIT, FORK_COMMIT[:8]):
                self.assert_outdated(name, FORK_COMMIT)

    def test_documents_state_the_version_the_fork_engines_report(self):
        catalog = json.loads((ROOT / CATALOG).read_text(encoding='utf-8'))
        for asset_id in ('windows-nvidia', 'windows-nvidia-cuda13'):
            self.assertEqual(FORK_VERSION, catalog['assets'][asset_id]['katagoVersion'])
        self.assertNotEqual(FORK_VERSION, catalog['katagoVersion'])
        for name in SOURCE_DOCUMENTS:
            with self.subTest(document=name), self.replaced(name, f'`v{FORK_VERSION}`', '`v1.18.2`'):
                self.assert_outdated(name, f'`v{FORK_VERSION}`')
        with self.replaced('README.md', f'KataGo v{FORK_VERSION}', 'KataGo v1.18.2'):
            self.assert_outdated('README.md', f'KataGo v{FORK_VERSION}')

    def test_engine_counts_follow_the_catalog(self):
        with self.replaced('docs/RELEASE_CHECKLIST.md', '目录中的 15 个引擎归档', '目录中的 16 个引擎归档'):
            self.assert_outdated('docs/RELEASE_CHECKLIST.md', '目录中的 15 个引擎归档')
        # One engine fewer in the catalog makes every sentence that counts engines stale.
        path = self.root / CATALOG
        catalog = json.loads(path.read_text(encoding='utf-8'))
        del catalog['assets']['windows-rocm-gfx1151']
        path.write_text(json.dumps(catalog), encoding='utf-8')
        self.assert_outdated('README.md', '12개 자산')
        stale = documented_values(catalog, json.loads((self.root / PROOF).read_text(encoding='utf-8'))[0])
        self.assertIn('全部 14 个平台/后端', stale['docs/PACKAGES.md'])
        self.assertIn('12 from merged upstream commit', stale['docs/PACKAGES_EN.md'])
        self.assertIn('目录中的 14 个引擎归档', stale['docs/RELEASE_CHECKLIST.md'])

    def test_rejects_a_different_default_model_hash(self):
        p = self.root / 'src/main/resources/katago-assets.json'
        data = json.loads(p.read_text(encoding='utf-8'))
        data['models'][data['defaultModelId']]['sha256'] = '0' * 64
        p.write_text(json.dumps(data), encoding='utf-8')
        with self.assertRaisesRegex(ValueError, 'sha256 differs'):
            validate(self.root)

    def test_rejects_readme_version_drift(self):
        with self.replaced('README.md', 'KataGo v1.18.2', 'KataGo v1.18.1'), \
                self.assertRaisesRegex(ValueError, 'metadata missing or outdated'):
            validate(self.root)


class LocalizedReadmeLinksTests(unittest.TestCase):
    READMES = tuple(ROOT / f'README_{locale}.md' for locale in ('EN', 'JA', 'TH', 'ZH_CN', 'ZH_TW'))

    def test_repository_badges_and_contributors_use_the_fork(self):
        for path in self.READMES:
            with self.subTest(readme=path.name):
                text = path.read_text(encoding='utf-8')
                for kind in ('v/release', 'stars', 'downloads'):
                    self.assertIn(f'https://img.shields.io/github/{kind}/22nsuk/KG-next', text)
                    self.assertNotIn(f'https://img.shields.io/github/{kind}/wimi321/', text)
                self.assertIn('https://contrib.rocks/image?repo=22nsuk/KG-next', text)
                self.assertNotIn('https://contrib.rocks/image?repo=wimi321/', text)

    def test_chinese_navigation_reaches_the_chinese_document(self):
        for path in self.READMES:
            with self.subTest(readme=path.name):
                text = path.read_text(encoding='utf-8')
                self.assertNotIn('<a href="README.md">简体中文</a>', text)
                if path.name != 'README_ZH_CN.md':
                    self.assertIn('<a href="README_ZH_CN.md">简体中文</a>', text)
                self.assertTrue((path.parent / 'README_ZH_CN.md').is_file())

    def test_download_entries_identify_fork_and_upstream_separately(self):
        for path in self.READMES:
            with self.subTest(readme=path.name):
                text = path.read_text(encoding='utf-8')
                self.assertNotIn('pan.baidu.com', text)
                self.assertNotIn('https://goagent.top/download/', text)
                self.assertRegex(text, r'<a href="https://github\.com/22nsuk/KG-next/releases"><strong>[^<]*KG-next[^<]*</strong></a>')
                self.assertRegex(text, r'<a href="https://goagent\.top/"><strong>[^<]*LizzieYzy Next[^<]*</strong></a>')
                self.assertIn('alt="LizzieYzy Next (upstream)"', text)


class DocumentationLinksTests(unittest.TestCase):
    def test_package_and_support_links_use_the_fork(self):
        targets = {
            'docs/PACKAGES.md': 'releases',
            'docs/PACKAGES_EN.md': 'releases',
            'docs/TROUBLESHOOTING.md': 'issues',
            'docs/TROUBLESHOOTING_EN.md': 'issues',
        }
        for name, destination in targets.items():
            with self.subTest(document=name):
                text = (ROOT / name).read_text(encoding='utf-8')
                self.assertIn(f'https://github.com/22nsuk/KG-next/{destination}', text)
                self.assertNotIn(f'https://github.com/wimi321/lizzieyzy-next/{destination}', text)
                self.assertNotIn('https://goagent.top/download/', text)

    def test_issue_chooser_and_support_guide_link_to_the_fork(self):
        # R2t: the issue chooser's links, and the support guide its first link opens, sent a
        # KG-next reporter to the upstream project's guides, releases, issues and Discussions.
        # Every link is the fork's and names a file it has; KG-next has Discussions turned off.
        fork = 'https://github.com/22nsuk/KG-next/'
        links = {
            '.github/ISSUE_TEMPLATE/config.yml': r'^\s*url:\s*(\S+)\s*$',
            'SUPPORT.md': r'\]\((https?://[^)\s]+)\)',
        }
        for name, pattern in links.items():
            urls = re.findall(pattern, (ROOT / name).read_text(encoding='utf-8'), re.MULTILINE)
            self.assertTrue(urls, name)
            for url in urls:
                with self.subTest(document=name, url=url):
                    self.assertTrue(url.startswith(fork))
                    path = url[len(fork):]
                    self.assertFalse(path.startswith('discussions'))
                    if path.startswith('blob/main/'):
                        self.assertTrue((ROOT / path[len('blob/main/'):]).is_file())
                    template = re.fullmatch(r'issues/new\?template=(.+)', path)
                    if template:
                        self.assertTrue((ROOT / '.github/ISSUE_TEMPLATE' / template.group(1)).is_file())

    def test_markdown_checker_detects_and_accepts_chinese_readme_link(self):
        # Exercise the real checker without modifying repository documentation.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'scripts').mkdir()
            (root / 'docs').mkdir()
            checker = root / 'scripts/check_markdown_links.py'
            shutil.copy2(ROOT / 'scripts/check_markdown_links.py', checker)
            for source in ROOT.glob('*.md'):
                (root / source.name).write_text('', encoding='utf-8')
            (root / 'README_ZH_CN.md').write_text(
                '[fixture](missing-chinese-guide.md)\n', encoding='utf-8')

            def run_checker():
                return subprocess.run(
                    [sys.executable, str(checker)], cwd=root, capture_output=True,
                    text=True, encoding='utf-8', timeout=10)

            missing = run_checker()
            self.assertEqual(1, missing.returncode, missing.stdout + missing.stderr)
            self.assertIn('README_ZH_CN.md -> missing-chinese-guide.md', missing.stdout)
            (root / 'missing-chinese-guide.md').write_text('', encoding='utf-8')
            valid = run_checker()
            self.assertEqual(0, valid.returncode, valid.stdout + valid.stderr)


if __name__ == "__main__":
    unittest.main()
