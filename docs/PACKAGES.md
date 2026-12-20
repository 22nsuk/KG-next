# 发布包说明

> **KG-next：** 请从 [KG-next Releases](https://github.com/22nsuk/KG-next/releases) 查看实际发布的文件；
> 尚无对应包时，请按[韩文主 README](../README.md)从源码构建。下文继承的上游包说明不代表 KG-next 已发布这些包或完成相同的平台验收。

这份文档回答三件事：

1. 当前维护版到底公开推荐哪些包
2. 每个包里内置了什么
3. 普通用户应该怎么选

## 先直接看结论

这份文档讲的是当前维护版 `LizzieYzy Next` 的公开发布格式，不是旧 `lizzieyzy` 的历史发布布局。

- 每次发布公开 25 个文件：主推 12 个首次下载稳定资产，另有 1 个 Windows NVIDIA CUDA 13.2 可选便携包、2 个 TensorRT 可选离线分卷（附带 README、manifest、SHA-256 共 3 个文件）、6 个 Windows 实验便携包和 1 个 Windows 免安装小更新包
- Windows 默认优先推荐 `portable.zip`
- RTX 20/30/40/50 NVIDIA 用户优先下载 `windows-x64-nvidia-cuda12-portable.zip`
- AMD、Intel 或较老 NVIDIA 显卡用户下载 `windows-x64-opencl-portable.zip`
- 没有合适 GPU，或 GPU 版本无法正常启动时，使用 `windows-x64-cpu-portable.zip` CPU 兼容版
- 已有 Windows 免安装版且 JCEF 运行时与新版一致时，可用 `windows-x64-app-update.zip` 只更新主程序和启动器配置；从 JCEF 127 升到 152 必须改用完整包
- OpenCL 表现不好时改用 `windows-x64-cpu-portable.zip`
- RTX 20/30/40/50 NVIDIA 显卡统一使用 CUDA 12.8 的 `windows-x64-nvidia-cuda12-portable.zip`
- RTX 40/50 默认推荐 CUDA；TensorRT 是 RTX 30 系及以下 NVIDIA 显卡的可选方案，可在软件内按需安装
- NVIDIA 驱动 `570.65` 及以上直接加载；`528.33–570.64` 首次执行轻量真实推理探测；更旧驱动显示明确修复状态
- `KataGo 一键设置` 会检测本机 NVIDIA GPU / Compute Capability，并在安装 TensorRT 前显示推荐、可尝试、不推荐或未知状态
- TensorRT 一键安装成功后会自动清理完整下载包缓存；首次运行产生的 CUDA/TensorRT 缓存会尽量写入软件自己的 `runtime/`，减少 C 盘额外占用
- CUDA / TensorRT 吞吐与功耗对比必须固定模型、配置和缓存，并使用 [RTX 50 性能验收流程](RTX50_PERFORMANCE.md) 记录真实进程、功耗、显存和 KataGo 原始指标
- Release 可附带 TensorRT 可选预装分卷包，但它不是默认推荐下载；必须下载全部 `.7z.00N` 并用 7-Zip 从 `.001` 解压
- KG-next 发布包从 [GitHub Releases](https://github.com/22nsuk/KG-next/releases) 下载

如果你只想先看图再决定，先看这里：

<p align="center">
  <img src="../assets/package-guide-zh.svg" alt="LizzieYzy Next 下载选择图" width="100%" />
</p>

## 第一次下载就照这个选

普通用户从 [GitHub Releases](https://github.com/22nsuk/KG-next/releases) 下载。

| 包类型 | 典型文件名 | 适合谁 |
| --- | --- | --- |
| Windows 64 位 NVIDIA CUDA 免安装包 | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-portable.zip` | RTX 20/30/40/50 NVIDIA 显卡，推荐，解压即用 |
| Windows 64 位 NVIDIA CUDA 安装器 | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-installer.exe` | RTX 20/30/40/50 NVIDIA 显卡，想保留安装流程 |
| Windows 64 位 NVIDIA CUDA 13 可选免安装包 | `KG-next-<date>.<N>-windows-x64-nvidia-cuda13-portable.zip` | 驱动支持 CUDA 13.2 的 NVIDIA 显卡，可选；不确定时选上面的 CUDA 12.8 包 |
| Windows 64 位 OpenCL 免安装包 | `KG-next-<date>.<N>-windows-x64-opencl-portable.zip` | AMD、Intel 或较老 NVIDIA 显卡，解压后直接运行 |
| Windows 64 位 OpenCL 安装器 | `KG-next-<date>.<N>-windows-x64-opencl-installer.exe` | 想保留安装流程的 OpenCL 用户 |
| Windows 64 位 CPU 兜底免安装包 | `KG-next-<date>.<N>-windows-x64-cpu-portable.zip` | 没有合适 GPU 或 GPU 版本无法启动时使用 |
| Windows 64 位 CPU 兜底安装器 | `KG-next-<date>.<N>-windows-x64-cpu-installer.exe` | 想安装的 CPU 兜底用户 |
| Windows 免安装小更新包 | `KG-next-<date>.<N>-windows-x64-app-update.zip` | 已有兼容 JCEF 运行时的免安装目录，只更新主程序的用户 |
| Windows 64 位 TensorRT 可选分卷包 | `KG-next-<date>.<N>-windows-x64-nvidia-tensorrt-portable.7z.001` 等全部分卷 | 熟悉 7-Zip、想离线使用 TensorRT 的 RTX 30 系及以下用户 |
| Windows 64 位无引擎便携包 | `KG-next-<date>.<N>-windows-x64-without-engine-portable.zip` | 想自己配置分析引擎 |
| Windows 64 位无引擎安装器 | `KG-next-<date>.<N>-windows-x64-without-engine-installer.exe` | 想保留安装流程，但自己配置分析引擎 |
| macOS Apple Silicon 整合包 | `KG-next-<date>.<N>-macos-arm64-metal.dmg` | M 系列 Mac |
| Linux 64 位整合包 | `KG-next-<date>.<N>-linux-x64-cpu.zip` | Linux 桌面用户 |
| Linux 64 位 OpenCL 包 | `KG-next-<date>.<N>-linux-x64-opencl.zip` | Linux + AMD/Intel GPU 用户 |
| Linux 64 位 NVIDIA CUDA 包 | `KG-next-<date>.<N>-linux-x64-nvidia-cuda12.zip` | Linux + NVIDIA GPU 用户 |

说明：

- 新文件名的前缀为 `KG-next-<date>.<N>-`，其中 `<date>.<N>` 是去掉 `next-` 的标签版本号，`<N>` 是当天的发布编号。例如，若发布标签为 `next-2026-12-08.1`，文件名以 `KG-next-2026-12-08.1-` 开头。`next-2026-12-07.2` 及更早的版本保留 `<date>-windows64.…` 等旧文件名。
- 上表中 CUDA 13 可选包、免安装小更新包和 TensorRT 分卷之外的 12 个是首次下载稳定资产，构成 release 主列表；`windows-x64-app-update.zip` 是已有免安装用户的日常小更新资产，不是首次下载包。
- `windows-x64-nvidia-cuda13-portable.zip` 自带 CUDA 13.2 + cuDNN 9.24 运行库，只有免安装包，需要支持 CUDA 13.2 的 NVIDIA 驱动；普通 NVIDIA 用户仍以 CUDA 12.8 包为主。
- TensorRT 分卷包是可选资产，不计入普通用户主推荐路径；只下载 `.7z.001` 没用，必须下载全部 `.7z.00N`。
- Windows 64 位现在优先推荐免安装包，安装器作为可选路径保留。
- Windows 免安装包会在解压目录内启用便携模式，配置、日志、保存棋谱、下载权重和软件内安装的 TensorRT 文件都随这个文件夹保存，主要位于 `user-data/`。
- 已有 KG-next Windows 免安装版且 JCEF 运行时版本一致时，关闭软件后可把 `KG-next-<date>.<N>-windows-x64-app-update.zip` 解压到旧目录覆盖；它更新 `app/lizzie-yzy2.5.3-shaded.jar` 和 `app/KG-next*.cfg`，不会覆盖权重、引擎、运行环境、JCEF、readboard、TensorRT 或 `user-data/`。从 JCEF 127 旧包转到 152 时应使用完整包；只替换 JAR 会让内嵌网页无法打开。
- KG-next 不发布旧版应用内更新器的 `lizzieyzy-next-update-manifest.json`，也不在 `app-update` zip 中保留 `lizzieyzy-next-core.jar` 别名。KG-next 的更新入口只打开本项目的 Release 页面；上游旧客户端读取的是上游发布地址，不能把上游 core zip 当作 KG-next 更新发布。core zip 内的 `lizzieyzy-next-core-update-manifest.json` 仍记录本次构建的版本、文件大小和 SHA-256，供手动覆盖包校验使用。
- 远程算力不属于发布包资产：`设置 -> 远程算力中心` 只保存非敏感连接配置。KaTrain/SWHub 自建远程服务或任何云端模型都不会打进安装包。
- 旧 tag 里如果还看到兼容 zip 或历史包，那属于历史发布格式。

### Windows 实验便携包

这些包不计入 12 个稳定首选资产，只用于匹配硬件的公开验证：

| 包 | 目标硬件 |
| --- | --- |
| `KG-next-<date>.<N>-windows-x64-experimental-directml-portable.zip` | Windows 10/11、支持 DirectX 12 的 GPU |
| `KG-next-<date>.<N>-windows-x64-experimental-openvino-portable.zip` | Intel CPU、核显或受支持的 Intel NPU |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx103x-portable.zip` | AMD RDNA2 |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx110x-portable.zip` | AMD RDNA3 桌面显卡 |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx1151-portable.zip` | AMD RDNA3.5 |
| `KG-next-<date>.<N>-windows-x64-experimental-rocm-gfx120x-portable.zip` | AMD RDNA4 |

实验包内同样包含项目自编译 KataGo v1.18.2、B11 默认权重、Java 和应用组件；界面会清楚标明实验状态。打包和 CI 只证明资产完整与启动链路成立，真实性能和兼容性仍需对应硬件用户反馈。

ROCm 实验包内部路径较长：请先把 zip 移到 `C:\KG` 这类短目录再解压。直接在“下载”文件夹里“全部解压缩”可能超过 Windows 260 个字符的路径上限，导致解压失败。

## 每个包里内置了什么

| 包 | 是否自带运行环境 | 是否打开后就能分析 | 打开方式 |
| --- | --- | --- | --- |
| `windows-x64-opencl-portable.zip` | 是 | 是 | 解压后运行 `KG-next OpenCL.exe` |
| `windows-x64-opencl-installer.exe` | 是 | 是 | 安装后从开始菜单或桌面打开 |
| `windows-x64-cpu-portable.zip` | 是 | 是 | 解压后运行 `KG-next.exe` |
| `windows-x64-cpu-installer.exe` | 是 | 是 | 安装后从开始菜单或桌面打开 |
| `windows-x64-nvidia-cuda12-portable.zip` | 是 | 是 | 解压后运行 `KG-next NVIDIA.exe` |
| `windows-x64-nvidia-cuda12-installer.exe` | 是 | 是 | 安装后从开始菜单或桌面打开 |
| `windows-x64-nvidia-cuda13-portable.zip` | 是 | 是 | 解压后运行 `KG-next NVIDIA CUDA13.exe` |
| `windows-x64-app-update.zip` | 否 | 依赖兼容的旧免安装目录 | JCEF 运行时版本一致时覆盖主程序和启动器配置 |
| `windows-x64-without-engine-portable.zip` | 是 | 否 | 解压后运行 `KG-next.exe` |
| `windows-x64-without-engine-installer.exe` | 是 | 否 | 安装后从开始菜单或桌面打开 |
| `macos-arm64-metal.dmg` | App 自带 | 是 | 按安装画面拖到 Applications，弹出 DMG 后启动 |
| `linux-x64-cpu.zip` | 是 | 是 | 运行 `start-linux64.sh` |
| `linux-x64-opencl.zip` | 是 | 是 | 运行 `start-linux64.sh` |
| `linux-x64-nvidia-cuda12.zip` | 是 | 是 | 运行 `start-linux64.sh` |

## 给普通用户的选择建议

如果你只想尽快开始：

- Windows + RTX 20/30/40/50 NVIDIA 显卡：统一选 `windows-x64-nvidia-cuda12-portable.zip`
- Windows + AMD、Intel 或较老 NVIDIA 显卡：选 `windows-x64-opencl-portable.zip`
- Windows 没有合适 GPU，或 CUDA/OpenCL 无法正常启动：选 `windows-x64-cpu-portable.zip`
- macOS：选 `macos-arm64-metal.dmg`（只支持 Apple Silicon）
- Linux：选 `linux-x64-cpu.zip`

如果你已经熟悉引擎配置：

- Windows：想免安装就选 `windows-x64-without-engine-portable.zip`，想安装再选 `windows-x64-without-engine-installer.exe`
- macOS / Linux：也可以先装对应系统的主包，再在软件里改成你自己的分析引擎

## 为什么 Windows 现在优先推荐免安装包

因为普通用户真正需要的是：

1. 下载后解压就能直接运行
2. 如果更喜欢安装流程，也还有安装器可选
3. 运行环境已经带好
4. 第一次打开尽量自动准备好分析环境

对多数 Windows 用户来说，免安装包更接近“解压后就开始用”的真实习惯。
安装器依然保留，但它的角色已经变成“我明确想保留安装流程”。

## 当前内置引擎信息

当前整合包默认使用：

- KataGo 版本输出：Windows NVIDIA 的 2 个为 `v1.19.0`，其余为 `v1.18.2`。全部 15 个平台/后端都是项目自编译产物，不是官方发布二进制：其中 13 个使用官方已合并提交 `47aadc08518b3e121f22539796c911002f699584`，Windows NVIDIA 的 2 个（CUDA 12.8、CUDA 13.2）使用 `22nsuk/KataGo` 的提交 `a51f2e034a2735d7310fd7aafe38f15b0c29fa8d`；Linux NVIDIA 为兼容系统运行时继续使用 CUDA `12.1`
- 引擎下载、完整包和按需修复使用同一批固定 SHA-256 的产物。构建失败不得回退旧引擎；来源、编译器、依赖及真实硬件验收范围见归档内 `source-release.json` 和 [自编译说明](KATAGO_SOURCE_BUILD.md)
- 默认权重：官方旗舰 B11 Transformer `kata1-tf3-b11c768-s12382M-d6533M.bin.gz`，界面显示为“Transformer B11 · 2026-11-01”
- 默认权重大小：`262,041,254` 字节（约 250 MiB），SHA-256：`956c98c653825131233ca63ffe39f2a2270db957faf8650cddc8a60165b438a1`
- B11 单次判断更强、复杂局面效果更好，但搜索速度可能较慢；B10 保留为“速度优先”按需下载，不重复内置
- Windows NVIDIA 统一使用 CUDA `12.8` + cuDNN `9.8`，覆盖 RTX 20/30/40/50；不再发布独立 `nvidia50` 包
- Windows NVIDIA 运行时同时携带对应版本的 NVRTC 编译器与 builtins，发布审计会检查精确 DLL、官方资产 SHA 和 manifest 记录，避免解压即引擎启动失败
- 驱动 `570.65` 及以上直接加载；`528.33–570.64` 首次执行一次轻量真实推理探测；更旧驱动显示明确修复状态，不静默切换后端
- Transformer 在 CUDA、Metal 上性能更好；OpenCL 仍可离线使用，但通常更慢
- `windows-x64-app-update.zip` 只更新主程序，不包含新引擎或 B11；同树选点评估需要新完整包或支持 `focus` 的引擎。不支持时保留普通分析，选点评估不可用，不启动第二个引擎或切回旧协议。已安装的 TensorRT 保留 AI 陪练使用的 CUDA 伴随引擎：上一版 Windows NVIDIA 引擎的伴随引擎仍可运行，下次在 `KataGo 一键设置` 修复或重装 TensorRT 时换成当前版本；更早的伴随引擎需先修复
- 完整包升级只迁移仍使用旧内置 `zhizi 28B` / `default.bin.gz` 的托管引擎；自定义权重、远程算力和启动方式不会被覆盖
- 快速曲线轻量模型：可在 `KataGo 一键设置 -> 权重管理` 按需下载官方 `b10c384h6nbttflrs.bin.gz`（约 38 MB），不进入完整包或普通引擎列表。它只补齐已加载棋谱的缺失曲线，主棋盘分析、对局或整盘精析开始时会退出并释放显存
- TensorRT 可选后端：RTX 30 系及以下（RTX 20、GTX 16、RTX 30）用户可在软件内 `KataGo 一键设置` 中按需安装，支持断点续传；RTX 40/50 优先使用 CUDA。速度以本机实测为准。Release 上的 TensorRT 分卷包只是可选离线路径
- TensorRT runtime 归档固定校验 SHA-256 `c2758eb60191f01a47b24f54700e5463f577ebe129cd18fe835d0aa9f1e1a16d`。预装包保留 TensorRT 作为主分析后端，并内置轻量 CUDA 伴随引擎供 AI 陪练加载 HumanSL；准备陪练时会暂时释放前台持续分析的 GPU 计算资源，退出或失败后通过幂等 lease 仅恢复仍是当前目标的原引擎
- 旧版 `nvidia50-cuda` 配置继续识别，但新下载统一迁移到 `windows-x64-nvidia-cuda12` CUDA 包
- TensorRT 安装界面会用 `nvidia-smi` 检测本机 NVIDIA GPU，并在无法读取 Compute Capability 时使用轻量型号映射作为 fallback
- TensorRT 一键安装完成后会自动删除完整下载包；如果旧版本曾留下缓存，可在 `KataGo 一键设置` 里使用“清理 TensorRT 缓存”

路径说明：

- Windows / Linux 权重：`Lizzieyzy/weights/default.bin.gz`
- macOS 权重：`KG-next.app/Contents/app/weights/default.bin.gz`
- Windows 免安装包的用户下载权重和 TensorRT：解压目录内的 `user-data/`；TensorRT 下载缓存、CUDA/TensorRT 运行缓存会尽量保存在 `user-data/runtime/`
- Windows 安装器版本为了避免写入 `Program Files`，运行数据可能位于 `C:\Users\Public\Documents\LizzieYzyNext` 或 `C:\ProgramData\LizzieYzyNext`；如果非常在意 C 盘空间，优先使用免安装包并解压到非 C 盘

### Linux Wayland 菜单兼容

- Linux Wayland 会自动使用标准 Swing 菜单栏，规避 JDK 21 下弹出菜单可能造成窗口白屏的问题；Windows、macOS 和 Linux X11 继续使用原有菜单外观。
- 诊断包会记录桌面会话、实际菜单模式、Java 版本、显示设备以及可安全读取到的 NVIDIA 型号和驱动版本，不记录用户名、目录原文或其他个人数据。
- 排查时可追加 JVM 参数 `-Dlizzie.menu.presentation=native` 强制标准菜单，或用 `-Dlizzie.menu.presentation=custom` 临时对照原菜单。该参数只用于诊断，不建议普通用户长期修改。
- 相关 JDK 修复进展见 [OpenJDK JDK-8342096](https://bugs.openjdk.org/browse/JDK-8342096)。Linux 发布运行时是否升级到 JDK 25，将在 KDE Plasma Wayland 与 NVIDIA 真机验收完成后单独决定。

## 远程算力中心

如果本机显卡不够，或者临时想用更强算力，可以在软件内打开 `设置 -> 远程算力中心`：

- `使用本机引擎`：随时切回本机已配置的 KataGo，不改变发布包里的离线引擎和权重。
- `自建算力`：可直接粘贴兼容 KaTrain 的 `ws://` / `wss://` 分析链接，或导入二维码。还没有链接时，可在 Linux x86_64 NVIDIA GPU 服务器使用 [KataGo 远程算力一键部署](https://github.com/wimi321/katago-remote-one-click)，运行一条命令生成加密 `WSS` 链接和二维码，无需自行开放公网端口。
- `旧版 SSH 兼容`：已有 SSH 远程引擎仍可通过引擎设置继续使用，不会被自建算力配置覆盖。

## 当前内置同步工具信息

- Windows 完整包固定使用 [qiyi71w/readboard v3.2.0](https://github.com/qiyi71w/readboard/releases/tag/v3.2.0)，资产 `readboard-webview2-v3.2.0.zip`，SHA-256 为 `6abb1c2764fe14f72f77a2444d314e037d1d1e95c6c95974cd6c9c67de6e9512`。
- 完整上游目录位于 `KG-next/app/readboard/`（不同引擎包的应用目录名不同），包括原始 exe、独立 .NET 运行环境、OpenCV、WebView 页面、字体及中英日韩四种语言。exe 保持原始字节，使用普通用户权限（`asInvoker`）。
- 需要 Windows 10 1809（build 17763）及以上或 Windows 11，以及 WebView2 Evergreen Runtime 123.0.2420.47 及以上。共享浏览器运行时须单独安装，不需要另装 .NET。WebView2 缺失或过旧时 ReadBoard 提供官方下载与重试；离线使用前请安装 Microsoft 的 [Evergreen Standalone Installer（x64）](https://developer.microsoft.com/microsoft-edge/webview2/#download)。
- `windows-x64-app-update.zip` 保留已安装的 ReadBoard 版本。**从 3.0.6 转换时请使用新完整包。** 3.0.6 的更新器不能托管安装 WebView2 资产，只会打开发布页供手动下载。先退出 KG-next 和 ReadBoard，再备份旧 `app/readboard/`（旧布局为 `readboard/`）中存在的 `config.readboard.json`、`config_readboard.txt`、`config_readboard_others.txt`，并恢复到新包的 `app/readboard/`。配置格式迁移由 ReadBoard 负责。
- 对支持 WebView2 包托管更新的工具版本，KG-next 确认退出后保留上述三个配置文件并替换目录；目录替换失败时仍走原有回滚路径。替换后工具启动失败会提示错误，不会自动回滚。
- 原生同步入口与逐行协议保持不变，不交付或启动旧的 Java 简易同步工具。

## 离线包体与启动性能治理

当前主发布包仍按“下载后离线可用”设计：JCEF 浏览器运行时、默认权重、KataGo、readboard、Java 运行环境等必要组件继续随包交付，不在首次使用时临时下载。

ReadBoard 的 WebView2 Evergreen Runtime 是系统级前置条件，需按上节提前安装；不要把随包的 WebView2 SDK/Loader 当成浏览器运行时本体。

为了让完整离线包更轻、更快，发布脚本会尽量做三类无感优化：

- 自定义 Java runtime：发布脚本会用 `jlink` 生成专用运行环境，并启用 `--strip-debug`、`--compress=2`、`--no-header-files`、`--no-man-pages`。如果当前构建机不支持 `jlink` 或某个平台出现兼容问题，会自动回退到原运行环境，不影响发包。
- Windows 自定义 runtime 固定包含 `jdk.accessibility` 和 Java Access Bridge 原生组件，确保 NVDA、Windows 讲述人等辅助技术可以读取 Swing 控件；打包和 CI 会同时校验模块与桥接文件，缺失时拒绝生成发布包。
- Windows 启动内存：启动器不再固定申请 `-Xmx4096m`，而是按机器可用内存自适应设置 JVM 上限。这样低内存电脑不会因为无法预留 4 GB 堆而只显示 `Failed to launch JVM`，高内存电脑仍可按需使用更多内存；KataGo 引擎显存和内存仍由独立进程管理。
- Base CDS 启动共享：`jlink` runtime 构建后会执行 `java -Xshare:dump` 生成可随应用目录移动的基础类归档，启动参数使用 `-Xshare:auto`。不再打包绑定构建路径的 AppCDS；实测该归档在安装或解压到新目录后会因 classpath 不匹配而失效，移除后可避免无效体积和小更新后的归档过期。
- JCEF 浏览器运行时：Windows 和 macOS 发布包都内置与 CPU 架构匹配的 JCEF 152.0.6 / Chromium 152.0.7977.83，需要 Windows 10+ 或 macOS 13+；依据和升级注意事项见[依赖说明](DEPENDENCY_UPGRADE.md)。弈客网页版、弈客大厅和网页棋谱使用随包交付的运行时，KG-next 不会自动下载缺失的 JCEF；macOS 打包及签名流程会校验 Chromium framework、`libjcef` 和全部 Helper app，缺失时直接终止发布。
- macOS KataGo 运行库：发布脚本会递归收集 Homebrew KataGo 的全部非系统动态库，并改写为 App 内相对路径；打包前和最终 DMG 挂载后都会检查外部依赖并实际运行 `katago version`。只要仍引用 `/opt/homebrew`、`/usr/local`、`@rpath` 或缺少运行库，发布流程会直接失败。
- macOS 应用索引：每个 release tag 都会生成单调递增的 `CFBundleVersion`，最终签名 DMG 会再次核对该值，避免 Spotlight 的“应用”视图把新版与旧 DMG 副本混为同一构建。
- JCEF 语言资源：发布包只保留软件六种语言需要的 Chromium 语言包（简体中文、繁体中文、英语、日语、韩语、泰语），浏览器内核、HTTPS、弈客、腾讯棋谱等功能文件完整保留；CEF locale 会按软件语言或系统语言安全回退。
- 包体审计报告：每次打包会在 `dist/release-meta/` 生成 `*-package-size-audit.md` 和 `*.json`，记录 shaded jar、runtime、平台内置 JCEF、权重、引擎、readboard、最终 release asset 的大小。报告会写入 GitHub Actions summary，并对异常增大的 jar、custom runtime、接近 GitHub 单资产上限的 release asset 给出 warning；第一阶段只预警，不阻断紧急发版。

维护者本地常用命令：

```bash
./mvnw -Dfmt.skip=true -DskipTests package
python3 scripts/package_runtime_tools.py audit-sizes \
  --root . \
  --output dist/release-meta/local-package-size-audit.md
python3 scripts/package_runtime_tools.py compare-audits \
  --before dist/release-meta/previous-package-size-audit.json \
  --after dist/release-meta/current-package-size-audit.json \
  --output dist/release-meta/package-size-comparison.md
OUT_DIR=dist/perf SCENARIO=startup DURATION_SECONDS=45 \
  bash scripts/run_jfr_benchmark.sh
```

说明：

- JFR 录制只用于本地性能分析，不会打进用户安装包。
- JFR 脚本会同时生成 `.analysis.md`、`.analysis.json` 和 `.metrics.json`，记录主要分配热点、采样权重、年轻代/老年代 GC、峰值常驻内存与 jar 大小，便于同场景前后对比。
- Base CDS 和自定义 runtime 都是发布层优化，不改变用户功能和配置位置。
- 不激进裁剪 JCEF 浏览器核心资源；仅移除软件不提供的额外 Chromium locale，避免影响弈客、腾讯棋谱和网页流程。

## 新旧发布格式怎么理解

从新的维护版发布开始：

- Windows 64 位主推荐资产是 `portable.zip`
- Windows 64 位提供 `opencl`、`cpu`、统一 `nvidia-cuda12` 三条内置引擎线的安装器和便携包
- Windows 64 位无引擎包同时提供安装器和 `-portable.zip`
- 当前公开 release 主列表固定为 12 个首次下载稳定资产；另有 1 个 CUDA 13.2 可选便携包和 6 个 DirectML/OpenVINO/ROCm 实验便携包；`windows-x64-app-update.zip` 是已有 Windows 免安装用户的小更新资产；TensorRT 分卷不替代软件内断点续传安装
- 旧的兼容 zip 只作为历史 tag 说明保留，不再放进主推荐区

## 相关文档

- [安装指南](INSTALL.md)
- [常见问题与排错](TROUBLESHOOTING.md)
- [已验证平台](TESTED_PLATFORMS.md)
- [发布检查清单](RELEASE_CHECKLIST.md)
- [项目首页](../README.md)
