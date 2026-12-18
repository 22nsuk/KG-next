# Release Notes Template

下面这份模板可以直接作为 GitHub Release 文案的基础版本。建议每次发版时只替换日期、版本号和资产名，不要临时重写结构。资产名格式是 `KG-next-<date>.<N>-<系统>-<架构>-<类型>[-<形态>].<扩展名>`，`<date>.<N>` 是 release tag 去掉 `next-` 的部分；完整列表由 `scripts/release_asset_topology.py expected-names` 给出。

下载表由 `scripts/release_asset_topology.py` 生成，不要手改。某个版本的表用 `notes-table --language <zh|en|ko> --release-tag <tag>` 输出；本模板中 `generated notes-table` 标记之间的表，在资产拓扑变化后用 `notes-template --write` 更新，CI 会检查它们与拓扑一致。

正文里的图片取自本仓库，地址固定在这次的 release tag（`next-<date>.<N>`）上，替换日期和编号时一起换掉。不要改成 `main` 或上游仓库的地址：那样旧版本说明里的图会跟着分支内容变化。

---

# 中文

**这是当前仍在维护的 `lizzieyzy` 维护版，也是一个面向普通用户的 `KataGo 围棋复盘 GUI`。这一版继续把最常用的链路做实：野狐抓谱重新能抓、Windows 免安装包更好选、KataGo 更容易开箱即用。现在下载安装后，直接输入“野狐昵称”就能继续抓最近公开棋谱、分析和复盘。**

![KG-next 下载选择图](https://raw.githubusercontent.com/22nsuk/KG-next/next-<date>.<N>/assets/package-guide-zh.svg)

## 下载前先看这几句

- RTX 20/30/40/50 NVIDIA 显卡统一下载 `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-portable.zip`，内置 CUDA 12.8 + cuDNN 9.8
- AMD、Intel 或较老 NVIDIA 显卡下载 `KG-next-<date>.<N>-windows-x64-opencl-portable.zip`
- 没有合适 GPU，或 CUDA/OpenCL 无法正常启动时，使用 `KG-next-<date>.<N>-windows-x64-cpu-portable.zip` CPU 兼容版
- RTX 40/50 默认推荐 CUDA；TensorRT 是 RTX 30 系及以下 NVIDIA 显卡的软件内可选方案
- 推荐完整包默认内置官方 B11 旗舰 Transformer：单次判断更强、复杂局面效果更好，但搜索可能比 B10 慢；追求速度可在一键设置中切换 B10
- 抓野狐棋谱时直接输入“野狐昵称”，程序会自动找到账号并抓最近公开棋谱
- 主推荐整合包已内置 KataGo，第一次启动会优先自动完成配置
- Windows 普通整合包也支持“智能优化”，测速后会自动保存更合适的线程设置
- Windows NVIDIA 整合包会在第一次需要时自动准备官方运行库

## 为什么这一版值得先看

| 你最关心的事 | 这个维护版给你的答案 |
| --- | --- |
| 下载以后能不能直接打开 | Windows 主推荐 `portable.zip`，macOS 主推荐 `.dmg`，Linux 提供整合包 |
| 野狐棋谱还能不能抓 | 已恢复这条链路，并继续维护 |
| 到底该输入什么 | 现在直接输入“野狐昵称”，程序自动找到账号 |
| 第一次打开会不会卡在设置上 | 会优先把分析环境准备好，普通 Windows 包还有智能优化，NVIDIA 包会自动准备运行库 |

## 先下载哪个

<!-- BEGIN generated notes-table zh: do not edit, see scripts/release_asset_topology.py -->

| 你的系统 | 直接下载这个 | 说明 |
| --- | --- | --- |
| Windows 64 位，RTX 20/30/40/50 NVIDIA | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-portable.zip` | 推荐 CUDA 12.8 包，免安装 |
| Windows 64 位，RTX 20/30/40/50 NVIDIA | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-installer.exe` | 推荐 CUDA 12.8 包，安装器 |
| Windows 64 位，NVIDIA | `KG-next-<date>.<N>-windows-x64-nvidia-cuda13-portable.zip` | 可选 CUDA 13.2 + cuDNN 9.24 包，免安装 |
| Windows 64 位，AMD / Intel / 较老 NVIDIA | `KG-next-<date>.<N>-windows-x64-opencl-portable.zip` | OpenCL 兼容版，免安装 |
| Windows 64 位，AMD / Intel / 较老 NVIDIA | `KG-next-<date>.<N>-windows-x64-opencl-installer.exe` | OpenCL 兼容版，安装器 |
| Windows 64 位，没有合适 GPU | `KG-next-<date>.<N>-windows-x64-cpu-portable.zip` | CPU 兼容版，GPU 版无法启动时也用它，免安装 |
| Windows 64 位，没有合适 GPU | `KG-next-<date>.<N>-windows-x64-cpu-installer.exe` | CPU 兼容版，安装器 |
| Windows 64 位，RTX 30 系及以下 TensorRT | `KG-next-<date>.<N>-windows-x64-nvidia-tensorrt-portable.7z.001` | 可选离线分卷 1/2。一般先用 NVIDIA 包，在 `KataGo 一键设置` 里按需安装；离线预装时下载全部分卷及其 README、manifest、SHA-256 文件，从 `.001` 解压 |
| Windows 64 位，RTX 30 系及以下 TensorRT | `KG-next-<date>.<N>-windows-x64-nvidia-tensorrt-portable.7z.002` | 可选离线分卷 2/2 |
| Windows 64 位 | `KG-next-<date>.<N>-windows-x64-without-engine-portable.zip` | 想自己决定分析引擎时再选，免安装 |
| Windows 64 位 | `KG-next-<date>.<N>-windows-x64-without-engine-installer.exe` | 想保留安装流程，但自己决定分析引擎 |
| Windows 64 位，支持 DirectX 12 的 GPU | `KG-next-<date>.<N>-windows-x64-experimental-directml-portable.zip` | DirectML 实验版，未在全部真实硬件上验证，免安装 |
| Windows 64 位，Intel CPU / 核显 / NPU | `KG-next-<date>.<N>-windows-x64-experimental-openvino-portable.zip` | OpenVINO 实验版，未在全部真实硬件上验证，免安装 |
| Windows 64 位，AMD RX 6000（RDNA2） | `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx103x-portable.zip` | ROCm 实验版，未在全部真实硬件上验证；先移到 `C:\KG` 这类短路径再解压 |
| Windows 64 位，AMD RX 7000（RDNA3） | `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx110x-portable.zip` | ROCm 实验版，未在全部真实硬件上验证；先移到 `C:\KG` 这类短路径再解压 |
| Windows 64 位，AMD Ryzen AI Max（RDNA3.5） | `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx1151-portable.zip` | ROCm 实验版，未在全部真实硬件上验证；先移到 `C:\KG` 这类短路径再解压 |
| Windows 64 位，AMD RX 9000（RDNA4） | `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx120x-portable.zip` | ROCm 实验版，未在全部真实硬件上验证；先移到 `C:\KG` 这类短路径再解压 |
| Windows 64 位，已有免安装版 | `KG-next-<date>.<N>-windows-x64-app-update.zip` | 日常升级小包，只替换程序 JAR 和启动配置；需要已有匹配的 JCEF 运行库，否则请用完整包 |
| macOS Apple Silicon | `KG-next-<date>.<N>-macos-arm64-metal.dmg` | M1 / M2 / M3 / M4 等机器 |
| Linux 64 位 | `KG-next-<date>.<N>-linux-x64-cpu.zip` | CPU 整合包 |
| Linux 64 位，NVIDIA | `KG-next-<date>.<N>-linux-x64-nvidia-cuda12.zip` | CUDA 12 整合包 |
| Linux 64 位，AMD / Intel GPU | `KG-next-<date>.<N>-linux-x64-opencl.zip` | OpenCL 整合包 |

<!-- END generated notes-table zh -->

## 这次你会直接感受到什么

- 原版已经失效的野狐抓谱链路，重新可用
- 现在直接输入野狐昵称，程序自动找到账号再抓最近公开棋谱
- Windows 主推荐现在放在 `-portable.zip`
- 普通 Windows 包也支持智能优化，一次测速后就会自动保存推荐线程数
- NVIDIA 显卡统一使用覆盖 RTX 20/30/40/50 的 CUDA 12.8 整合包，并把官方运行库打入发布包
- TensorRT 10.9 定位为 RTX 30 系及以下的可选方案；RTX 40/50 默认推荐 CUDA
- 默认权重升级到官方 B11 旗舰 Transformer；搜索速度可能比 B10 慢，但单次判断质量更高
- 第一次启动会优先准备好内置分析环境
- 发布页尽量只保留普通用户最容易选的主包

# English

**This is the actively maintained `LizzieYzy` fork and a practical `KataGo review GUI` for normal users. Fox game fetching works again, portable Windows downloads are easier to choose, and KataGo is easier to get running well. Download it, open it, enter a Fox nickname, and keep reviewing.**

## Download quick guide

<!-- BEGIN generated notes-table en: do not edit, see scripts/release_asset_topology.py -->

| Your system | Download | Notes |
| --- | --- | --- |
| Windows x64, RTX 20/30/40/50 NVIDIA GPU | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-portable.zip` | Recommended CUDA 12.8 package, no install |
| Windows x64, RTX 20/30/40/50 NVIDIA GPU | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-installer.exe` | Recommended CUDA 12.8 package, installer |
| Windows x64, NVIDIA GPU | `KG-next-<date>.<N>-windows-x64-nvidia-cuda13-portable.zip` | Optional CUDA 13.2 + cuDNN 9.24 package, no install |
| Windows x64, AMD / Intel / older NVIDIA GPU | `KG-next-<date>.<N>-windows-x64-opencl-portable.zip` | OpenCL compatibility build, no install |
| Windows x64, AMD / Intel / older NVIDIA GPU | `KG-next-<date>.<N>-windows-x64-opencl-installer.exe` | OpenCL compatibility build, installer |
| Windows x64, no suitable GPU | `KG-next-<date>.<N>-windows-x64-cpu-portable.zip` | CPU fallback, also when GPU builds cannot start, no install |
| Windows x64, no suitable GPU | `KG-next-<date>.<N>-windows-x64-cpu-installer.exe` | CPU fallback, installer |
| Windows x64, RTX 30 series and earlier TensorRT | `KG-next-<date>.<N>-windows-x64-nvidia-tensorrt-portable.7z.001` | Optional offline split, part 1/2. Most users start with the NVIDIA package and install TensorRT from KataGo Auto Setup; for an offline install, download every part with its README, manifest and SHA-256 file and extract from `.001` |
| Windows x64, RTX 30 series and earlier TensorRT | `KG-next-<date>.<N>-windows-x64-nvidia-tensorrt-portable.7z.002` | Optional offline split, part 2/2 |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-without-engine-portable.zip` | Configure your own engine, no install |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-without-engine-installer.exe` | Configure your own engine, installer |
| Windows x64, DirectX 12 GPU | `KG-next-<date>.<N>-windows-x64-experimental-directml-portable.zip` | DirectML experimental build, not verified on all real hardware, no install |
| Windows x64, Intel CPU / integrated GPU / NPU | `KG-next-<date>.<N>-windows-x64-experimental-openvino-portable.zip` | OpenVINO experimental build, not verified on all real hardware, no install |
| Windows x64, AMD RX 6000 (RDNA2) | `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx103x-portable.zip` | ROCm experimental build, not verified on all real hardware; move it to a short folder such as `C:\KG` before extracting |
| Windows x64, AMD RX 7000 (RDNA3) | `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx110x-portable.zip` | ROCm experimental build, not verified on all real hardware; move it to a short folder such as `C:\KG` before extracting |
| Windows x64, AMD Ryzen AI Max (RDNA3.5) | `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx1151-portable.zip` | ROCm experimental build, not verified on all real hardware; move it to a short folder such as `C:\KG` before extracting |
| Windows x64, AMD RX 9000 (RDNA4) | `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx120x-portable.zip` | ROCm experimental build, not verified on all real hardware; move it to a short folder such as `C:\KG` before extracting |
| Windows x64, existing portable install | `KG-next-<date>.<N>-windows-x64-app-update.zip` | Small routine update that replaces only the app JAR and launcher settings; it needs the matching JCEF runtime, otherwise use a full package |
| macOS Apple Silicon | `KG-next-<date>.<N>-macos-arm64-metal.dmg` | M1 / M2 / M3 / M4 Macs |
| Linux x64 | `KG-next-<date>.<N>-linux-x64-cpu.zip` | CPU bundle |
| Linux x64, NVIDIA GPU | `KG-next-<date>.<N>-linux-x64-nvidia-cuda12.zip` | CUDA 12 bundle |
| Linux x64, AMD / Intel GPU | `KG-next-<date>.<N>-linux-x64-opencl.zip` | OpenCL bundle |

<!-- END generated notes-table en -->

## Highlights

- Fox game fetching restored
- nickname-based workflow for normal users
- bundled KataGo packages try to auto-finish the first setup
- the regular Windows bundle also supports Smart Optimize for a better saved thread setting
- the Windows NVIDIA bundle can auto-prepare the official runtime on first use
- recommended full packages now bundle the stronger official B11 flagship Transformer; it can search more slowly than B10, which remains available on demand
- one CUDA 12.8 package now covers RTX 20/30/40/50; TensorRT is optional for RTX 30 series and earlier
- Windows release now recommends the portable bundle first
- the public release page stays focused on a smaller, clearer asset set

# 日本語

**このリリースは、現在も保守されている `lizzieyzy` の保守版であり、普通の利用者向けの `KataGo 復盤 GUI` でもあります。壊れていた野狐棋譜取得を復旧し、ダウンロード後すぐ使いやすい形に整えています。**

- Windows x64 は `portable.zip` を優先案内
- NVIDIA GPU 向けには CUDA 版の専用パッケージも提供
- 通常の Windows 同梱版でも Smart Optimize により推奨スレッド数を保存しやすくした
- 初回起動ではそのまま使えるように分析まわりの自動準備を優先
- NVIDIA 同梱版では必要時に公式ランタイムの自動準備も行う
- UI と文書はニックネーム入力を前提に案内

# 한국어

**이 릴리스는 지금도 유지보수 중인 `lizzieyzy` 유지보수판이자, 일반 사용자를 위한 `KataGo 복기 GUI` 입니다. 고장난 Fox 기보 가져오기를 복구하고 다운로드 후 바로 쓰기 쉬운 형태로 정리했습니다.**

- Windows x64 는 `portable.zip` 를 우선 안내
- NVIDIA 그래픽카드용 CUDA 전용 패키지도 함께 제공
- 일반 Windows 통합판도 Smart Optimize 로 더 알맞은 스레드 값을 저장하기 쉽게 했다
- 첫 실행에서는 바로 쓸 수 있도록 분석 환경 자동 준비를 우선 시도
- NVIDIA 통합판은 필요할 때 공식 런타임 자동 준비도 시도한다
- UI 와 문서는 닉네임 입력 기준으로 안내
