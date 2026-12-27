# 开发指南

这份文档面向准备改代码、修打包、补文档或继续维护这个仓库的人。

如果你只是普通使用者，优先看 [安装指南](INSTALL.md)、[排错指南](TROUBLESHOOTING.md) 和 [发布包说明](PACKAGES.md)。

## 先知道这几个事实

- 这是一个持续维护中的 LizzieYzy 分支，不是一次性补丁仓库。
- 当前最重要的用户链路是：能装、能开、能通过 **野狐昵称** 获取最新公开棋谱、能正常分析。
- 项目已有 Java 回归、发布脚本和多平台 CI 门禁；真实 GUI、显卡后端和签名安装包仍需对应平台手工验收。

## 本地构建

用仓库自带的 Maven Wrapper 构建。它运行 `.mvn/wrapper/maven-wrapper.properties` 固定的 Maven 版本，
与 CI 和发布构建相同；首次运行时下载该版本、核对 SHA-256，并保存在 `~/.m2/wrapper/dists`。
本机只需要 JDK：

```bash
./mvnw -B -DskipTests package
```

Windows 的 PowerShell 或 cmd 中使用 `.\mvnw.cmd`。Linux/macOS 上 Wrapper 需要 `unzip`：没有它时
`mvnw` 会改下 `.tar.gz`，与 zip 的校验和不符而停止。IDE 请设置为使用 Maven Wrapper，而不是 IDE
自带的 Maven。仓库脚本不会自动使用 `PATH` 上的 `mvn`；升级 Maven 版本见
[Maven Wrapper 升级](DEPENDENCY_UPGRADE.md#maven-wrapper-升级)。

维护者在 macOS 上常用仓库内的 JDK 缓存：

```bash
export JAVA_HOME="$PWD/.tools/jdk-21/jdk-21.0.10.jdk/Contents/Home"
./mvnw -B -DskipTests package
```

构建完成后，当前常用输出包括：

- `target/lizzie-yzy2.5.3.jar`
- `target/lizzie-yzy2.5.3-shaded.jar`

## 引擎启动与设置窗口的等待策略

每个进程的 `Leelaz.ReaderStreamBinding` 持有一份 `EngineStartupProgress`。
普通切换、自动重启、内置引擎 watchdog 和 PK 参与者读取同一个单调时钟截止时间；
创建新的 reader binding 才会开始新的预算，添加一个等待者不会重新计时。

| 启动路径 | 初始等待预算 |
| --- | --- |
| 远程算力 / Java SSH | 60 秒 |
| 普通本地引擎 | 90 秒 |
| NVIDIA 内置引擎 | 180 秒 |
| 检测到首次 OpenCL 调优的内置引擎 | 600 秒 |

真实 stderr 进展可以延长当前预算：`Performing autotuning`、旧版
`Started OpenCL SGEMM` 和 `Creating new plan cache` 提供从该条消息起最多 600 秒；
`Beginning GPU tuning`、`Tuning ...` 和有效的 `Testing N different configs`
提供最多 120 秒。支持 KataGo 时间戳前缀，忽略 dummy-thread 汇总与泛化的 `long time`
文字。新期限只会向后移动，且单次进程启动自 reader 安装起总计最多 20 分钟。
重复查询或保持 `isTuning=true` 不会延长；已过期、已退役或已 loaded 的进程不能通过
更多 stderr 重新延长。20 分钟是有界故障等待策略，不是 GPU 实测完成时间保证。

进程 loaded 不等于切换完成。自动重启仍要求 `list_commands` 收完，保留有界等待；
规则、棋盘恢复和最终选中引擎提交继续遵守各自的确认与失败处理。
一键设置只在同一 manager、同一切换 token 的 `ACTIVE` 状态下报告应用成功。
启动中显示阶段、已经等待的秒数与当前剩余预算，随后显示棋盘同步阶段；
剩余预算不是预计完成时间，收到进展后可以增加。设置窗口不再以独立 35 秒判定启动失败。
快速分析释放 GTP 占用的独立 35 秒限制仍保留，关闭设置窗口也不撤销已经受理的引擎切换。

`EngineStartupProgressTest` 使用受控时钟覆盖进展、静默、总上限与过期不可恢复；
reader、重启、切换和 PK 回归覆盖 incarnation、最终提交与失败清理。
`KataGoSetupReadinessDesktopTest` 用受控 Java GTP 子进程保持启动超过 35 秒，
验证生产设置窗口仍等待，再释放引擎响应并验证真实 `ACTIVE`，保存等待和完成截图。
它列入 desktop gate；该验证不代表真实 OpenCL / TensorRT GPU 或原生平台验收。

## 本地桌面场景验收

Linux / WSL 可使用独立 Xvfb 显示运行真实 Swing 场景，不占用 WSLg 或 Windows 日常桌面。先准备 JDK 21、Maven、`bash`、`coreutils`、`xvfb`、`xauth`、`openbox`、`x11-utils` 和中英文字体。脚本会在该显示中启动 openbox；没有窗口管理器时 JDK 可能记错对话框位置，因此 openbox 未就绪会直接判为失败。

```bash
python3 scripts/run_acceptance.py --scenario search --scenario settings
python3 scripts/run_acceptance.py --scenario quick-analysis --engine /absolute/path/to/katago --model /absolute/path/to/model.bin.gz
```

省略 `--scenario` 只运行默认的 `search`、`settings`、`quick-analysis`，需要同时提供真实 Linux KataGo 与模型。`search` 复用中、英、韩文真实输入链；韩文场景还向生产 Swing 输入框发送受控组合与确认事件，验证确认输入不会提前打开功能，再通过 Enter 打开真实对局参数窗口。它不代表 Windows 原生韩文 IME 验收。`settings` 点击生产设置保存按钮，再用新 JVM 读取同一隔离配置；`quick-analysis` 从已可用的前台引擎导入 SGF，验证自动快析完成、共享引擎交回后的 visits 增长，以及快析期间用户暂停的保持。它不覆盖启动期间导入竞态或 Windows 原生文件选择器。

以下两个场景必须显式选择，不随默认场景运行：

```bash
python3 scripts/run_acceptance.py --scenario sgf-ui
python3 scripts/prepare_cpu_engine_acceptance.py --root target/acceptance/cpu-assets
python3 scripts/run_acceptance.py --scenario real-cpu-engine \
  --engine /absolute/path/from/manifest/to/katago \
  --model /absolute/path/from/manifest/to/model.bin.gz \
  --engine-config /absolute/path/from/manifest/to/default_gtp.cfg \
  --engine-manifest target/acceptance/cpu-assets/manifest.json
```

`sgf-ui` 用真实菜单、Swing 文件选择器和键盘操作完成打开、分支导航、受控 Java GTP 分析、另存为、取消覆盖、退出及新进程重开。它校验整棵 SGF 树的语义保留；重开定位遵循 `loadSgfLast` 的主分支语义，不要求保留保存前选中的旁支。

[Acceptance integration](../.github/workflows/acceptance-integration.yml) 在验收代码或资源目录变更时运行上述两个专项，也支持手动执行。它在独立 Linux/Xvfb 环境下载并核验目录锁定的 Eigen 引擎及模型，再保存真实 UI、GTP 和清理证据；不代表 Windows 原生桌面或自编译 GPU 后端已经验收。两平台脚本 CI 另行验证准备器和结果判定器的失败路径。

CPU 准备器按 `src/main/resources/katago-assets.json` 校验 Linux Eigen 引擎归档和模型，提取归档内的配置，并输出包含实际路径及哈希的 `manifest.json`。上例三个资源路径必须取自该 manifest；已有 manifest 的输出根目录会被拒绝。准备阶段可能联网，运行阶段不下载资源。`real-cpu-engine` 通过生产引擎管理器启动真实 KataGo，验证规则和快照盘面、当前节点正访问量、停止静默窗口以及进程／reader／临时 SGF 清理。

这是功能验收，不是吞吐基准。默认旗舰 Transformer 在托管 Eigen CPU 上曾耗时约 83 秒才输出零访问量根节点候选，因此冷搜索预算为 300 秒，整个探针上限为 450 秒；仍必须收到合法候选的正访问量并写入冻结的当前节点，零访问量、超时或跳过均不能通过。原始 GTP trace 和 `cpu-timing.json` 分别保留首批候选、首个有效搜索的证据，不修改模型、归档配置或正式应用的等待参数。

每个资源下载的 socket 等待上限为 30 秒，传输预算为 600 秒；在每次读取前后检查预算，已开始的单次读取最多再等待一个 socket 时限。停滞或超预算会失败并移除 `.part`，不会发布该资源或 manifest；已有校验通过的缓存仍可复用。

离线验收需要将整个 runner、应用和引擎进程树置于已验证的断网环境，使用相同资源和新的 `--output` 目录再执行一次；普通运行成功本身不证明离线可用。Linux/Xvfb 结果不代表 Windows/macOS 原生文件选择器或最终发布包验收。

每次运行创建新的 `target/acceptance/run-*`，保留 `acceptance.json`、Maven/JUnit 日志、子 JVM 配置、阶段记录和窗口截图。`--output` 可指定不存在的证据目录；`--timeout` 限制整体耗时。缺少引擎资源为 BLOCKED，缺少或跳过必跑用例不会成为 PASS。摘要记录源码 SHA 和工作树状态；未提交源码的本地结果不是已提交 Windows 候选的验收证明。

同一 checkout 的 Maven 调用应串行运行。此入口不改变现有 CI 分组，也不替代原生 Windows、GPU、IME 或发布包验收。

另有两项桌面测试只在本地运行。第一项需要本机恰有一块 NVIDIA GPU，验证实测调优的导入、取消、确认和恢复窗口；其中的耗时是合成数据，不是性能证据：

```bash
./mvnw -B -Dfmt.skip=true -Djacoco.skip=true -Djava.awt.headless=false -Dlizzie.desktop.required=true -Dlizzie.measured.desktop=true -Dtest=MeasuredTuningDesktopTest test
```

第二项在原生 Windows 桌面上用 JDK 21 运行受控的 TensorRT 修复与启用流程：

```powershell
python scripts/run_local_ci.py --profile windows --group tensorrt-ui
```

## 本地一键 CI 预检

提交前建议运行与 GitHub Actions 同源的本地预检。它会校验 JDK 21、执行完整
Maven `verify`、打包辅助脚本、换行和链接检查，并把准确的 JUnit 数量写入
`target/local-ci/`。

Windows：

```powershell
powershell -ExecutionPolicy Bypass -File scripts/run_local_ci.ps1 -Profile All
```

macOS / Linux：

```bash
bash scripts/run_local_ci.sh --profile portable
```

推送前的干净工作树复核：

```powershell
powershell -ExecutionPolicy Bypass -File scripts/run_local_ci.ps1 -Profile All -RequireClean
```

可用 profile 为 `Windows`、`Portable` 和 `All`；加 `-DryRun` / `--dry-run`
可只查看计划执行的步骤。`LIZZIE_PYTHON`、`LIZZIE_MAVEN`、`LIZZIE_BASH`
和 `LIZZIE_POWERSHELL` 可用于指定工具路径；未设置 `LIZZIE_MAVEN` 时使用仓库的 Maven Wrapper。

按职责选择 `--group all|repository|scripts|java|desktop|desktop-races|engine-process|native-clipboard`（PowerShell 为
`-Group All|Repository|Scripts|Java|Desktop|DesktopRaces|EngineProcess`），默认 `all` 保持原完整 headless 调用，
不包含 `desktop`、`desktop-races` 或 `engine-process`。所有组都需要 Python 和 Git，并执行 `git diff --check`；
`--require-clean` / `-RequireClean` 保留运行前后的干净工作树检查。

| Group | Portable | Windows | 额外工具 |
| --- | --- | --- | --- |
| `repository` | 换行自测、换行、Markdown 链接、引擎/模型元数据、直接消费文档的 Python 检查 | 换行、引擎/模型元数据 | Portable 的签名清理 fixture 使用 POSIX Bash；不查找 Maven/PowerShell |
| `scripts` | Python 辅助脚本、KataGo shell、Bash 语法、Linux 主机上的产品 runner fixture | JCEF、NVIDIA、RTX50 PowerShell 语法、原生 CI 进程监督检查 | Portable 需 Bash；Linux x86_64 另需 `unshare`、`ip`、`nft` 和可用的非特权 user/network namespace；Windows 需 PowerShell 7 |
| `java` | 原完整 Maven verify | 完整 Maven verify（包括凭据测试） | Maven、JDK 21；不查找 Bash/PowerShell |
| `desktop` | 生产窗口导航 / 搜索输入 / SGF 保存测试 | 相同显式测试选择；不代表 Windows 原生 UI 验收 | Maven、JDK 21、可用显示环境；Linux 使用 Xvfb |
| `desktop-races` | 显式声明的 worker/EDT、保存、请求归属和窗口生命周期用例 | 相同显式测试选择 | 同 `desktop` |
| `engine-process` | `ENGINE_PROCESS_REQUIRED_TESTS` 中的 23 个方法 | 相同 23 个方法的原生 Windows 执行 | Maven、JDK 21、可用显示环境；Linux 使用 Xvfb |
| `native-clipboard` | 真实 macOS 上的 AppKit 与跨进程剪贴板检查 | 仅允许 dry-run；不替代 macOS | macOS、Maven、JDK 21、可用显示环境 |

显示测试的类选择和强制成功用例在 `scripts/run_local_ci.py` 中按类统一声明；
`whole_class` 保留整类执行（包括未列为强制成功的其他用例），部分方法选择由强制用例名生成。
参数化用例的每次 invocation 仍分别核验；`DESKTOP_RACE_METHODS` 单独决定需要追加重复的边界。

CI 用 `--part`（PowerShell 为 `-Part`）把 `java` 分成四个 job、`desktop` 分成两个 job；不指定时执行整组。
`java` 分为 `engine`（`JAVA_ENGINE_PACKAGES` 列出的包）、`lifecycle-1` 与 `lifecycle-2`（其中耗时最长的
`JAVA_LIFECYCLE_CLASS` 一个类，按方法名的最后一个字母分开：`a` 到 `e` 归前者，其余归后者）和 `rest`（其余全部类以及所有 `*IT`），
`desktop` 分为 `races`（`DESKTOP_RACE_METHODS` 中的类）和 `rest`（其余已登记的类）。
新测试类不在列表中时自动归入 `rest`，无需登记。`java` 的每个部分结束时还会把报告与测试源码对照，
缺少本部分的类或方法、出现其他部分的类或方法都会失败。例如：

```bash
bash scripts/run_local_ci.sh --profile portable --group java --part engine --summary-dir target/local-ci/portable-java-engine
```

例如仅运行无 Java 的仓库检查：

```bash
bash scripts/run_local_ci.sh --profile portable --group repository --summary-dir target/local-ci/portable-repository
```

```powershell
pwsh -File scripts/run_local_ci.ps1 -Profile Windows -Group Scripts -SummaryDir target/local-ci/windows-scripts
```

`profile=all` 合并并去重两套检查，只执行一次 Windows 全量 verify（含凭据测试），
不表示跨 OS 验收。不要在同一 checkout 并行运行两个写入 `target` 的 Maven 调用；
需要并行时使用独立 worktree。

多次分组调用请使用不同 summary 目录；默认仍为 `target/local-ci/`。
JSON/Markdown 摘要增加 `group`；非 Java 组不清理或读取既有 JUnit 报告，
Java/JUnit 状态为未执行。真实 Java 调用先清除旧 Surefire/Failsafe 报告，再收集本次结果。
Dry-run 仅生成计划，不代表检查通过。

Portable 脚本组逐文件执行 Bash 语法检查，失败步骤直接显示脚本路径。
Linux 主机上的 `portable` / `all` 脚本组运行 macOS 产品 runner 的受控进程 fixture；
x86_64/amd64 主机还运行 Linux 产品 fixture，以遵守产品 runner 的物理主机架构要求。
Linux fixture 实际创建私有 network namespace，并用 `nft` 阻断和计数非 loopback 流量；
仅能执行 `unshare ... true` 不足以证明环境可用，namespace 内还必须能运行 `ip link set lo up` 和创建 nft table。
Ubuntu 的工具由 `util-linux`、`iproute2`、`nftables` 提供；CI 会安装这些依赖并先检查隔离能力，
缺少工具或权限时检查失败，不静默跳过。fixture 通过不替代最终 ZIP/DMG、真实窗口或真实引擎/GPU 验收。
GitHub Ubuntu runner 还为 root 所有的 CI 专用 `unshare` 副本加载允许 `userns` 的 AppArmor profile，
仅在脚本测试步骤的 `PATH` 中使用该副本；系统 `unshare` 和全局 AppArmor user namespace 限制保持不变。
两平台 Java gate 使用 Failsafe 默认命名发现集成测试，不再限定单一类；集成测试为空会失败。
执行器还检查本次 XML 中 `LoggingProviderSmokeIT.shadedArtifactWritesOneProviderEvent`
确实成功执行：关键用例缺失，或关键类任一用例 skipped/失败/报错，均使预检失败并写出失败摘要。
所有报告中的 failure/error 都使汇总失败，即使 Maven 返回 0。其他需要显示环境的可选用例仍可在 headless gate 跳过；不固定全仓测试或 skip 数量。
Windows 主机（不论 profile）还要求 `PlatformCredentialStoreTest.windowsDpapiRoundTripsAcrossRealNativeCalls`
在同一次 verify 中成功执行；缺失、跳过或失败均使 Java gate 失败。不再单独重复执行凭据专项。

CI 的 desktop job 先执行一次完整 `desktop`，再执行两次 `desktop-races`。
搜索导航仍覆盖 native/custom 两种菜单和内部状态转换循环，仅移除外层五次重复。
引擎 smoke 由 Linux/Windows `engine-process` 两个 job 负责，不在 desktop 重跑。
完整 desktop 报告与 race 报告分别写入 `target/desktop-smoke/` 和其 `races/` 子目录；
CI 每次 race 成功后把后者保留为 `races-1/`、`races-2/`，失败时保留当前 `races/`。
成功 artifact 只排除两个额外重复目录中的 PNG/BMP，保留首次完整执行的所有图片、
每次重复的 XML/文本/SGF/日志和独立摘要；生成图片及其读取验证仍照常执行。
分析来源 UI 的六个必需用例合入完整 desktop（不加入 races），共享编译/字体/显示环境；
其 `target/provenance-ui` 截图也由 desktop artifact 保留。
成功 desktop artifact 保留 7 天，失败或取消时尝试上传完整目录并保留 14 天；
所有 local CI JSON/Markdown 摘要保留 14 天，artifact 名称及执行 SHA 记录不变。
频率调整及必需成功规则见 [CI 合并策略](CI_MERGE_POLICY.md)。
调用 `DesktopProbeProcess.requireDisplay()` 的测试类在 headless `java` 组中跳过，因此必须由 `ci.yml` 或其调用的 workflow
在有显示环境时实际运行；仅在本地 runner 中登记不算。`scripts/test_workflow_contracts.py` 的 `HOSTED_RUNS` 逐行抄录托管 CI 中
启动 Maven 或测试脚本的命令，并写明各自运行的显示测试。检查只比较文本，不解释命令：修改或新增这类命令时，
须同时更新对应条目。托管 CI 不运行的测试在 `DISPLAY_TESTS_NOT_HOSTED` 中写明原因，以及本文中对应的完整命令行。

`ConfigReadFailurePreservationTest` 与 `WorkDirectoryReadFailurePreservationTest` 使用真实文件权限，
并先确认读取或创建文件确实被拒绝；不会因为权限限制未生效而跳过。Linux/macOS 应使用普通用户运行，
Windows 使用临时文件的 ACL 并在测试后恢复。Linux 容器中以 root 运行时，需移除绕过文件权限的能力，例如：

```bash
setpriv --bounding-set=-dac_override,-dac_read_search --no-new-privs \
  ./mvnw -B -Djava.awt.headless=true \
  -Dtest=ConfigReadFailurePreservationTest,WorkDirectoryReadFailurePreservationTest test
```

以 root 运行完整 `verify` 时也使用同样的 `setpriv` 前缀。

`desktop` 必须有可用显示环境且 `java.awt.headless=false`；缺失显示、关键用例缺失或 skipped/失败/报错均失败。
Linux 安装 `xvfb xauth fonts-dejavu-core fonts-noto-cjk fonts-thai-tlwg` 后运行：

```bash
LANG=C.UTF-8 LC_ALL=C.UTF-8 xvfb-run -a -s '-screen 0 3840x2160x24 -nolisten tcp' bash scripts/run_local_ci.sh --profile portable --group desktop --summary-dir target/local-ci/portable-desktop
```

该组的强制用例包括以下检查，完整方法列表见 `scripts/run_local_ci.py`：

- `FunctionSearchNavigationTest.navigationPreservesRealStateAcrossNativeAndCustomMenus`
- `ConfigDialog2NavigationTest.blackWinrateRemainsReachableAcrossRebuildsAndRecreation`
- `FunctionSearchInputTest.chineseInputChain`
- `FunctionSearchInputTest.englishInputChain`
- `FunctionSearchInputTest.koreanInputChain`
- `EngineGameParametersDialogTest` 的韩文输入标签、Tab/Enter/Esc、确认等待与失败重试场景
- `SetKataEnginesHitTest` 的专用 PDA 字体布局、键盘操作、非有限数拒绝、原配置和引擎状态保留场景
- `MessageThemeTest` 的韩文、中文、英文和 HTML 提示完整显示及 Esc 关闭场景
- `OfficialStrongestModelDesktopTest` 的真实模型目录刷新、手动选择、失效响应回退和已有引擎配置保留场景
- `SavedGameLoadDesktopTest` 的保存列表按钮、缩略图和放大预览打开失败保留当前棋谱、原位置与注释，并在修复同一文件后成功重试的场景
- `SavedGameSaveDesktopTest` 的真实保存按钮在磁盘任务等待期间保持窗口响应、完成后才发布 SGF/缩略图/索引并刷新列表的场景
- `ThemeSaveDesktopTest` 的主题保存与颜色重置失败保留窗口、编辑值和原文件，并在恢复写入权限后成功重试的场景
- `AnalysisProgressDesktopTest` 的分析进度窗口仍打开时实时绘制胜率与目差曲线，并在最后结果到达后完成窗口收尾的场景
- `AnalysisWindowLifecycleDesktopTest` 的候选／恶手窗口关闭、重开、双引擎模式退出与重建；检查计时器和窗口释放、位置与列宽保存、过期关闭事件及保存失败后的清理
- `AnalysisTableRefreshDesktopTest` 的候选／恶手及黑白简表按刷新准备行数据；检查主／副引擎、普通／KataGo 列、排序与筛选、实际点击和导出，并保证单元格读取不再遍历棋谱或读取变化中的分析行。候选表尺寸不变时不重复请求布局，行／列数变化仍请求布局；同一候选对象内的数值变化仍由下一次刷新更新

分析进度用例使用真实 Swing 窗口和图表，以受控 JSON 结果代替引擎计算；它在 17 个结果中只送入 8 个时
检查已绘制的曲线点，避免把完成后的重绘误认为实时刷新。韩文窗口和曲线截图保存在
`target/desktop-smoke/probes/analysis-progress-*/`；该用例不代表真实 GPU 吞吐或远程服务验收。

主题用例使用真实设置按钮、错误对话框和目录写入权限。颜色重置在第一次编辑保存成功后禁写目录，
验证第二次真实主题写入失败不会关闭或重建设置窗口。韩文失败与重试截图保存在
`target/desktop-smoke/probes/theme-*/`；以 root 运行时也须使用上述 `setpriv` 前缀。

保存列表用例在独立子 JVM 中运行实际应用，使用真实 SGF 文件、有效缩略图及生产错误对话框。
它覆盖缺失和无效 SGF，确认失败后列表仍可操作，成功后才恢复保存位置并关闭列表。
韩文失败与重试成功截图保存在 `target/desktop-smoke/probes/saved-game-load-*/`。

保存写入用例通过阻塞共享保存 worker 控制慢磁盘时序，保留生产按钮、SGF/缩略图/索引写入和 EDT 完成处理。
它确认等待期间按钮禁用、列表与文件不提前更新，释放后才发布成功；韩文等待与完成截图保存在
`target/desktop-smoke/probes/saved-game-save-*/`。该检查验证线程与完成顺序，不是磁盘吞吐基准。

官方最强模型用例通过本地 HTTP 服务返回受控元数据，点击生产窗口的刷新按钮并等待真实异步回调。
它覆盖新增模型和命中已固定模型两种显示，验证当前模型、推荐卡片及配置文件不变；不下载或运行模型。
韩文窗口截图保存在 `target/desktop-smoke/probes/official-strongest/`。

两个搜索输入用例在独立的 zh_CN/native 和 en_US/custom 子 JVM 中，通过真实 Robot 输入覆盖工具栏、
`Ctrl+K`、查询、方向键、Enter、Escape、文本组件所有权和模态窗口边界。引擎进程用例在独立子 JVM 中
通过生产 `EngineManager` 启动受控 Java GTP peer，验证 removed-stone `SNAPSHOT`、真实 MOVE/PASS tail、
当前节点分析、停止、正常退出以及 owned process/reader/临时 SGF 清理。该 peer 的直接本地文件访问只使用
测试专用信任 seam；不证明自动 transport classification 或 remote/WSL/SSH 路径。任一必需用例缺失、
skipped、失败或报错都会使实际 runner 失败；失败摘要仍保留本次已收集的测试、失败、报错和跳过计数。
每个子 JVM 的独立工作目录、配置、应用日志、stdout/stderr、locale（如适用）、阶段、场景结果和设置前后
证据保留于 `target/desktop-smoke/probes/`。
探针默认等待最多 90 秒；超时后分别尝试有界 `jcmd` 栈和截图，再终止所拥有的进程，不依赖 EDT 响应。
诊断不可用会记录失败，不掩盖探针失败。父进程不创建子进程输出读取线程。
B11 原生窗口检查将应用启动与功能验证分开计时：启动最多 120 秒，主窗口显示且初始 EDT
清理完成后，四种缩放下各自的七语言验证再有 120 秒。启动耗尽全部验证预算不属于布局失败；
这不是启动性能 SLA，也不通过预热字体或跳过语言来掩盖慢启动。准备信号只转换一次期限，
重复信号或阶段日志不能延长验证；启动卡住、验证卡住或缺少准备信号仍失败并清理所属进程。
`phases.log` 区分应用启动、准备完成、模型边界和逐语言检查，超时仍保留线程栈与截图。
PDA 测试先观察测试父窗口打开，再显式请求该窗口获得焦点，不依赖窗口管理器自动激活新窗口。
布局检查等待窗口打开；实际键盘输入及错误对话框关闭后的焦点恢复仍验证真实焦点事件。
desktop 的新鲜 XML 单独放在 `target/desktop-smoke/surefire-reports/`；只清除该 lane 的旧报告，保留探针日志。
原 headless `all` / `java` 契约及其报告保持不变；headless Java 报告与 desktop 报告互不替代，
所有调用仍须遵守单 checkout 单 Maven 写入约束。
这证明 Linux/Xvfb 中的生产窗口导航和搜索输入链，不替代 Windows DPI/IME/theme、原生
Windows/macOS 快捷键行为或引擎/GPU 验收。

`engine-process` 单独执行 `scripts/run_local_ci.py` 里 `ENGINE_PROCESS_REQUIRED_TESTS` 的 23 个方法。
它不包含 Robot 输入用例，且将 XML 与探针证据分别写入
`target/engine-process-smoke/surefire-reports/` 和 `target/engine-process-smoke/probes/`，不会消费
`desktop` 或 headless Java 的报告。这 23 个方法必须全部成功；显示缺失、方法缺失、skip、失败或报错均失败。
Linux 本地运行：

```bash
LANG=C.UTF-8 LC_ALL=C.UTF-8 xvfb-run -a -s '-screen 0 1920x1080x24 -nolisten tcp' bash scripts/run_local_ci.sh --profile portable --group engine-process --summary-dir target/local-ci/portable-engine-process
```

Windows 必须在带原生桌面会话的 Windows 主机中运行：

```powershell
pwsh -NoProfile -File scripts/run_local_ci.ps1 -Profile Windows -Group EngineProcess -SummaryDir target/local-ci/windows-engine-process
```

设置 `java.awt.headless=false` 不会替代可用显示；显示不可用时 runner 必须失败，不能以 skip 通过。


Actions 的 `ci.yml` 对所有 PR 执行 `repository-checks` 和 `ci-required`。
`repository-checks` 还执行直接读取文档的元数据/README、Windows 下载指导、
release workflow/checklist identity、macOS signing security 以及 publisher/workflow fixture；
这些模块已移出 portable scripts 组，因此完整 CI 也只执行一次。
只有根目录 Markdown、`docs/` 下 Markdown/reStructuredText，以及 `docs/performance/` 下非执行的 CSV/JSON 测量记录改动可跳过其余执行 job；其他 JSON/CSV 不在例外内。
含代码、资源、配置或未知路径的 PR、merge_group，以及无法确认同一内容已在 PR 中通过的 main push，仍执行
`script-tests`、`windows-script-tests`、`java-linux`、`java17-web`、
`java-windows`、`desktop-smoke`，以及 `engine-process` 的
Linux/Xvfb 与原生 Windows 两个 matrix leg。
Windows 脚本 job 依次运行 `windows/repository` 与 `windows/scripts`，摘要独立上传。
两平台 Java job 保留全量测试、`LoggingProviderSmokeIT`、shaded JAR 和 JaCoCo（报告保留 7 天）；
验证成功但 coverage artifact 缺失仍失败。两者各分 `engine`、`lifecycle-1`、`lifecycle-2` 与 `rest` 四个 matrix leg，artifact 名以 leg 名结尾，
每份 coverage 报告只反映本 leg 的测试。`java-linux` 的 job 日志已有 Maven 列出的失败用例，
失败时另外上传 `java-linux-test-reports-<leg>`（surefire/failsafe 报告，保留 14 天），保留堆栈和用例输出。单独执行的 desktop/races、engine-process、
Java 17、macOS clipboard、Fox、B11、native move-focus 和 `run_acceptance.py` UI/实引擎验收只保留
JUnit/探针证据，不生成或合并 coverage 报告，因此这些 Maven 调用显式设置 `-Djacoco.skip=true`；
TensorRT UI 也沿用这一设置。各组失败时仍尝试上传本组摘要；两个进程 leg 还始终上传
`target/engine-process-smoke` 下的报告、日志和探针证据。

`ci-required` 由 `ci_acceptance.py` 统一核验 repository 及所有选中的执行 job。
repository 及文档消费检查必须成功；只有判定为仅改文档的 PR，或内容已在 PR 中通过的 main push，才允许其余 job 跳过
（条件见[合并策略](CI_MERGE_POLICY.md)）。
失败、取消、必需执行的跳过、缺失或未知结果均不能通过，dependency 列表不一致也失败。
workflow 自身保持无路径过滤，汇总 gate 始终依赖其他所有 job 并使用 `always()`。
macOS runner 经常未分配，所以 `native-clipboard-macos` 不在 CI 里，由 `macos-check.yml` 每天在 main 上运行；
改动 macOS 行为的 PR 在合并前手动运行它，发布前在该提交上确认它成功（见 [CI 合并策略](CI_MERGE_POLICY.md)）。
Native Windows Engine Acceptance 补齐 Maven 依赖缓存，固定 native CPU 引擎仅在精确缓存未命中时构建，每次仍重新 audit、打包并执行原生用例。
发布只接受目标 SHA 在 main 上同一次完整且成功的 `ci.yml` 运行；push CI 跳过了执行 job，或自动合并没有触发
push CI 时，按[合并策略](CI_MERGE_POLICY.md)对同一 SHA 手动运行完整 CI。

该检查是否作为合并条件强制执行，取决于目标仓库的分支保护或 ruleset 设置；仅定义 workflow
不会自动启用分支保护。fork 的设置需要单独确认，不能从上游仓库的保护状态或检查名称推断。

建议采用以下 main 合并策略；这是待仓库维护者单独启用的设置，不会随文档或 workflow 合并自动生效：

- 为 `main` 要求 `ci-required`，检查来源限定为 GitHub Actions；启用合并前与最新 main 同步的严格检查。
- 将规则同时应用于管理员，不配置日常绕过。要求通过 PR 合并；本提案不增加审批人数、签名或线性历史要求。
- 先确认修复后的 PR 在当前 head/测试合并提交上通过，再合并修复并确认该 main SHA 的 push CI 中执行 job 实际成功（不是 `skipped`），然后启用规则。
- 启用前后重新读取 [main 状态](https://api.github.com/repos/22nsuk/KG-next/branches/main) 和
  [ruleset 列表](https://api.github.com/repos/22nsuk/KG-next/rulesets)，在仓库设置和 PR 合并框确认
  目标、检查来源、严格模式和管理员适用范围。权限错误或无法读取不能解释为“没有保护”。
- Fox、B11、Native Windows Engine Acceptance 和 Acceptance integration 通过 workflow_call 接入 CI，不再独立按 PR 路径触发。
  常规文档文本 PR 和内容已在 PR 中通过的 main push 只执行 repository 与汇总 gate；其他变更及 merge_group 全部执行。
  不要将可跳过的执行 job 单独设为必需状态。规则模板、启用与回退步骤见
  [CI 合并策略](CI_MERGE_POLICY.md)。提交模板不会自动启用服务器规则。

2026-10-28 检查 `22nsuk/KG-next` 的 main `23a648d5` 时，`protected=false`，ruleset 列表为空；
这是当时的状态记录，实际启用前必须重查。设置语义参见 GitHub 的
[分支保护说明](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-protected-branches/about-protected-branches)。

回退 workflow 时必须保留实际验证基础组、两个进程 leg 及所需补充检查的 `ci-required`；不能直接回退到
缺少该检查的版本。偶发准备失败先保留失败日志，再重跑失败 job；不能用跳过测试、扩大超时或关闭保护代替定位。
若 workflow 与保护设置确实需要协调变更，先记录原设置、原因和恢复条件，由维护者单独处理。

### Fox Linux 依赖下载

Fox 与基础 CI 共用 `scripts/prefer_ubuntu_apt_mirror.py`，仅在 GitHub-hosted Ubuntu x64 上调整
现有官方镜像的显式优先级，保留 Azure 与 security fallback；不新增源或绕过 APT 校验。
helper 失败时准备步骤直接失败。helper 及其回归测试变更也会触发 Fox 的 Linux/Windows 两个平台检查。

准备日志输出实际 `Acquire::Retries`、HTTP/HTTPS timeout，继承 runner 的下载策略，不另外增加重试循环。
2026-10-28 的托管 runner 配置为重试 1 次、HTTP/HTTPS 超时各 15 秒；以当次日志为准。
通信超时不等于整个下载的总时长，因此 Fox 为准备步骤另设 5 分钟总预算，保留原有 15 分钟 job 上限，
为编译和实际 UI 探针留出时间。包列表、Windows 原生执行和拒绝 skipped 探针的规则均保持不变。

本地预检用于在推送前尽早发现问题，不能代替 GitHub Actions 上的干净 Windows 和
Ubuntu runner，也不能代替 macOS 签名、公证与多平台发布资产审计。

如果你改了打包、引擎路径、首次启动流程、野狐抓谱流程，建议再做对应平台的手工验证。

### Windows Java 停滞取证

`java-windows` 的三个 leg 都使用 `scripts/run_windows_ci_diagnostics.ps1 -Part <leg>` 包裹各自的 Java 检查，
不重试失败用例，也不把抓栈成功视为测试通过。job 上限仍为 30 分钟：第一步记录
27 分钟的绝对截止时间，监督器取它与自身 23 分钟预算的较早值，运行步骤另设
25 分钟上限，为摘要与 artifact 上传留出时间。

测试 JVM 通过 test-scope JUnit listener 逐条刷新 `PLAN_STARTED`、`START`、`FINISH`、
`SKIPPED`、`PLAN_FINISHED` 事件，包含 PID、时间、JUnit unique ID 和用例名称。
只有设置了 `LIZZIE_CI_EVIDENCE_DIR` 才启用；普通本地测试不写取证文件。
监督器仅给受监督进程设置该变量，读取完整 JSONL 行并按 PID 跟踪嵌套测试计划。
存在活动计划时，控制台输出不算测试进展。

默认 120 秒无进展后，保留两次相隔 30 秒的进程/CPU 快照，并对所属 JVM 调用
`JAVA_HOME/bin/jcmd.exe Thread.print -l`，单次最多等待 10 秒。第一次停滞取证不终止
任务，同一段未恢复的停滞不重复抓取；到执行预算前也会尝试取证。截止时终止所属
Windows Job Object，独立写出失败摘要，即使 Python 执行器尚未生成自己的摘要。
命令正常完成则保留退出码；命令退出后仍留有子进程会失败并清理，不误报成功。

Actions 始终尝试上传 `windows-java-diagnostics-<leg>`（保留 14 天），包含：

- `target/ci-diagnostics/summary.json`：退出状态、预算、运行身份及进程清理结果。
- `console.stdout.log`、`console.stderr.log` 和 `junit-<pid>.jsonl`：原始控制台与用例事件。
- `snapshot-<episode>-<1|2>.json` 和成功抓取的 `threads-<episode>-<1|2>-<pid>.txt`。
- `target/surefire-reports`、`target/failsafe-reports` 中已落盘的测试报告。

轮询时控制台只打印最新的 JUnit 事件，表示进展而不是结果。命令失败时，监督器退出前读取这两个目录中
本次运行写入的 `TEST-*.xml`（与 `run_local_ci.py` 判定所用的报告相同），
在 job 日志中列出失败或出错的用例：类名、方法名及异常类型和消息的首行，最多 50 条。
命令启动前先记录已有报告的修改时间和大小；之后仍未变化的报告属于更早的运行，只计数不读取，
无论它在启动前多久写入。
列出的失败用例都是确定的；“没有报告”或“没有失败用例”的结论只在检查完整时给出。
以下任一情况都使检查不完整，日志写明 `JUnit check incomplete`、已读报告数和每项原因：
报告目录无法列出（与目录不存在区分；启动前无法列出时，之后的报告无法与更早的运行区分，不读取）、
报告无法读取（包括超过 1600 万字符的报告），或每读一份报告前检查的 20 秒预算用尽。
检查完整且没有失败用例时，原因在 artifact 的
`console.stdout.log`（编译失败等 Maven 错误）、`console.stderr.log` 和 `summary.json`。
命令未能启动时不读取报告，直接打印错误的首行。

先从 JSONL 找最后启动但未结束的用例，再比较两份线程栈与 CPU 时间。`jcmd` 缺失或
失败会记入快照，仍保留第二份进程快照和其余证据。原始日志没有通用秘密脱敏；
不要让测试输出凭据。runner 丢失、强制取消或磁盘写入失败时，不能保证摘要及上传完成。

本地需要 Windows、PowerShell 7、Python、Maven 和 JDK 21。在干净工作树运行：

```powershell
pwsh -NoProfile -File scripts/run_windows_ci_diagnostics.ps1 -OutputDirectory target/ci-diagnostics-local
```

输出目录必须不存在或为空；再次运行请换新目录，避免混入旧证据。
原生监督器回归检查由 `windows/scripts` 组执行，无需启动 Maven 或 JDK。


## 换行规则

- 仓库中的文本文件统一使用 LF，不受开发者操作系统或 `core.autocrlf` 配置影响。
- 只有 Windows 命令脚本 `.bat`、`.cmd` 在工作区使用 CRLF；PowerShell、Shell、Java、Python、Markdown 和资源文件均使用 LF。
- `.gitattributes` 是 Git 层面的最终规则，`.editorconfig` 用于让常见编辑器在保存时提前遵守规则。
- 日常功能 PR 不要运行全仓 `git add --renormalize .`，也不要混入无关的 `fmt:format` 改写。
- CI 会运行 `python3 scripts/check_line_endings.py`，发现混合换行或错误行尾时直接失败。

## 仓库结构速览

### 代码目录

- `src/main/java/featurecat/lizzie/gui`
  - 主要界面、对话框、窗口、交互逻辑
- `src/main/java/featurecat/lizzie/analysis`
  - 引擎集成、分析流程、远程连接、野狐抓谱相关逻辑
  - 包括 `GetFoxRequest.java` 这类和野狐请求直接相关的实现
- `src/main/java/featurecat/lizzie/rules`
  - 棋盘、落子、SGF / GIB 解析、局面数据结构
- `src/main/java/featurecat/lizzie/util`
  - 常用工具类
- `src/main/java/featurecat/lizzie/theme`
  - 主题相关逻辑

### SGF 异步准备与取消

`SgfReadQueue` 保持一个执行中的请求和一个最新等待请求。新请求取消旧请求的
future，但旧任务真正退出并完成 EDT 收尾后才释放执行槽。SGF 的语法准备、
长属性扫描、压缩摆子范围展开、独立棋谱树生成、分析 token 读取和回退遍历会
协作检查该请求的取消状态；导入设置变化后的重建使用同一个取消来源。

取消通过 `CancellationException` 与无效 SGF 区分，不记录为解析失败，也不发布
部分树。原有同步 API 不读取线程 interrupt，继续使用不取消的准备路径。取消
不保证立即打断阻塞中的文件系统读取、解码或单次 JVM 分配；这些操作返回后，
旧请求不会继续完整的 SGF 准备。`SgfReadQueueTest` 在实际语法处理、树生成及
设置重建中暂停旧请求，再提交新请求，验证旧计算退出后才由同一个 worker 接续。
`SGFPreparationCancellationTest` 另行覆盖长属性、结构转义、摆子范围与分析数据。

### 资源目录

- `src/main/resources/l10n`
  - 多语言文案资源，例如 `DisplayStrings_zh_CN.properties`
- `src/main/resources/assets`
  - 内置资源、工具依赖、辅助素材
- `theme/`
  - 主题资源文件

### 打包与发布相关目录

- `scripts/`
  - 打包脚本、工具脚本
- `runtime/`
  - 打包时用到的运行时内容
- `engines/`
  - 内置引擎相关文件
- `weights/`
  - 默认权重文件
- `dist/`
  - 打包输出相关目录

### 文档与仓库配置

- `docs/`
  - 安装、排错、维护、发布、开发等文档
- `.github/`
  - CI、issue 模板、PR 模板、release 配置
- `assets/`
  - GitHub 项目页使用的视觉素材

## 常见改动从哪里开始

### 1. 改野狐抓谱或 野狐昵称 相关流程

优先看：

- `src/main/java/featurecat/lizzie/analysis/`
- `src/main/java/featurecat/lizzie/gui/`
- `src/main/resources/l10n/`

除了代码本身，还要确认：

- 界面里仍然写的是“野狐昵称 / Fox nickname”
- README 和安装文档没有回到旧的 UID / 用户名说法
- 至少做一轮真实抓谱验证

### 2. 改界面文案、多语言、菜单入口

优先看：

- `src/main/resources/l10n/DisplayStrings*.properties`
- `src/main/java/featurecat/lizzie/gui/`

建议同时确认：

- 中文、英文术语一致
- 用户可见文案提到发布包时，用 `scripts/release_asset_topology.py` 定义的文件名（`KG-next-<date>.<N>-<os>-<arch>-<variant>[-<form>].<ext>`），不再用 #244 之前的 `with-katago`、`without.engine` 等旧包名
- 用户可见文案变化是否需要同步 README 或安装文档

### 3. 改打包、内置引擎、发布资产

优先看：

- `scripts/prepare_bundled_runtime.sh`
- `scripts/prepare_bundled_katago.sh`
- `scripts/package_release.sh`
- `scripts/package_macos_dmg.sh`
- [发布检查清单](RELEASE_CHECKLIST.md)

这类改动通常还要同步：

- `README.md`
- `docs/PACKAGES.md`
- `docs/TESTED_PLATFORMS.md`
- GitHub Releases 说明

## 当前打包脚本分工

- `scripts/prepare_bundled_runtime.sh`
  - 准备带运行时的整合包内容
- `scripts/prepare_bundled_katago.sh`
  - 准备内置 KataGo 和默认权重
- `scripts/package_release.sh`
  - 生成 Windows / Linux / 进阶 zip 包
- `scripts/package_macos_dmg.sh`
  - 生成 macOS `.dmg`
- `scripts/validate_release_assets.sh`
  - 检查 `dist/release/` 里是否只剩普通用户应该看到的主资产
- `scripts/check_markdown_links.py`
  - 检查本地 Markdown 链接是否失效

## 提交前建议再看一眼

- 用户主链路有没有被影响：安装、启动、野狐昵称抓谱、分析
- 文案有没有回到旧的 UID / 用户名说法
- 发布包名、README、文档是否仍然一致
- 如果改了打包流程，是否补了对应说明和验证记录
- 如果改了界面，是否应该补截图

## 建议搭配阅读

- [贡献指南](../CONTRIBUTING.md)
- [维护说明](MAINTENANCE.md)
- [发布检查清单](RELEASE_CHECKLIST.md)
- [发布包说明](PACKAGES.md)
- [已验证平台](TESTED_PLATFORMS.md)

### macOS 原生剪贴板必需检查

在真实 macOS 主机运行：

```sh
python3 scripts/run_local_ci.py --profile portable --group native-clipboard --require-clean
```

此组保留 `SgfCopyDesktopTest` 与 `ClipboardCopyTest` 全类选择，要求声明用例成功执行；
缺失、skip、failure/error 均失败。实际运行拒绝非 macOS 主机；其他平台可用 `--dry-run`
检查命令，但不能据此报告原生验证成功。JUnit/probe 位于 `target/native-clipboard/`。
所有 Java 组的报告汇总都独立拒绝失败/错误，不仅依赖 Maven 的退出码。
