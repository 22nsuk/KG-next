# 发布检查清单

> **KG-next 适用范围：** 本清单继承自上游 LizzieYzy Next（`wimi321/lizzieyzy-next`）。
> KG-next 的发布方式是：三个平台构建工作流把成品上传到 draft，维护者再手写韩文发布说明并手工公开。
> 具体步骤见下面的“KG-next 发布流程”。
> 上游的预发布器、六语发布说明生成器、R2 正式版晋升、测试频道指针、引擎归档传输和百度网盘镜像都不适用于 KG-next，
> 相关工作流、脚本和文档已从本仓库删除。KG-next 的安装包只通过 GitHub Releases 发布，不使用 `goagent.top` 下载入口。

## KG-next 发布流程

`next-2026-12-07.2` 按这个流程发布，是第一个由下列工作流构建的 KG-next 版本。
更早的 KG-next 版本是本地组装的 Windows CUDA 12 单包，同样是手工公开的。
2026-12-07 核对时，仓库的 Actions Secrets、environment 和 variable 都是 0 个。

下面的命令不写具体的 tag，而是使用第 1 步设定的 shell 变量 `TAG` 和 `DATE`，所以要在同一个 shell 里执行。
命令里写成 `${TAG:?}`、`${DATE:?}`：变量没有设定或为空时，shell 直接报错，不执行这条命令。
这层保护不能省：`gh release view` 不带 tag 时会读取当前的 Latest release，`gh workflow run` 的 `--ref` 为空时会使用默认分支。

### 1. 发布前

- 发布提交已经合并到 `main`。
- 查看该提交的 main CI。如果有失败，先区分是代码问题，还是 runner 未分配、Maven Central 429 这类环境原因，再决定是否发布。
  - main CI 通常不会重复 PR 已经测试过的内容：`java-linux` 等执行 job 显示为 `skipped`，但运行整体仍显示成功。
    自动合并后则没有 main CI。这两种情况都不能作为发布依据，只能在该提交仍为 main 顶端时按[同一提交的完整 CI 步骤](CI_MERGE_POLICY.md)
    手动运行 `ci.yml`，并确认执行 job 实际成功而不是 `skipped`。核对本仓库该次运行的分支、完整 SHA、整体成功以及 `ci-required` 成功。不能用 PR、其他提交或单独的手动任务代替；证据缺失时不要发布。
- `native-clipboard-macos` 必须在该提交上成功。它不在 CI 里，由 `macos-check.yml`（macOS Check）每天在 `main` 上运行，
  所以在这里确认（见 [CI 合并策略](CI_MERGE_POLICY.md)）。用下面的命令查看该提交的结果；
  job 被跳过的运行整体也显示成功，所以要看 job 本身：

  ```bash
  gh api "repos/22nsuk/KG-next/commits/<完整提交 SHA>/check-runs?check_name=native-clipboard-macos&filter=all&per_page=100" \
    --paginate --jq '.check_runs[] | [.conclusion, .html_url] | @tsv'
  ```

  没有 `success` 时，在该提交仍为 main 顶端时运行 `gh workflow run macos-check.yml --repo 22nsuk/KG-next --ref main`，
  否则在第 2 步推送 tag 之后用 `--ref "${TAG:?}"` 运行。如果 runner 未分配、job 被取消，
  用 `gh run rerun <run-id> --failed` 重跑，成功后再公开。
- 选好构建时间。macOS arm64 runner 在韩国时间工作日 18:00 到次日 9:00 经常分配不到，工作日 9:00–18:00 较少，周末很少
  （2026 年 12 月的未分配比例分别为 77%、22%、1%）。`next-2026-12-16.2` 和 `next-2026-12-23.2` 因此没有 macOS DMG。
  尽量在工作日白天或周末开始第 4 步。
- 确定 tag `next-<date>.<n>`。`<date>` 是 `YYYY-MM-DD`，`<n>` 是从 1 开始、没有前导零的整数。
  `validate_release_workflow_identity.py` 会检查这个格式和日期。已经用过的编号不再使用。
- 在之后执行命令的 shell 里设定 tag。只改第一行；`DATE` 从 `TAG` 中取出，两者不会对不上：

  ```bash
  TAG=next-<YYYY-MM-DD>.<n>
  DATE="${TAG#next-}"
  DATE="${DATE%.*}"
  ```

- 对照下面的“四、构建前检查”。

### 2. 推送轻量 tag

```bash
git tag "${TAG:?}" <完整提交 SHA>
git push origin "refs/tags/${TAG:?}"
```

- 只能用轻量 tag。守卫脚本要求 `git/ref/tags/<tag>` 直接指向 commit 对象，所以附注 tag 会被拒绝。
- 要先推送 tag，再创建 draft，因为 draft release 在公开之前不会创建 tag。

### 3. 创建 draft

```bash
gh release create "${TAG:?}" --repo 22nsuk/KG-next \
  --draft --prerelease --verify-tag --target <完整提交 SHA> \
  --title "KG-next ${TAG:?}"
```

- `--target` 必须是 40 位完整 SHA，不能写 `main`。守卫要求 draft 的 `target_commitish` 与 tag 指向的提交完全相同。
- `--verify-tag` 让命令在远端没有这个 tag 时直接失败，而不是在别的提交上新建 tag。
- draft 先保持 pre-release。是否以正式版公开，到第 8 步再决定。
- 同一个 tag 只能对应一个 release，否则守卫会失败。

### 4. 运行三个构建工作流

```bash
for wf in build-windows-release.yml build-linux-release.yml build-macos-arm64-release.yml; do
  gh workflow run "$wf" --repo 22nsuk/KG-next --ref "${TAG:?}" \
    -f date_tag="${DATE:?}" -f release_tag="${TAG:?}" -f release_prerelease=true
done
```

- `--ref` 必须是这个 tag。工作流使用的是 tag 提交上的工作流文件、composite action 和 `pom.xml`。
- `release_prerelease` 必须等于 draft 当前的 pre-release 状态。构建和上传结束之前，不要改动 draft 的状态。
- 每个工作流都会运行两次 `validate_release_workflow_identity.py --require-draft`：一次在构建开始时，一次在上传之前。
  下面任何一项不符都会失败：
  - tag 格式与日期
  - 轻量 tag 指向的提交
  - 该 tag 只有一个 release，而且它是 draft
  - `target_commitish`
  - pre-release 状态
  - `github.ref` 等于 `refs/tags/<tag>`
  - `github.sha` 等于 tag 指向的提交
- 可以在本地用同一个脚本预检：

  ```bash
  GITHUB_TOKEN="$(gh auth token)" python3 scripts/validate_release_workflow_identity.py \
    --date-tag "${DATE:?}" --release-tag "${TAG:?}" --prerelease true \
    --repository 22nsuk/KG-next --target-sha <完整提交 SHA> \
    --github-ref "refs/tags/${TAG:?}" --require-draft
  ```

- 三个工作流一共上传 24 个资产：Windows 20 个，Linux 3 个，macOS 1 个。
  清单见“二、当前 fail-closed 公开资产集合”。Windows 在独立 job 中上传，见“Windows 成品上传恢复”。

### 5. 失败与重跑

- 只有瞬时失败，才在原来的 run 上使用“Re-run failed jobs”（`gh run rerun <run-id> --failed`）。瞬时失败包括：
  - runner 未分配，job 被取消
  - Maven Central 429
  - 网络或 GitHub API 暂时出错
- macOS 构建因 runner 未分配被取消时，保持 draft，隔一段时间再重跑。公开之后不能再补传 DMG：
  工作流用 `--require-draft` 检查，release 不是 draft 就会失败。
- 不要重跑已经成功的 job。
- 如果失败原因在代码、工作流或脚本里，用同一个 tag 重跑也修不好，因为工作流读取的是 tag 提交上的文件。这时：
  1. 先把修复合并到 `main`。
  2. 在新的提交上使用下一个编号，从第 2 步重新开始。
- 不要把旧 tag 移到新提交上。守卫把 tag、`target_commitish` 和 `github.sha` 绑在同一个提交上。
- 例子：`next-2026-12-07.1` 的 Windows 包超过了脚本当时自带的 2,000,000,000 字节上限。
  #238 修复之后，用 `next-2026-12-07.2` 重新发布。
- 旧编号的 tag 和 draft 都保留，不删除、不复用，也不覆盖里面的资产。要删除，需要维护者确认。

### 6. 核对 draft

- 24 个资产齐全，`state` 都是 `uploaded`，文件名带同一个 `KG-next-<date>.<N>-` 前缀（release tag 去掉 `next-`）。
- 每个文件都必须小于 GitHub Release 的单文件上限 2 GiB。
  - `scripts/package_windows_exe.sh` 中 `MAX_RELEASE_ASSET_BYTES` 的默认值是 2,147,483,647 字节（2^31−1）。
    超过上限时，脚本先列出所有超限文件，然后失败。
  - `scripts/package_runtime_tools.py` 对超过 1,900 MiB 的发布资产只输出 warning。
  - `next-2026-12-07.2` 的 NVIDIA `installer.exe` 和 `portable.zip` 都约为 2.01 GB，已经超过 warning 线，距离上限还剩约 132 MiB。
  - 超过上限时，必须缩小包的内容，不能改成分卷，检查脚本的报错也是这样要求的。TensorRT 离线包本来就是固定的分卷格式。
- 关于签名：
  - Windows 工作流没有代码签名步骤。
  - macOS 签名步骤在没有 Apple Developer Secrets 时会跳过 Developer ID 签名和公证，而本仓库没有这些 Secrets。
    打包脚本仍会给 macOS 应用做临时（ad-hoc）签名。
  - 所以 Windows 可执行文件没有代码签名，macOS 应用没有 Apple Developer ID 签名和公证。发布说明里要写明这一点。
- 关于运行检查：
  - 只有 Windows 工作流会启动应用做 smoke 检查。NVIDIA 包在没有 GPU 的 runner 上只检查到 launcher。
  - Linux 和 macOS 工作流不启动应用。
  - 三个工作流都不在真实 GPU 上运行。是否做了实机检查，要在发布说明里写清楚。

### 7. 写发布说明

- 发布说明用韩文写在文件里，结构见“六、发布说明怎么写”。
- “다운로드”的表用脚本生成，不手写文件名：

  ```bash
  python3 scripts/release_asset_topology.py notes-table --language ko --release-tag "${TAG:?}"
  ```

  - 每个资产一行。哪些资产进表、按什么顺序，由 `scripts/release_asset_topology.py` 里资产的 `notes_table` 决定；
    TensorRT 分卷的 README、manifest 和 SHA-256 文件不单独成行。
  - 表以生成结果为准。要改某一行的说明，改同一文件里的标签后重新生成，不要只改发布说明。
- 写入正文之前，先查出这个 draft 的 release id，再按这个 id 写入。只有 release 仍是 draft 时才会得到 id：

  ```bash
  RELEASE_ID="$(gh release view "${TAG:?}" --repo 22nsuk/KG-next \
    --json databaseId,isDraft --jq 'select(.isDraft) | .databaseId')"
  echo "draft release id: ${RELEASE_ID:?${TAG} 的 release 不是 draft，停止}"
  gh api -X PATCH "repos/22nsuk/KG-next/releases/${RELEASE_ID:?}" \
    -f tag_name="${TAG:?}" -F body=@<说明文件>
  ```

  - 第二行报错就停止。release 已经公开、不存在或查询失败时，`RELEASE_ID` 都是空的，
    写入命令也会因 `${RELEASE_ID:?}` 停下，不会改动已经公开的 release。
  - `${TAG:?}` 只拦得住空值。shell 里可能还留着上一次发布的旧 tag，所以停下后不要换用别的 id 继续，
    先确认 `TAG` 是第 1 步设的新标签，而且第 3 步建的 draft 还在。
  - 按 id 写入，写入的就是刚刚确认为 draft 的那个 release。`-F body=@<说明文件>` 把文件内容原样作为正文。
  - 每次 PATCH 这个 draft 都要同时发送 `-f tag_name="${TAG:?}"`，第 8 步的两条公开命令也一样。
    发布 `next-2026-12-16.2` 时，只发送正文的 PATCH 让 draft 的 `tag_name` 变成了 `untagged-…`。
    仓库里的 tag 本身没有变，但 `gh release view "${TAG:?}"` 从此找不到这个 draft，第 8 步的查询会停下。
    GitHub REST 文档的 “Update a release” 没有说明这个行为，所以不要省略这个字段。
  - 写入后按 id 读回：正文与文件逐字节相同，`tag_name` 仍是 `TAG` 的值。
    如果 `tag_name` 已经变成 `untagged-…`，用同一个 `RELEASE_ID` 再发一次只带 `-f tag_name="${TAG:?}"` 的 PATCH 改回，
    然后再读回核对。`next-2026-12-16.2` 就是这样改回的，正文和资产都没有变。

### 8. 公开

- 公开前，由维护者确认两件事：
  - 发布说明全文
  - 以 pre-release 还是以正式版（Latest）公开
- 公开前再查一次这个 draft 的 release id（命令与第 7 步相同）。只有 release 仍是 draft 时才会得到 id：

  ```bash
  RELEASE_ID="$(gh release view "${TAG:?}" --repo 22nsuk/KG-next \
    --json databaseId,isDraft --jq 'select(.isDraft) | .databaseId')"
  echo "draft release id: ${RELEASE_ID:?${TAG} 的 release 不是 draft，停止}"
  ```

  - 第二行报错就停止。`TAG` 指向已经公开的 release 时，`RELEASE_ID` 是空的。
    下面的 PATCH 也会因 `${RELEASE_ID:?}` 停下，不会把旧 release 改成 Latest。
  - 不要换用别的 id 继续。先确认 `TAG` 是第 1 步设的新标签，而且第 3 步建的 draft 还在。
  - 构建工作流的 `--require-draft` 检查只管工作流本身，不管这里手动执行的命令。

- 下面两条公开命令都同时发送 `-f tag_name="${TAG:?}"`，原因见第 7 步。`next-2026-12-16.2` 也是这样公开的。

- 公开为 pre-release：

  ```bash
  gh api -X PATCH "repos/22nsuk/KG-next/releases/${RELEASE_ID:?}" \
    -f tag_name="${TAG:?}" -F draft=false
  ```

- 公开为正式版并设为 Latest：

  ```bash
  gh api -X PATCH "repos/22nsuk/KG-next/releases/${RELEASE_ID:?}" \
    -f tag_name="${TAG:?}" -F draft=false -F prerelease=false -f make_latest=true
  ```

- KG-next 没有 R2 晋升这一步。
  应用内的“更新”只在用户确认后打开 releases 页面（`WindowsUpdateController.forkReleasesUri()`），不读取更新清单。
  所以公开之后，也没有频道或更新清单要处理。
- 上一个正式版不需要改动。
- 公开后确认：
  - 如果是正式版，`releases/latest` 指向新 tag。
  - tag 仍然是指向同一提交的轻量 tag，release 的 `tag_name` 也仍是这个 tag。
  - 资产的名称、大小和 digest 与公开前一致。
  - release 正文与说明文件一致。
  - 没有新的工作流运行。目前 `main` 上没有由 `release` 事件触发的工作流。

## Windows 成品上传恢复

Windows 构建、依赖审计、启动与升级测试通过后，将同一批成品和构建摘要保留为
当前 Actions run 的不可覆盖 artifact，保留时间为 1 天。独立 Ubuntu 上传 job
下载后核对原始 tag、提交、run、构建 attempt、文件集合、长度和 SHA-256，再上传
到 Draft。上传失败时仅使用“Re-run failed jobs”，不重跑已经成功的构建 job。
重传仍使用原始成品，只为当前上传 attempt 生成新的摘要证明，不改变已完成文件。
临时 artifact 会占用 Actions 存储，满 1 天自动过期；过期后不能声称原成品可恢复，
必须建立新编号候选，不重建覆盖旧版本资产。正式频道和 R2 不参与此临时留存。

这份清单面向维护者，目标是让每次发版都尽量稳定、可复用，而且从用户视角看起来足够清楚。

## 一、发版前先确认目标

每次发版至少要做到这四件事：

- 用户进入 release 页面后，第一眼就知道该下载哪个包
- 内置引擎包（`cpu`、`opencl`、`nvidia-cuda12` 等）尽量开箱即用
- 野狐棋谱同步仍然可用，而且明确写成“野狐昵称”
- 普通 Windows 包支持“智能优化”的信息要写清楚
- NVIDIA Windows 包“首次自动准备官方运行库”的信息要写清楚
- RTX 20/30/40/50 用户要能明确看到统一 CUDA 12.8 包；RTX 40/50 默认推荐 CUDA，TensorRT 是 RTX 30 系及以下的可选项，离线分卷不是默认推荐
- B11 默认权重的棋力优势与搜索速度取舍必须在发布说明中显著可见，B10 切换入口要写清楚
- README、安装文档、发布页文案、真实资产名保持一致
- 软件内“关于”、主窗口标题、安装包启动参数、GitHub release 标题必须显示同一个 release tag，不能停在 `1.0.0`，也不要再把 `1.0.0-` 作为公开 tag 前缀
- 程序窗口图标、安装包图标、README 展示图标不要混成两套

### ReadBoard 3.2.0

- Windows 完整包使用固定的 `readboard-webview2-v3.2.0.zip` 及 SHA-256；打包器和成品检查共用 `scripts/validate_readboard_bundle.py`，确认 WebView 页面、四语言、字体/许可、OpenCV、.NET 和 WebView2 Loader 齐全，并读取 PE 的实际应用 manifest 验证 `asInvoker`，不修改 exe。
- Windows `-ProbeBoardSync` 验收须收到 `ready`，再确认 `version: 220430`，最后发送 `quit`、关闭宿主 stdin 并确认退出码为 0；命令使用无 BOM 的 UTF-8，并在 PowerShell 7 和 Windows PowerShell 5.1 下验证。只看到进程存活不能通过。`220430` 是协议版本，`3.2.0` 是发布版本；这个检查不证明 WebView 页面已完成渲染。
- 3.2.0 实测在 `quit` 后保持 stdin 打开时可能因 `PipeTransport.ReadMessages` 的 `OperationCanceledException` 以代码 1 退出。不得将代码 1 放宽为成功。管道 smoke 验证的是 `quit` 加 EOF 的完整会话结束；发布前仍须通过实际 KG-next 关闭/更新流程复测，并检查 `%LOCALAPPDATA%/LizzieYzyNext/ReadBoard/logs/crash.log`，不能用此 smoke 代替 Java 调用方的退出验收。
- 发布前在 Windows 10 1809+ / Windows 11 实机检查 WebView2 已安装时的窗口、韩文、同步、迷你模式和退出；缺失或低于 123.0.2420.47 时应出现官方安装/更新与重试提示。离线机器需预装 Evergreen Runtime。
- 分别检查 3.0.6 的新完整包迁移（关闭两程序后备份/恢复三个配置文件）与支持 WebView2 托管更新版本的退出后设置保留；3.0.6 的内置更新器只能转到手动下载，`windows-x64-app-update.zip` 不升级 ReadBoard。Linux 上的文件/协议 fixture 不能代替这项 Windows 实机验收。

## 二、当前 fail-closed 公开资产集合

三个平台构建工作流只把成品上传到已有的 draft，不会公开 release。三个工作流全部成功、下面的强制资产
全部齐全之后，维护者才按“KG-next 发布流程”第 8 步手工公开。任何一项缺失都必须保持 draft。

三个平台统一使用 `scripts/upload_release_assets.py` 按固定资产清单逐文件上传，单次超时
15 分钟、每个文件最多 4 次尝试。GitHub 返回 HTTP 500 或响应丢失时，先重新读取文件状态：
大小和 SHA-256 一致的完整资产直接复用；只清理同一 Draft 中的失败 `starter` 记录。
完整文件摘要不一致时立即失败，禁止 `--clobber` 覆盖；每次写操作前重新核验 tag、提交和
Draft 身份。上传步骤整体超过 90 分钟也必须失败，不能跳过资产或手工提前公开。

如果失败后需要重新构建会改变字节的成品，应使用新版本号，保留原 tag 与已完成的资产。

每个资产都必须小于 GitHub Release 的单文件上限 2 GiB。Windows 打包脚本的检查见
“KG-next 发布流程”第 6 步；超过上限的资产必须瘦身，不能拆分。

所有公开文件都使用 `KG-next-<date>.<N>-` 前缀，`<date>.<N>` 是 release tag 去掉 `next-` 的部分，例如
`next-2026-08-19.1` 的 `KG-next-2026-08-19.1-windows-x64-opencl-portable.zip`。文件名的唯一定义在
`scripts/release_asset_topology.py`。当前强制公开集合是：

- `windows-x64-opencl-portable.zip`
- `windows-x64-opencl-installer.exe`
- `windows-x64-cpu-portable.zip`
- `windows-x64-cpu-installer.exe`
- `windows-x64-nvidia-cuda12-portable.zip`
- `windows-x64-nvidia-cuda12-installer.exe`
- `windows-x64-nvidia-cuda13-portable.zip`
- `windows-x64-without-engine-portable.zip`
- `windows-x64-without-engine-installer.exe`
- `windows-x64-experimental-openvino-portable.zip`
- `windows-x64-experimental-rocm-gfx103x-portable.zip`
- `windows-x64-experimental-rocm-gfx110x-portable.zip`
- `windows-x64-experimental-rocm-gfx1151-portable.zip`
- `windows-x64-experimental-rocm-gfx120x-portable.zip`
- `windows-x64-app-update.zip`
- `windows-x64-nvidia-tensorrt-portable.7z.001`
- `windows-x64-nvidia-tensorrt-portable.7z.002`
- `windows-x64-nvidia-tensorrt-portable.README.txt`
- `windows-x64-nvidia-tensorrt-portable.manifest.json`
- `windows-x64-nvidia-tensorrt-portable.sha256.txt`
- `macos-arm64-metal.dmg`
- `linux-x64-cpu.zip`
- `linux-x64-opencl.zip`
- `linux-x64-nvidia-cuda12.zip`

这里的“强制公开”不等于“普通用户默认推荐”。TensorRT 分卷只面向需要离线预装的
用户，普通用户仍应从软件内按需安装；实验后端也必须明确标注未覆盖全部真实硬件。但在当前 fail-closed 发布链路中，分卷及其 README、
manifest、SHA-256 文件仍是缺一不可的强制资产。

`windows64-install.txt`、`mac-apple-silicon-install.txt` 等安装说明
属于构建元数据，不在当前 GitHub Release 公开上传白名单中，不要把它们写成公开资产。

不再建议重新上传的旧思路：

- `next-2026-12-07.2` 及更早使用的 `<date>-windows64.…`、`<date>-linux64.…`、`<date>-mac-apple-silicon.…` 文件名
- `windows64.with-katago.zip`
- `windows64.without.engine.zip`
- `windows32.without.engine.zip`
- `mac-intel.with-katago.dmg`（Intel Mac DMG 已退出发布，构建工作流不再生成或上传）
- `Macosx.amd64.Linux.amd64.without.engine.zip`
- macOS `.app.zip`
- 含义模糊的 `other-systems` 旧包

## 三、关键脚本和工作流

KG-next 发版链路主要依赖：

- `scripts/prepare_bundled_runtime.sh`
- `scripts/prepare_bundled_katago.sh`
- `scripts/generate_app_icons.py`
- `scripts/package_release.sh`
- `scripts/package_macos_dmg.sh`
- `scripts/macos_katago_bundle.py`
- `scripts/package_windows_exe.sh`
- `scripts/validate_release_assets.sh`
- `scripts/validate_release_workflow_identity.py`
- `scripts/upload_release_assets.py`
- `scripts/release_asset_topology.py`

GitHub Actions：

- `.github/workflows/build-windows-release.yml`
- `.github/workflows/build-linux-release.yml`
- `.github/workflows/build-macos-arm64-release.yml`

平台成品验收直接消费由上述正式发布构建工作流或打包负责人产出的最终资产与构建端 `release-asset-provenance.json`，不另设独立的候选打包工作流。资产下载后必须在原生消费主机本地重新执行 `release_asset_provenance.py verify-candidate` 生成本机 `candidate.json`，不能把构建端生成的路径记录直接用于启动。完整交接说明、状态语义与批量记录校验见[专项验收契约](SPECIALIZED_ACCEPTANCE.md#成品交接与验收)。

## 四、构建前检查

发版前至少确认：

- `README.md` 和 `README_EN.md` 的包名与计划上传的文件完全一致
- 安装文档里的 Windows 主路径仍然是 `portable.zip`
- 如果提供 NVIDIA 极速包，要同时核对 `nvidia-cuda12-installer.exe` 和 `nvidia-cuda12-portable.zip`
- 必须核对 `nvidia-cuda13-portable.zip`：引擎与 CUDA 13.2 + cuDNN 9.24 运行库配套，只有便携包，没有安装器
- 必须确认不再生成 `nvidia50.cuda.*`，`nvidia-cuda12-*` 包内为 CUDA 12.8 + cuDNN 9.8，并在发布说明里写清 TensorRT 是 RTX 30 系及以下的可选项；离线分卷仍是当前发布链路的强制资产
- 必须核对 5 个 `windows-x64-experimental-*-portable.zip`，其中 ROCm 包的架构目录和完整 `rocblas` / `hipblaslt` 数据不能被扁平化或漏包
- 如果提供 OpenCL 包，要同时核对 `opencl-installer.exe` 和 `opencl-portable.zip`
- 如果提供 Windows 无引擎包，要同时核对 `without-engine-installer.exe` 和 `without-engine-portable.zip`
- 必须核对 `windows-x64-app-update.zip`：内部清单的 tag、日期、文件集合、大小和 SHA-256 必须与本次构建一致；不得包含旧 updater 的根目录 jar 别名，也不发布指向上游程序的 v1 更新清单
- Linux 必须同时核对 `linux-x64-cpu.zip`、`linux-x64-opencl.zip` 和 `linux-x64-nvidia-cuda12.zip`
- 界面里仍然写的是 `野狐棋谱（输入野狐昵称获取）`
- 发布说明里要明确写“普通 Windows 包也支持智能优化”
- 发布说明里要明确写“NVIDIA 包首次会自动准备官方运行库”
- `src/main/resources/assets/logo.png`、`packaging/icons/app-icon.ico`、`packaging/icons/app-icon.icns` 代表的是同一套当前图标
- `weights/default.bin.gz` 存在
- `engines/katago/` 下目标平台文件完整
- macOS 内置 KataGo 不得引用 `/opt/homebrew`、`/usr/local` 或未解析的 `@rpath`；`macos_katago_bundle.py audit` 必须能直接运行引擎
- 如需 bundled Java，对应 `runtime/` 目录仍然存在
- 发版 tag 已确定，例如 `next-2026-04-24.2`；构建脚本最后一个参数必须传这个 tag

## 五、建议构建顺序

### 1. 构建主程序

```bash
./mvnw -DskipTests package
```

### 2. 准备 bundled runtime

如果本次 Linux 主包需要带 Java：

```bash
./scripts/prepare_bundled_runtime.sh
```

### 3. 同步程序图标

```bash
python3 scripts/generate_app_icons.py
```

### 4. 准备 bundled KataGo

```bash
./scripts/prepare_bundled_katago.sh
```

当前默认如下。这些值来自 `src/main/resources/katago-assets.json`；两者不一致时以目录为准，并更新本节。

- KataGo 版本输出：Windows NVIDIA 的 2 个是 `v1.19.0`（这两个资产自己的 `katagoVersion`），其余内置引擎是 `v1.18.2`（目录的 `katagoVersion`）。Windows 工作流用 `audit_katago_binary_version.py` 按每个二进制所属资产的版本（`katago_asset_catalog.py asset-version`）核对。
- 引擎来源：目录中的 15 个引擎归档只能来自下面两处，不得混用其他来源。
  - 13 个来自官方已合并提交 `47aadc08518b3e121f22539796c911002f699584` 的项目自编译产物，归档在 `wimi321/lizzieyzy-next` 的 release `next-2026-10-01.1`。
  - Windows NVIDIA 的 2 个（`windows-nvidia`、`windows-nvidia-cuda13`）来自 `22nsuk/KataGo` 的提交 `c30ddaf3d426056ebe10f26708a615c96ed75ba4`，归档在该仓库的 release `kg-next-c30ddaf3d426`。
  - `scripts/katago_asset_catalog.py` 只允许这两个目标（`CUSTOM_CUDA_TARGETS`）改用 `22nsuk/KataGo`，release tag 必须是 `kg-next-<提交前 12 位>`，并写明引擎报告的版本（`katagoVersion`，由 `pin_custom_cuda_assets.py` 从归档的 `versionOutput` 读取）。
- 默认模型：`kata1-tf3-b11c768-s12652M-d6659M.bin.gz`
- 默认模型 SHA-256：`cd572caa3b23b68dc3c13ca516642855e600e8c43679b30c3a791db6e31be6a5`
- 默认模型大小：`262,042,114` 字节；架构：`transformer`；最低 KataGo：`1.17.0`
- Windows NVIDIA 包：上述 `22nsuk/KataGo` 提交的 CUDA 12.8 引擎（目录的 `runtimeProfile` 为 `cuda12.8-cudnn9`），运行库是 CUDA 12.8 + cuDNN 9.8.0。
- Windows NVIDIA CUDA 13 可选包 `windows-x64-nvidia-cuda13-portable.zip`：
  - 同一提交的 CUDA 13.2 引擎（`cuda13.2-cudnn9.24`），自带 CUDA 13.2 + cuDNN 9.24 运行库。
  - 只提供便携包，需要支持 CUDA 13.2 的 NVIDIA 驱动。普通 NVIDIA 包仍是主推荐。
- Linux NVIDIA 包：自编译 CUDA `12.1` 引擎，必须通过既有 ABI 上限与 Ubuntu 22.04/24.04 加载审计
- Windows TensorRT：不内嵌到普通 Windows 主推荐包；按需安装使用 `47aadc08` 自编译的 `trt10.9.0-cuda12.8` 引擎，运行库不变。RTX 40/50 优先使用 CUDA；TensorRT 是 RTX 30 系及以下（RTX 20、GTX 16、RTX 30）的可选项。每次发布仍强制生成离线 TensorRT 分卷及其 README、manifest、SHA-256 文件，缺少任一项不能公开
- Windows 实验后端：OpenVINO、ROCm `gfx103x/gfx110x/gfx1151/gfx120x` 只提供便携包；DirectML 不提供包，只能在软件内安装；没有对应硬件时只能标记构建验证，不能冒充真机通过
- `windows-x64-app-update.zip` 必须确认不含 `engines/`、`weights/`、NVIDIA runtime 或 TensorRT

### 5. 构建 Windows 安装器和便携包

以下三个平台的命令使用“KG-next 发布流程”第 1 步设定的 `TAG` 和 `DATE`，执行前先在同一个 shell 里设定。

```bash
./scripts/package_windows_exe.sh "${DATE:?}" 1.0.0 target/lizzie-yzy2.5.3-shaded.jar "${TAG:?}"
bash ./scripts/validate_release_assets.sh windows dist/release "${DATE:?}" "${TAG:?}"
```

### 6. 构建 Linux 主整合包

```bash
./scripts/package_release.sh "${DATE:?}" target/lizzie-yzy2.5.3-shaded.jar "${TAG:?}"
bash ./scripts/validate_release_assets.sh linux dist/release "${DATE:?}" "${TAG:?}"
```

如果确实需要历史兼容 zip，额外显式打开：

```bash
LEGACY_WINDOWS32_ZIP=1 LEGACY_OTHER_SYSTEMS_ZIP=1 ./scripts/package_release.sh "${DATE:?}" target/lizzie-yzy2.5.3-shaded.jar "${TAG:?}"
```

### 7. 构建 macOS dmg

在 Apple Silicon 机器上运行。打包脚本在 Intel（x86_64）主机上直接退出，KG-next 不再构建 Intel Mac DMG：

```bash
./scripts/package_macos_dmg.sh "${DATE:?}" 1.0.0 target/lizzie-yzy2.5.3-shaded.jar "${TAG:?}"
bash ./scripts/validate_release_assets.sh mac-arm64 dist/release "${DATE:?}" "${TAG:?}"
```

macOS 校验不是只看 DMG 布局：打包脚本会在 App image 中运行内置 KataGo，
`validate_release_assets.sh` 还会挂载最终 DMG，再检查一次动态库闭包并运行
`katago version`。DMG 布局校验还必须确认 Applications 链接、800×500 与
1600×1000 两档安装背景、芯片标识、卷名、Finder 元数据以及由 release tag 生成的唯一
`CFBundleVersion` 完整。每次发布都必须递增 bundle 版本，避免 Spotlight 的“应用”
视图继续引用旧 DMG 中的同名 App。任一步失败都不能上传该资产。

上传前需要在真实 Mac 上打开最终签名 DMG 截图复核：App 和 Applications 图标必须分别位于
左右卡片，箭头、双语安装说明和芯片标识完整显示；完成拖拽并弹出 DMG 后，只从
`/Applications/KG-next.app` 启动一次。

### 8. 发布说明

KG-next 的发布说明手写，写入方式见“KG-next 发布流程”第 7 步。

## 六、发布说明怎么写

KG-next 的发布说明只用韩文，由维护者手写，不使用上游的发布说明生成器；只有“다운로드”的表用第 7 步的命令生成。以 `next-2026-12-07.2` 为例，结构如下：

1. 标题 `# KG-next <tag>`。第一段给出上一个正式版的链接，以及这次包含的 PR 范围。
2. “업그레이드 전에”：
   - 与上一版本相比，包的组成有什么不同
   - 解压到新文件夹；覆盖安装前先备份 `user-data`
   - 每个包里的引擎来自哪里（KataGo 포크 엔진，或上游源码构建）
   - Windows 可执行文件没有代码签名，macOS 应用没有 Apple Developer ID 签名和公证
3. “다운로드”：放第 7 步生成的表，每个资产一行，写适用的硬件和带日期的完整文件名。
   - Windows 主推荐 `-portable.zip`，macOS 下载 `macos-arm64-metal.dmg`，Linux 下载 `linux-x64-cpu.zip`。
   - 在表下面写明默认模型的名字，以及已经退出发布的平台。
4. “주요 변경”：按主题分组，每一项注明 PR 编号。
5. “검증과 출처”：
   - 发布的目标提交
   - 没有公开的旧编号，以及不公开的原因
   - PR CI、发布提交的完整 main CI（执行 job 未跳过）和三个构建 run 的链接
   - 做了哪些检查、没做哪些检查（例如实机 GPU）
   - SHA-256 可以在 GitHub 资产的 digest 中查看
6. 最后附上与上一个正式版比较的 compare 链接。

“一、发版前先确认目标”里要求写清楚的事项，也要写进发布说明。

## 七、上传前自查

至少逐项确认：

- 文件名日期一致
- Windows 主推荐资产确实是 `portable.zip`
- Windows 无引擎包已经是 `-portable.zip`
- `windows-x64-app-update.zip` 已生成
- TensorRT `.7z.001`、`.7z.002`、README、manifest、SHA-256 文件全部存在，分卷连续且校验值正确
- macOS 只有 Apple Silicon（`arm64`）的 `.dmg`，没有 Intel 版
- Linux 同时有 `cpu`、`opencl` 与 `nvidia-cuda12` 三个 zip
- 除 TensorRT README、manifest 和 SHA-256 文件外，没有把安装说明 `.txt`、其他校验辅助文件或历史兼容包混进公开资产
- 没把历史兼容包重新混进主 release 页面

## 八、上传后，从用户视角复查

上传完成后，不要只看文件有没有传上去，要按普通用户视角再走一遍：

- release 页面第一屏能不能看懂该下哪个包
- README 里的推荐包名在 release 页面能不能对上
- Windows 用户会不会第一眼看到推荐的 `-portable.zip`
- 发布说明开头是否先写升级注意事项和下载表，信息是否足够醒目
- “野狐昵称”和“首启自动配置”有没有被写清楚
- “普通 Windows 包也支持智能优化”有没有写清楚
- “NVIDIA 包首启自动准备官方运行库”有没有写清楚
- 下载后的应用图标、安装器图标、主窗口图标是不是同一套
- 发布说明里没有指向上游 `wimi321/lizzieyzy-next` 下载页或 `goagent.top` 的链接

## 九、Windows 体验复查

每次 Windows 新版发布前，至少做下面这些检查：

- `windows-x64-cpu-installer.exe` 首次打开后，不应该再弹出 `Cannot run program "java"` 这类错误
- CPU 包（`cpu`）里应能看到“智能优化 / Smart Optimize”入口
- 做完一次智能优化后，推荐线程数要能写回配置，并在重启后继续保留
- NVIDIA 包首次需要运行库时，应提示正在准备官方运行库，而不是让用户自己研究 CUDA / cuDNN
- NVIDIA 运行库准备完成后，用户目录下应能看到 `runtime/nvidia-runtime/manifest.txt`
