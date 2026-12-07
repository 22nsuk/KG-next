# インストールガイド

このガイドは、`KG-next` をできるだけ早く使い始めたい人向けです。

## 先に結論

このガイドは、現在も保守されている `KG-next` 向けです。多くの人が探している `lizzieyzy の保守版 / 代替版` にあたります。

1. `KataGo 復盤ソフト` の Windows 非インストール版を探しているなら、まず `windows-x64-opencl-portable.zip` を選べば大丈夫です。
2. `まだ使える lizzieyzy の保守版` を探しているなら、このプロジェクトを優先して見れば大丈夫です。
3. `野狐のニックネーム` を入力して棋譜取得し、そのまま復盤する流れに対応しています。
4. 推奨の統合パッケージには KataGo と既定の重みが含まれています。

## まず覚えること

1. Windows 利用者の多くは `windows-x64-opencl-portable.zip` を選べば大丈夫です。
2. NVIDIA GPU を使っていて、より速い解析を求めるなら `windows-x64-nvidia-cuda12-portable.zip` を選べます。
3. エンジン同梱パッケージ（`cpu`、`opencl`、`nvidia-cuda12` など）は KataGo と既定の重みを含みます。
4. 野狐棋譜を取得するときは、いまは **野狐のニックネーム** を入力します。

## ダウンロードするもの

| 環境 | 推奨パッケージ |
| --- | --- |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-opencl-portable.zip` |
| Windows x64、OpenCL 版、インストーラあり | `KG-next-<date>.<N>-windows-x64-opencl-installer.exe` |
| Windows x64、CPU フォールバック | `KG-next-<date>.<N>-windows-x64-cpu-portable.zip` |
| Windows x64、CPU フォールバック、インストーラあり | `KG-next-<date>.<N>-windows-x64-cpu-installer.exe` |
| Windows x64、NVIDIA GPU、高速解析向け | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-portable.zip` |
| Windows x64、NVIDIA GPU、インストーラあり | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-installer.exe` |
| Windows x64、自分でエンジン設定 | `KG-next-<date>.<N>-windows-x64-without-engine-portable.zip` |
| Windows x64、自分でエンジン設定、インストーラあり | `KG-next-<date>.<N>-windows-x64-without-engine-installer.exe` |
| macOS Apple Silicon | `KG-next-<date>.<N>-macos-arm64-metal.dmg` |
| Linux x64 | `KG-next-<date>.<N>-linux-x64-cpu.zip` |

## Windows

1. まずは `windows-x64-opencl-portable.zip` をダウンロードします。
2. 展開して `KG-next OpenCL.exe` を起動します。
3. インストーラの流れが必要なら `windows-x64-opencl-installer.exe` を選べます。

通常の Windows パッケージでも `KataGo Auto Setup` から `Smart Optimize` を一度実行すると、より合いやすいスレッド数を自動で保存できます。

NVIDIA GPU があり、速度を優先したい場合:

1. `windows-x64-nvidia-cuda12-portable.zip` を選びます。
2. 展開して `KG-next NVIDIA.exe` を起動します。
3. 初回起動時に、必要な公式 NVIDIA ランタイムがユーザーフォルダに自動で準備されます。
4. インストーラが必要なら `windows-x64-nvidia-cuda12-installer.exe` を選べます。

OpenCL の相性が悪い場合は、`windows-x64-cpu-portable.zip` に切り替えてください。
インストーラが必要なら `windows-x64-cpu-installer.exe` も使えます。

NVIDIA GPU かどうかわからない場合は、通常の `windows-x64-opencl-portable.zip` を選んでください。

自分のエンジンを使いたい場合:

1. `windows-x64-without-engine-portable.zip` または `windows-x64-without-engine-installer.exe` を選びます。
2. portable 版なら展開して `KG-next.exe` を起動し、インストーラ版ならそのままセットアップします。
3. 起動後に自分のエンジンを設定します。

## macOS

1. Apple Silicon の Mac であることを確認します。Intel Mac 向けのパッケージは提供していません。
2. `.dmg` を開きます。
3. `KG-next.app` を `Applications` にドラッグします。
4. 初回にブロックされた場合は、`システム設定 -> プライバシーとセキュリティ` から `このまま開く` を選びます。

## Linux

```bash
chmod +x start-linux64.sh
./start-linux64.sh
```

## 初回起動で自動で行うこと

- 内蔵 KataGo の検出
- 既定の重みの確認
- 利用可能な既定設定の作成

## 野狐棋譜の取得

1. アプリを起動します。
2. **野狐棋譜（ニックネームで取得）** を開きます。
3. 野狐のニックネームを入力します。
4. アプリが対応するアカウントを見つけて、最近の公開棋譜を取得します。

ニックネームが違う場合や公開棋譜がない場合は、結果が空になることがあります。
