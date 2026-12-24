> KG-next fork: [한국어 기본 문서](README.md). Build/install status and engine-patch requirements are documented there; inherited platform claims are not new KG-next acceptance results.

Leela（0.11.0 を含む）、Leela Zero/leelaz、SAI、Pachi エンジンのサポートは終了しました。起動時の識別で接続を終了し、理由を表示して自動再起動を停止します。主エンジン、比較エンジン、事前読み込み、エンジン対局に同じ方針を適用します。保存済みの設定と SGF 解析は保持されるため、KataGo または他の対応エンジンを選択してください。Sayuri などの共通 GTP 経路は保持します。

<p align="center">
  <img src="assets/hero-japanese.svg" alt="KG-next" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/22nsuk/KG-next/releases"><img src="https://img.shields.io/github/v/release/22nsuk/KG-next?display_name=tag&label=Release&color=111111" alt="Release"></a>
  <a href="https://github.com/22nsuk/KG-next/stargazers"><img src="https://img.shields.io/github/stars/22nsuk/KG-next?style=flat&color=444444" alt="Stars"></a>
  <a href="https://github.com/22nsuk/KG-next/releases"><img src="https://img.shields.io/github/downloads/22nsuk/KG-next/total?label=Downloads&color=666666" alt="Downloads"></a>
  <a href="https://goagent.top/"><img src="https://img.shields.io/badge/Upstream-LizzieYzy%20Next-0b6b3a" alt="LizzieYzy Next (upstream)"></a>
  <img src="https://img.shields.io/badge/Platforms-Windows%20%7C%20macOS%20%7C%20Linux-888888" alt="Platforms">
</p>

<p align="center">
  <a href="README_ZH_CN.md">简体中文</a> · <a href="README_ZH_TW.md">繁體中文</a> · <a href="README_EN.md">English</a> · 日本語 · <a href="README_KO.md">한국어</a> · <a href="README_TH.md">ภาษาไทย</a>
</p>

<p align="center">
  <strong>KG-next は、KataGo で対局を振り返る利用者向けに保守されている lizzieyzy ブランチです。</strong><br/>
  野狐のニックネームによる棋譜取得、全局の高速解析、新しい勝率グラフと下部概要を備え、Windows、macOS、Linux 向けに配布しています。
</p>

<p align="center">
  <a href="https://goagent.top/"><strong>上流プロジェクト: LizzieYzy Next</strong></a>
  ·
  <a href="https://github.com/22nsuk/KG-next/releases"><strong>KG-next リリース</strong></a>
  ·
  <a href="docs/INSTALL_JA.md"><strong>インストールガイド</strong></a>
  ·
  <a href="docs/TROUBLESHOOTING_EN.md"><strong>トラブル対応</strong></a>
</p>

> [!NOTE]
> KG-next は [KG-next リリース](https://github.com/22nsuk/KG-next/releases) からダウンロードしてください。選んだリリースに掲載されたファイルが配布対象です。上流サイトとその配布物は LizzieYzy Next 用であり、KG-next 用ではありません。

> [!TIP]
> [バグ報告](https://github.com/22nsuk/KG-next/issues/new?template=bug_report.yml) · [インストール報告](https://github.com/22nsuk/KG-next/issues/new?template=installation_report.yml) · [機能要望](https://github.com/22nsuk/KG-next/issues/new?template=feature_request.yml)
>
> バグ報告、インストール結果、機能要望はこれらの Issue フォームからお寄せください。使い方については、まず [サポートガイド](SUPPORT.md) をご覧ください。

## 起動したあとすぐできること

| やりたいこと | いまのプロジェクトでどうできるか |
| --- | --- |
| 最近の公開野狐棋譜を取りたい | 野狐のニックネームを入力するとアプリが自動で対応アカウントを探します |
| 全局の流れを早く見たい | 一手ずつ手動で進めなくても、全局を素早く見る解析を使えます |
| 問題手を早く見たい | 新しい主勝率グラフと下部のヒート概要で大きな損失を見つけやすくなっています |
| 設定をあまり触りたくない | 推奨パッケージに KataGo、既定の重み、初回自動設定が入っています |
| インストールしたくない | Windows では `portable.zip` を優先して選べます |
| 棋盤同期も使いたい | Windows 向けの主な配布物にネイティブ版 `readboard.exe` が同梱されています |
| 高速曲線の補完で主エンジンを占有したくない | `KataGo 自動セットアップ -> ウェイト管理` から 38 MB の公式軽量モデルを必要に応じてダウンロードできます。棋譜曲線の欠落を補う間だけ起動し、通常分析の前に GPU を解放します |
| 本機の計算能力が足りない | `設定 -> リモートコンピューティング` で自分の KataGo サーバーの KaTrain 互換 `ws`/`wss` リンクを貼り付けるか、その QR コードを読み込みます |

同じ画面からいつでもローカルエンジンへ戻せます。

Linux x86_64 の NVIDIA GPU サーバーがあり、まだ `WSS` リンクがない場合は、[KataGo リモート計算ワンクリックセットアップ](https://github.com/wimi321/katago-remote-one-click)を利用できます。サーバーでコマンドを 1 つ実行すると暗号化リンクと QR コードが生成され、`リモートコンピューティング -> 自前コンピューティング` で貼り付けまたは読み込めます。公開受信ポートを開く必要はありません。

## まずどれをダウンロードするか

<p align="center">
  <img src="assets/package-guide.svg" alt="KG-next package guide" width="100%" />
</p>

| あなたの環境 | Releases でこのキーワードを含むファイルを探す |
| --- | --- |
| Windows、RTX 20/30/40/50 NVIDIA GPU、推奨、非インストール | `*windows-x64-nvidia-cuda12-portable.zip` |
| Windows、RTX 20/30/40/50 NVIDIA GPU、インストーラあり | `*windows-x64-nvidia-cuda12-installer.exe` |
| Windows、AMD / Intel / 旧世代 NVIDIA GPU、非インストール | `*windows-x64-opencl-portable.zip` |
| Windows、AMD / Intel / 旧世代 NVIDIA GPU、インストーラあり | `*windows-x64-opencl-installer.exe` |
| Windows、適切な GPU がない、または GPU 版を起動できない、CPU フォールバック | `*windows-x64-cpu-portable.zip` |
| Windows、CPU フォールバック、インストーラあり | `*windows-x64-cpu-installer.exe` |
| Windows、RTX 30 シリーズ以前、TensorRT を任意導入 | NVIDIA パッケージから開始し、`KataGo 自動セットアップ` で TensorRT をインストール |
| Windows、Intel GPU/NPU、OpenVINO テスト | `*windows-x64-experimental-openvino-portable.zip` |
| Windows、対応 AMD GPU、ROCm テスト | 対応する `*windows-x64-experimental-rocm-*-portable.zip` を選択 |
| Windows、自分のエンジンを使う、非インストール | `*windows-x64-without-engine-portable.zip` |
| Windows、自分のエンジンを使う、インストーラあり | `*windows-x64-without-engine-installer.exe` |
| macOS Apple Silicon | `*macos-arm64-metal.dmg` |
| Linux | `*linux-x64-cpu.zip` |

CPU、OpenCL、CUDA、TensorRT、Metal の各バックエンド向けフルパッケージと Linux パッケージは KataGo `v1.18.2` を使用します。ただし Windows NVIDIA（CUDA 12.8・CUDA 13.2）版は [22nsuk/KataGo](https://github.com/22nsuk/KataGo) でビルドした KataGo `v1.19.0` を使用します。Linux NVIDIA 版は実行環境との互換性のため CUDA 12.1 を維持しています。

既定モデルは `kata1-tf3-b11c768-s12652M-d6659M.bin.gz` です。エンジンとモデルは `src/main/resources/katago-assets.json` を参照してください。このモデルの GPU 性能比較は今回実施していません。

NVIDIA と TensorRT:

- `KataGo 自動設定` は NVIDIA GPU と Compute Capability を検出し、TensorRT が適しているかを案内します。検出に失敗しても手動で続行できます。
- RTX 40/50 は既定で CUDA を使用します。TensorRT は RTX 30 シリーズ以前で選べます。
- NVIDIA ドライバ `570.65` 以降はそのまま読み込みます。`528.33–570.64` は初回起動時に軽量推論テストを 1 回実行し、それより古いドライバでは修復状態を表示します。
- GTX 10 シリーズ以前は OpenCL を使用してください。OpenCL が不安定な場合は `*windows-x64-cpu-portable.zip` に切り替えます。

## 3 ステップで開始

1. [KG-next リリース](https://github.com/22nsuk/KG-next/releases) から環境に合うものを選びます。
2. `野狐棋譜` を開いて野狐のニックネームを入力します。
3. 棋譜を取得し、全局を素早く解析して、グラフと概要から重要な手へ移動します。

<p align="center">
  <a href="assets/fox-id-demo.gif">
    <img src="assets/fox-id-demo-cover.png" alt="KG-next Fox nickname demo" width="100%" />
  </a>
</p>

<p align="center">
  GitHub 上で GIF の再生が遅い場合は、上の画像をクリックすると全体を開けます。
</p>

## 機能と設定を検索する

上部バーの検索ボタンをクリックするか、`Ctrl+K`（macOS では `Command+K`）を押します。対応しているどの言語の機能名でもオフラインで検索できます。入力が空のときは下矢印キーを押すか **機能一覧** を選ぶと、全項目をカテゴリ別に表示します。矢印キーで結果を選択します。IME の候補を確定したあと、別の操作としてもう一度 `Enter` を押すと実行されます。メニューやダイアログの結果は既存の入口を開き、設定の結果は対象を表示してフォーカスするだけで、値を自動変更しません。現在使えない結果にも理由が表示され、`Esc` で検索を閉じると元のフォーカスに戻ります。

## 画面プレビュー

<p align="center">
  <img src="assets/interface-overview-2026-04.png" alt="KG-next 画面プレビュー" width="100%" />
</p>

主勝率グラフと下部のクイック概要には、次の情報が表示されます。

<p align="center">
  <img src="assets/winrate-quick-overview-2026-04.png" alt="KG-next winrate graph and quick overview" width="46%" />
</p>

- 青線 / 紫線: 双方の勝率の流れ
- 緑線: 目差の変化
- 下部のヒート帯: 全局の中で大きな問題が集まっている場所
- 縦のガイド線: 現在の手やホバー中の手の位置

## 元の lizzieyzy との違い

| 比較項目 | 元の `lizzieyzy` | `KG-next` |
| --- | --- | --- |
| 現在の状態 | 多くの人が覚えている元プロジェクトだが、実用面の継続保守は弱い | 使用感と配布体験を継続保守する現行ブランチ |
| 野狐棋譜取得 | 古い取得フローは壊れた場面が多い | よく使う取得フローを復旧し、ニックネーム入力にも対応 |
| 入力方法 | 数字のアカウント番号を先に知っている前提が強い | 野狐のニックネームを入れるとアプリが自動で対応付け |
| KataGo 利用の敷居 | 自分で環境や不足リソースを補う場面が多い | 推奨パッケージに KataGo と既定の重みを同梱 |
| Windows での選びやすさ | 利用者が自分で判断する余地が大きい | `portable.zip` を先に勧める構成でわかりやすい |
| 同期ツール | 利用者が自分で組み合わせる場面が多い | Windows 向けの主な配布物にネイティブ版 `readboard.exe` を同梱 |

## macOS の初回起動

Mac に合うパッケージを選び、DMG を開いて `KG-next` を「アプリケーション」へドラッグします。インストールディスクを取り出したあと、Finder の「アプリケーション」から起動してください。KG-next の release は Apple Developer ID による署名と公証を行っていないため、初回起動時に macOS にブロックされることがあります。開き方は [インストールガイド](https://github.com/22nsuk/KG-next/blob/main/docs/INSTALL_JA.md) を参照してください。

## ドキュメントと参加

- [サポートガイド](SUPPORT.md)
- [インストールガイド](docs/INSTALL_JA.md)
- [配布パッケージ一覧 (English)](docs/PACKAGES_EN.md)
- [トラブル対応 (English)](docs/TROUBLESHOOTING_EN.md)
- [検証済みプラットフォーム (English)](docs/TESTED_PLATFORMS.md)
- [GitHub Releases](https://github.com/22nsuk/KG-next/releases)
- [GitHub Issues](https://github.com/22nsuk/KG-next/issues)
- [Roadmap](ROADMAP.md)
- [Contributing](CONTRIBUTING.md)
- [Changelog](CHANGELOG.md)

## Credits

- Original project: [yzyray/lizzieyzy](https://github.com/yzyray/lizzieyzy)
- KataGo: [lightvector/KataGo](https://github.com/lightvector/KataGo)
- 棋盤同期ツール: [qiyi71w/readboard](https://github.com/qiyi71w/readboard)

readboard の継続的な保守と改善に取り組む [qiyi71w](https://github.com/qiyi71w) に感謝します。

すべてのコントリビューターに感謝します:

<p align="left">
  <a href="https://github.com/22nsuk/KG-next/graphs/contributors">
    <img src="https://contrib.rocks/image?repo=22nsuk/KG-next" alt="KG-next のコントリビューター" />
  </a>
</p>

野狐棋譜取得の参考:

- [yzyray/FoxRequest](https://github.com/yzyray/FoxRequest)
- [FuckUbuntu/Lizzieyzy-Helper](https://github.com/FuckUbuntu/Lizzieyzy-Helper)

## 翻訳について

README の翻訳 PR を歓迎します。Translations are welcome; please submit a Pull Request.
