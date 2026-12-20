#!/usr/bin/env python3
"""Check KG-next's engine/model documentation and verified default model against the catalog."""
import json
from pathlib import Path
from katago_asset_catalog import asset_source_identity, load_catalog

CATALOG = 'src/main/resources/katago-assets.json'
PROOF = 'docs/KG_MODEL_VERIFICATION.json'
DOCUMENTS = ('README.md', 'docs/INSTALL.md', 'docs/INSTALL_EN.md', 'docs/PACKAGES.md',
             'docs/PACKAGES_EN.md', 'docs/RELEASE_CHECKLIST.md')


def engine_sources(catalog: dict) -> dict[str, list[str]]:
    """Engine asset ids by the KataGo commit they are built from."""
    sources: dict[str, list[str]] = {}
    for asset_id in catalog['assets']:
        sources.setdefault(asset_source_identity(catalog, asset_id)['sourceCommit'], []).append(asset_id)
    return sources


def documented_values(catalog: dict, proof: dict) -> dict[str, tuple[str, ...]]:
    """The catalog values each document states, written the way that document writes them."""
    model = catalog['models'][catalog['defaultModelId']]
    base = catalog['katagoSourceCommit']
    sources = engine_sources(catalog)
    forks = tuple(commit for commit in sources if commit != base)
    # A fork release reports its own KataGo version, which each document states with its commit.
    fork_versions = tuple(dict.fromkeys(asset_source_identity(catalog, asset_id)['katagoVersion']
                                        for commit in forks for asset_id in sources[commit]))
    total, from_base = len(catalog['assets']), len(sources.get(base, ()))
    engines = (f"`v{catalog['katagoVersion']}`", base, *forks,
               *(f"`v{version}`" for version in fork_versions))
    weight = (model['fileName'], f"· {model['publishedAt']}", f"{model['sizeBytes']:,}")
    release_tags = tuple(dict.fromkeys(asset_source_identity(catalog, asset_id)['releaseTag']
                                       for asset_id in catalog['assets']))
    # The counts are matched in each document's own phrasing, so a catalog change that moves
    # engines between sources fails here until the sentence is rewritten.
    return {
        'README.md': (f"KataGo v{catalog['katagoVersion']}", base, f"{from_base}개 자산",
                      *(f"KataGo v{version}" for version in fork_versions),
                      model['fileName'], str(model['sizeBytes']), model['sha256'],
                      str(proof['rawSizeBytes']), proof['rawSha256']),
        'docs/INSTALL.md': engines + weight,
        'docs/INSTALL_EN.md': engines + weight,
        'docs/PACKAGES.md': engines + weight + (
            model['sha256'], f"全部 {total} 个平台/后端",
            f"其中 {from_base} 个使用官方已合并提交"),
        'docs/PACKAGES_EN.md': engines + weight + (
            model['sha256'], f"All {total} platform/backend targets",
            f"{from_base} from merged upstream commit"),
        'docs/RELEASE_CHECKLIST.md': engines + release_tags + (
            model['fileName'], model['sha256'], f"{model['sizeBytes']:,}",
            f"`{model['architecture']}`", f"`{model['minimumKataGoVersion']}`",
            f"目录中的 {total} 个引擎归档", f"{from_base} 个来自官方已合并提交"),
    }


def validate(root: Path) -> None:
    catalog = load_catalog(root / CATALOG)
    model = catalog['models'][catalog['defaultModelId']]
    proof = json.loads((root / PROOF).read_text(encoding='utf-8'))[0]
    for key in ('fileName', 'sizeBytes', 'sha256'):
        if model[key] != proof[key]:
            raise ValueError(f'Default model {key} differs from verified bytes')
    if model['downloadUrl'] != proof['url']:
        raise ValueError('Default model URL differs from verified download')
    for name, values in documented_values(catalog, proof).items():
        text = (root / name).read_text(encoding='utf-8')
        for value in values:
            if value not in text:
                raise ValueError(f'{name} metadata missing or outdated: {value}')
    if not (root / 'README.md').read_text(encoding='utf-8').startswith('# KG-next\n'):
        raise ValueError('Main README must identify KG-next')
    for path in root.glob('README*.md'):
        content = path.read_text(encoding='utf-8')
        if 'v1.18.1' in content or 'b11c768h12nbt3tflrs-fson-silu.bin.gz' in content:
            raise ValueError(f'Stale current engine/model documentation: {path.name}')


if __name__ == '__main__':
    validate(Path(__file__).resolve().parents[1])
    print('KG-next engine/model documentation metadata: PASS')
