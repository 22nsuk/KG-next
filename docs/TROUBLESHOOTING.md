# 常见问题与排错

## 1. 程序打不开

优先检查三件事：

- 你下载的包是不是和系统对应
- 是否完整解压 / 安装完成
- 是否被系统安全策略拦截

### Windows

- 安装器版：重新运行 `windows-x64-cpu-installer.exe`
- NVIDIA CUDA 版：RTX 20/30/40/50 都确认下载的是统一 `windows-x64-nvidia-cuda12-installer.exe` 或 `windows-x64-nvidia-cuda12-portable.zip`，不要再使用旧 tag 的独立 `nvidia50` 包
- 驱动 `570.65` 及以上会直接加载；`528.33–570.64` 首次执行一次轻量真实推理探测；更旧驱动会显示修复提示。RTX 40/50 默认使用 CUDA，RTX 30 系及以下可在 `KataGo 一键设置` 中选装 TensorRT
- 便携版：确认你启动的是 `KG-next.exe`
- 不要再从旧的 `.bat` 路径排查当前主发布版

### macOS

如果被系统拦住：

1. 先尝试打开一次
2. 打开 `系统设置 -> 隐私与安全性`
3. 点击 `仍要打开`
4. 再次启动

### Linux

优先从终端启动：

```bash
chmod +x start-linux64.sh
./start-linux64.sh
```

这样最容易看到 Java、权限或库依赖报错。

## 2. 第一次启动没有自动配好引擎

新维护版会优先自动检测：

- 内置 KataGo
- 默认权重
- 默认配置文件

如果自动配置失败：

1. 确认你下载的是内置引擎的包（文件名含 `cpu`、`opencl` 或 `nvidia`，不含 `without-engine`）
2. 确认包内 `weights/default.bin.gz` 仍然存在
3. 确认包内 `engines/katago/` 没被误删
4. 重新启动一次程序

如果还是不行，再进入手工设置。

首次 OpenCL 调优或 TensorRT 计划缓存生成可能需要较长时间。一键设置会显示启动阶段、
已经等待的时间及当前剩余等待额度，直到棋盘同步完成后才显示应用成功。
剩余额度不是预计完成时间；收到实际 GPU 准备进展后会增加，但一次进程启动最多等待
20 分钟。没有新进展时会按当前期限失败，不会仅因“正在调优”而无限等待。
失败后请查看引擎日志和诊断信息，再重试；关闭设置窗口不会取消已经受理的引擎切换。

## 3. 野狐棋谱没有抓到结果

先确认三件事：

- 你输入的 **野狐昵称** 是否正确
- 该账号最近确实有公开棋谱
- 网络没有暂时性异常

注意：

- 现在默认是 **昵称搜索**，程序会自动找到对应账号
- 如果昵称输错，可能会找不到对应账号
- 如果该账号没有最新公开棋谱，返回空结果是正常现象

## 4. 想替换权重文件

可以直接替换默认权重，但请注意文件名和路径。

默认位置：

- Windows / Linux：`Lizzieyzy/weights/default.bin.gz`
- macOS：`KG-next.app/Contents/app/weights/default.bin.gz`

主界面和一键设置从当前权重文件头读取模型内部名称，支持 KataGo 原生 `.bin`、`.bin.gz`、`.txt` 和 `.txt.gz`。保留 `default.bin.gz` 文件名不会影响识别；未收录的 Transformer 版本保留完整内部名称，读取失败时显示文件名。内部名称用于显示和已知命名规则的兼容性提示，不代表模型完整性验证；最终能否加载仍由 KataGo 判断。下载时的 SHA-256 完整性校验保持不变。

替换后如果启动异常，请先恢复原版权重确认是不是新权重本身的问题。

## 5. 想用自己熟悉的引擎，不用内置 KataGo

推荐做法：

- Windows：直接下载 `windows-x64-without-engine-portable.zip`
- macOS / Linux：继续用当前主推荐包，在软件里把引擎路径改成你自己的 KataGo

如果你只是想换权重，保留内置 KataGo 即可。

自动管理的 KataGo 配置可以在引擎管理中改名；重启和一键设置会保留名称、条目身份、所选模型（包括明确选择的旧模型）、棋盘设置与预加载选择。应用或重新选择模型时，CUDA12 与 CUDA13 配置保持独立。同路径替换 `default.bin.gz` 只改变模型信息，不改变条目身份。

搬移便携包时，请将包含 `app` 和 `user-data` 的整个目录一起移动。程序会为每个自动管理的配置重新连接新位置中存在的对应引擎、模型和配置文件，包括 `user-data/weights` 中下载的模型；包外文件保留原路径。手动编辑的引擎命令、Java SSH 设置和用户自定义的独立分析命令保持不变。完整包仍会按原策略补建内置默认项。

如果所选模型在原位置和新位置都不存在，或旧的本地 Java 启动器所需文件已丢失，仍可能应用原有的内置资源修复策略。

旧配置会自动迁移可确认的内置条目；已识别的旧版 `KataGo Bundled` / `KataGo Auto Setup` 配对仍可去重。对于已改名且指向另一份完整包的旧条目和其他历史重复项，程序不会猜测其归属或自动合并。

## 6. 关闭 CUTLASS fused FFN 内核（NVIDIA CUDA）

内置 CUDA 引擎可以用 CUTLASS fused FFN 内核运行 Transformer 模型。模型以 FP16 运行时，KataGo 会在 RTX 30 系列及更新的显卡（计算能力 8.0+）上自动启用它。如果更新后使用 Transformer 模型的引擎无法启动、结果明显异常或在你的显卡上变慢，可以关闭该内核：

1. 打开 **KataGo 一键设置 → 英伟达显卡提速组件**，在 **CUDA 内核选项** 中取消勾选 **使用 CUTLASS fused FFN**。
2. 重新启动引擎。设置从下次启动引擎起生效。

说明：

- 关闭后，KG-next 只在启动内置 CUDA 引擎时于 `-override-config` 中加入 `cudaUseFusedFFN=false`：主引擎、分析引擎、AI 教练（TensorRT 启用时也包括其 CUDA 配套引擎）、基准测试和 CUDA 兼容性检查。TensorRT、OpenCL、Metal 和你自己的引擎不受影响，KataGo contribution 也不受影响。
- 该设置会覆盖 `.cfg` 文件中的 `cudaUseFusedFFN`。如果你在引擎命令中直接写了 `cudaUseFusedFFN`，则以你写的值为准。KataGo 的键名区分大小写，必须写成 `cudaUseFusedFFN`。CUDA 兼容性检查也使用与引擎相同的值。
- 保持勾选（默认）时 KG-next 不加入任何参数，引擎使用自身默认值（`auto`）。KG-next 从不强制开启该内核，因为 `cudaUseFusedFFN=true` 会让不含该内核的引擎或计算能力低于 8.0 的显卡无法启动。
- 关闭该内核会损失一些速度。在一块 RTX 4090 上使用默认的 b11c768 模型测试（CUDA 12.8 和 13.2，16–44 个搜索线程，各测两次），关闭后搜索速度慢约 4–7%。其他显卡和模型的结果会不同，所以除非需要，请保持开启。
- 已保存的基准测试 GPU 设置和实测调优是在另一种内核设置下测得的，更改后将不再应用。引擎管理和基准测试页面会提示环境已变化，请重新测试。
- 分析引擎会把 KataGo 的启动信息输出到 GTP 控制台，看起来像错误行。其中的 `Cuda backend: using CUTLASS fused FFN kernel` 只是提示信息，关闭该内核后不再出现。使用内置 `gtp.cfg` 时，主 GTP 引擎只把这一行写入 KataGo 自己的日志文件（`gtp_logs`）。
- 诊断包会以 `katago-cuda-fused-ffn-disabled` 记录该设置。

## 7. 反馈问题时最好带什么

最有帮助的是这四项：

- 安装包文件名
- 操作系统和版本
- 是 `cpu`、`opencl`、`nvidia-cuda12` 等内置引擎包，还是 `without-engine`
- 完整报错截图或复现步骤

如果程序能够正常启动，请打开 **帮助 → 诊断与日志 → 导出诊断包**，并将生成的 ZIP 附加到 Issue 中。诊断包会经过现有隐私脱敏处理。如果程序无法启动，请提供 `logs/app.log`，以及存在时的 `logs/crash.log`。

ZIP 中的 `logs/lizzie/app.log` 和 `logs/lizzie/crash.log` 使用 LF 行尾，保留日志事件分隔、空行和未被脱敏替换的堆栈缩进。

外部 plink 命令的 `-pw` 口令会在日志落盘、诊断导出和使用同一脱敏链路的错误摘要中替换为 `<redacted>`，包括带引号、空格或特殊字符的参数；实际启动参数不变。导出时也会重新脱敏纳入诊断包的旧日志，但不会改写原始历史日志。分享前仍请检查文件，勿公开原始连接参数；已泄露的口令应更换，升级不能撤回已分享的文件。

启动失败快照中的命令文本保留各参数的引号边界，使含空格的口令在失败详情和诊断附件中也能完整脱敏。

KataGo contribution 的 `-override-config` 中，`password=...` 引号赋值及分词后的逗号分隔赋值也会完整脱敏，保留相邻的 `maxSimultaneousGames` 等非敏感配置；实际传给进程的口令不变。此保护覆盖日志落盘、启动失败快照和诊断包中的旧日志副本。

自建 WebSocket 算力连接成功提示仅显示端点名称、主机和端口，不显示 URL 用户信息、路径或查询参数；实际握手仍使用原始连接地址。

相关入口：

- [安装指南](INSTALL.md)
- [发布包说明](PACKAGES.md)
- [GitHub Issues](https://github.com/22nsuk/KG-next/issues)
