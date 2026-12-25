# 依赖升级计划

本文档记录了项目依赖的升级计划和执行情况。

## 升级概览

| 阶段 | 状态 | 完成日期 |
|------|------|----------|
| 阶段一：安全修复 | ✅ 已完成 | 2026-04-12 |
| 阶段二：Maven插件升级 | ✅ 已完成 | 2026-04-12 |
| 阶段三：核心依赖升级 | ✅ 已完成 | 2026-04-12 |
| 阶段四：Java版本升级 | ✅ 已完成 | 2026-04-12 |

---

## 阶段一：安全修复依赖升级

### 已升级的依赖

| 依赖 | 原版本 | 新版本 | 说明 |
|------|--------|--------|------|
| `org.json:json` | 20180130 | **20231013** | 修复多个安全漏洞 |
| `org.java-websocket:Java-WebSocket` | 1.5.0 | **1.6.0** | 修复CVE-2020-11050 SSL主机名验证缺失漏洞 |

### 安全漏洞详情

#### org.json:json
- **漏洞**: 多个安全漏洞
- **风险等级**: 高
- **修复版本**: 20231013+

#### Java-WebSocket
- **CVE**: CVE-2020-11050
- **漏洞**: SSL主机名验证缺失，可能导致MITM攻击
- **修复版本**: 1.5.1+

---

## 阶段二：Maven插件升级

### 已升级的插件

| 插件 | 原版本 | 新版本 | 说明 |
|------|--------|--------|------|
| `maven-compiler-plugin` | 3.8.1 | **3.13.0** | 支持最新Java特性 |
| `maven-jar-plugin` | 3.0.2 | **3.4.2** | 修复多个bug |
| `maven-shade-plugin` | 3.1.0 | **3.6.2** | 增强稳定性，修复安全问题 |
| `maven-surefire-plugin` | 2.9 | **3.5.2** | 测试框架更新 |

### 阶段二未升级、阶段四已完成迁移的插件

| 插件 | 当前版本 | 最新版本 | 原因 |
|------|----------|----------|------|
| `fmt-maven-plugin` | 2.5.1 | 2.29 | 阶段二暂缓，已在阶段四随 Java 17 升级迁移到 `com.spotify.fmt:fmt-maven-plugin:2.29` |

---

## 阶段三：核心依赖升级

### 已升级的依赖

| 依赖 | 原版本 | 新版本 | 说明 |
|------|--------|--------|------|
| `jcefmaven` | 95.7.14.11 → 127.3.1 | **152.0.6** | Chromium 更新至 152.0.7977.83；Java 依赖、原生包和发布校验同步更新 |
| `ganymed-ssh2` | build210 | **262** | SSH库更新 |

### JCEF 152 的运行环境与升级边界

KG-next 使用 [jcefmaven 152.0.6](https://github.com/jcefmaven/jcefmaven/releases/tag/152.0.6)，并固定 Windows x64 和 macOS arm64 原生包的 SHA-256。`prepare_bundled_jcef.py`、平台打包脚本、发布工作流及 `BrowserFrame` 必须使用同一版本；`test_prepare_bundled_jcef.py` 检查这些固定值的一致性。

- **运行系统：Windows 10+、macOS 13+。** [CEF 官方构建与部署表](https://github.com/chromiumembedded/cef/blob/master/docs/branches_and_building.md)的 152 / 7977 行给出了这两个下限；[Chrome 151 发布说明](https://developer.chrome.com/release-notes/151#chrome-151-removes-support-for-macos-12)也记录了 macOS 12 支持的结束。不要把上游 #631 中的 macOS 12+ 描述当作本次支持承诺。
- **旧包升级：使用完整包。** `windows-x64-app-update.zip` 保留旧 JCEF，不能把 JCEF 127 安装升级为 152；它只适用于已具有匹配浏览器运行时的目录。应用 JAR 与原生包必须配套回滚，不能单独降级其中一项。
- **离线运行时：保持现有边界。** KG-next 只查找与版本、平台匹配的本地 `jcef-bundle`，缺失或不匹配时拒绝打开浏览器。此次不启用 jcefmaven 的运行时自动下载，也不增加 Linux 原生包的发布支持。
- **发布验收：分别记录。** 依赖解析、编译、原生包摘要和内容检查不能替代 Windows、Apple Silicon 上的真实浏览器运行及 macOS 签名、公证验收。发布前仍需验证弈客同步、网页加载和窗口退出。

### 不升级的依赖

| 依赖 | 当前版本 | 最新版本 | 原因 |
|------|----------|----------|------|
| `socket.io-client` | 1.0.0 | 2.1.2 | ⚠️ 服务器兼容性 - 不可升级 |

### socket.io-client 版本说明

#### 服务器版本确认

| 服务器地址 | Socket.IO 版本 | 实现方式 |
|------------|----------------|----------|
| `rtgame.yikeweiqi.com` | 2.x | Netty-SocketIO 1.7.x |
| `wshall.huanle.qq.com` | 2.x | Netty-SocketIO 1.7.x |

#### 版本兼容性矩阵

| 客户端版本 | 兼容的服务器版本 | 当前状态 |
|------------|------------------|----------|
| **1.x** (当前使用) | Socket.IO 2.x | ✅ 兼容 |
| 2.x | Socket.IO 3.x/4.x | ❌ 不兼容 |

#### 结论

**socket.io-client 保持 1.0.0 版本，不进行升级。**

原因：
1. 服务器运行 Socket.IO 2.x（Netty-SocketIO 1.7.x）
2. socket.io-client 2.x 仅兼容 Socket.IO 3.x/4.x 服务器
3. 升级客户端将导致无法连接服务器

#### 未来升级路径

如需升级 socket.io-client 到 2.x，需要：
1. 服务器端先升级到 Socket.IO 3.x/4.x
2. 修改 OnlineDialog.java 中的事件监听代码
3. 全面测试连接功能

---

## 阶段四：Java版本升级 ✅ 已完成

### 升级结果
- **原版本**: Java 8
- **新版本**: Java 17 LTS
- **Java 8 商业支持结束**: 2025年1月14日

### 兼容性分析结果

#### ✅ 代码兼容性 - 良好

| 检查项 | 状态 | 说明 |
|--------|------|------|
| `sun.*` 内部API | ✅ 无问题 | 仅在注释和JVM参数中使用 |
| `javax.xml.bind` | ✅ 无问题 | 未使用 |
| `SecurityManager` | ✅ 无问题 | 未使用 |
| `URLClassLoader` 强转 | ✅ 无问题 | 未使用 |
| 反射访问私有字段 | ✅ 无问题 | 未使用 |
| 已移除API | ✅ 无问题 | 未使用 |

#### 依赖兼容性

| 依赖 | 版本 | Java 17 兼容性 | 说明 |
|------|------|----------------|------|
| `jcefmaven` | 152.0.6 | ✅ 支持 | 需要添加JVM参数；原生浏览器另受上述系统要求限制 |
| `fmt-maven-plugin` | 2.29 (Spotify) | ✅ 支持 | 从 com.coveo 迁移到 com.spotify.fmt |
| `socket.io-client` | 1.0.0 | ✅ 支持 | 无问题 |
| `ganymed-ssh2` | 262 | ✅ 支持 | 无问题 |
| `Java-WebSocket` | 1.6.0 | ✅ 支持 | 无问题 |

### 已执行的变更

#### 1. pom.xml 编译配置更新

```xml
<source>17</source>
<target>17</target>
```

#### 2. fmt-maven-plugin 迁移

从 `com.coveo:fmt-maven-plugin:2.5.1` 迁移到 `com.spotify.fmt:fmt-maven-plugin:2.29`

原因：com.coveo 版本 2.13 在 Java 17 上因模块访问限制无法运行（`jdk.compiler` 不导出 `com.sun.tools.javac.parser`），Spotify 维护的版本 2.29 使用 fork 模式运行 google-java-format，原生支持 Java 17。

#### 3. Java 版本解析修复

[Lizzie.java](../src/main/java/featurecat/lizzie/Lizzie.java) 中的版本解析逻辑已更新，支持 Java 9+ 的新版本号格式（如 `17.0.1` 而非 `1.8.0_xxx`）。

#### 4. JVM 启动参数添加

在 `CaptureTsumeGo.java`（抓死活棋辅助程序，之后已移除）和 [ReadBoard.java](../src/main/java/featurecat/lizzie/analysis/ReadBoard.java) 中添加了条件性 JVM 参数：

```java
if (Lizzie.javaVersion >= 17) {
    jvmArgs.add("--add-opens");
    jvmArgs.add("java.desktop/sun.awt=ALL-UNNAMED");
    jvmArgs.add("--add-opens");
    jvmArgs.add("java.desktop/java.awt=ALL-UNNAMED");
    jvmArgs.add("--add-opens");
    jvmArgs.add("java.base/java.lang=ALL-UNNAMED");
}
```

### 应用启动要求

使用 JDK 17 运行应用时，需要添加以下 JVM 参数：

```bash
java --add-opens java.desktop/sun.awt=ALL-UNNAMED \
     --add-opens java.desktop/java.awt=ALL-UNNAMED \
     --add-opens java.base/java.lang=ALL-UNNAMED \
     -jar lizzie-yzy2.5.3-shaded.jar
```

### 验证结果

- [x] 使用 JDK 17 编译成功
- [x] 使用 JDK 17 打包成功
- [ ] 应用启动正常（需手动验证）
- [ ] JCEF 浏览器功能正常（需手动验证）
- [ ] 所有 GUI 功能正常（需手动验证）
- [ ] WebSocket 连接正常（需手动验证）
- [ ] SSH 连接正常（需手动验证）
- [ ] 跨平台测试 (Windows/macOS/Linux)（需手动验证）

---

## Maven Wrapper 升级

构建所用的 Maven 版本只在 `.mvn/wrapper/maven-wrapper.properties` 中确定。本地构建、
`scripts/run_local_ci.py`、`scripts/run_acceptance.py`、CI 和发布工作流都通过 `./mvnw`（Windows 为
`mvnw.cmd`）运行这个版本。`pom.xml` 中 enforcer 的 `requireMavenVersion` 以这个版本为下限，
直接用更旧的 `mvn` 构建时会失败。Dependabot 的 `maven` 检查只更新 `pom.xml`，不会更新 Wrapper，
因此 Maven 版本按下面的步骤手动升级。

当前为 Maven Wrapper 3.3.4（`only-script`，仓库中没有 jar）和 Maven 3.9.16。

### 1. 选定版本

阅读目标版本的发布说明和该版本线的支持状态，确认 `pom.xml` 中固定的插件版本支持它。
Maven 4 在正式版（GA）发布前不作为升级目标。

### 2. 核对发行包并计算 SHA-256

Wrapper 只核对 SHA-256，而 Maven 发布的是 `.sha512` 和 `.asc` 签名。先在一个空目录中用这两者
核对 zip，再计算 SHA-256：

```bash
V=3.9.16
base=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/$V
for f in apache-maven-$V-bin.zip apache-maven-$V-bin.zip.sha512 apache-maven-$V-bin.zip.asc; do
  curl -fsSL --retry 3 -o "$f" "$base/$f"
done
curl -fsSL --retry 3 -o KEYS https://downloads.apache.org/maven/KEYS
[ "$(awk '{print $1}' apache-maven-$V-bin.zip.sha512)" = "$(sha512sum apache-maven-$V-bin.zip | awk '{print $1}')" ] && echo "sha512 OK"
export GNUPGHOME="$(mktemp -d)"
gpg --batch --import KEYS
gpg --batch --verify apache-maven-$V-bin.zip.asc apache-maven-$V-bin.zip
sha256sum apache-maven-$V-bin.zip
```

`gpg --verify` 应报告 `Good signature`，签名者应在 `KEYS` 中。临时密钥环中的密钥没有信任链，
gpg 会提示无法确认签名者身份；这只说明签名与 Apache Maven 公布的密钥一致。

### 3. 生成 Wrapper

在仓库根目录用官方插件重写三个文件。需要升级 Wrapper 本身时，同时改插件版本：

```bash
./mvnw -B -N org.apache.maven.plugins:maven-wrapper-plugin:3.3.4:wrapper \
  -Dtype=only-script -Dmaven=$V -DdistributionSha256Sum=<上一步的 sha256>
```

再把 `pom.xml` 中 `requireMavenVersion` 的下限改成 `[$V,)`。`git diff` 中应只有这一行和
`maven-wrapper.properties` 的版本、地址和校验和（升级 Wrapper 时还有 `mvnw`、`mvnw.cmd`）。`mvnw` 须保持可执行（`git ls-files -s mvnw` 为 `100755`），`mvnw.cmd`
保持 CRLF；`python3 scripts/check_line_endings.py` 会检查换行。

### 4. 用新下载交叉核对

删除本机已解压的副本后再运行一次，Wrapper 会重新下载并用 `distributionSha256Sum` 核对：

```bash
rm -rf ~/.m2/wrapper/dists/apache-maven-$V
./mvnw --version
```

Windows 上在 PowerShell 中运行 `.\mvnw.cmd --version`，它用 `Get-FileHash` 再核对一次。
Linux/macOS 的 `mvnw` 需要 `unzip`：没有它时会改下 `.tar.gz`，与 zip 的校验和不符而失败。

### 5. 验证与 CI 缓存

运行完整构建和 `python3 -m unittest scripts.test_maven_build_policy`。该测试检查 Wrapper 的地址与
校验和格式、各工作流的 Maven 用法，并要求 `requireMavenVersion` 的下限等于 Wrapper 的版本。

CI 的 `maven-setup` 把 `maven-wrapper.properties` 计入两种缓存的键：

- 每个 job 的 Maven 本地仓库缓存：升级后的首次运行按前缀恢复该 job 之前的缓存，结束时以新键保存。
- Maven 发行包缓存：每个 job 首次运行时先按前缀找同一版本的副本，没有时从 Maven Central 下载
  （失败时重试三次），解压后立即保存。

发布工作流在发布标签上运行。缓存只在同一 ref 和默认分支之间共享，所以下一次发布读不到上一次
发布保存的缓存。发布 job 用 `maven-setup` 的 `seed` 指定同一 OS 和架构的另一个 job，在没有自己的
缓存时从 main 上那个 job 的本地仓库开始：Linux 用 `ci-java-linux`，Windows 用 `ci-java-windows`，
Apple Silicon 用 `ci-native-clipboard-macos`（由每天运行的 `macos-check.yml` 保存）。

种子 job 须用到发布构建的全部插件，否则每次发布都要从 Maven Central 下载缺少的部分。
`ci-java-linux` 和 `ci-java-windows`（`java-linux`、`java-windows` 的 `rest` 部分）运行到 `verify`，已经用到 `package` 阶段的 jar 和 shade 插件；
`ci-native-clipboard-macos` 只运行选定的测试，所以最后再按发布的参数运行一次
`./mvnw -B -DskipTests package`。

仓库缓存的键只随 `pom.xml`、Wrapper 和 `maven-setup` 的输入 `cache-version` 变化，精确命中后
不再保存。所以当 job 的 Maven 命令开始解析新的插件（例如新增 `package`）而键不变时，
`maven-cache-save` 每次都会报告下载并发出 `Maven cache misses artifacts` 警告。这时修改该 job 的
`cache-version`：新键没有精确命中，job 按前缀从自己之前的缓存开始，只下载新增的文件，结束时以
新键保存。

旧版本的缓存 7 天未使用后由 GitHub 自动清除，不需要手动删除。

---

## 验证清单

### 已验证项目
- [x] 项目编译成功 (`mvn clean compile`)
- [x] 项目打包成功 (`mvn package`)
- [ ] 单元测试通过 (`mvn test`)
- [ ] 应用启动正常
- [ ] WebSocket连接功能正常
- [ ] SSH连接功能正常
- [ ] 内嵌浏览器功能正常
- [ ] JSON解析功能正常
- [ ] 跨平台测试 (Windows/macOS/Linux)

### 功能测试建议

1. **WebSocket功能测试**
   - 测试WebSocket连接建立
   - 测试消息收发
   - 测试断线重连

2. **SSH功能测试**
   - 测试SSH连接建立
   - 测试命令执行
   - 测试文件传输

3. **JCEF浏览器功能测试**
   - 测试浏览器初始化
   - 测试页面加载
   - 测试JavaScript交互

---

## 回滚方案

如果升级后出现问题，可以通过Git回滚到升级前的版本：

```bash
# 查看升级前的提交
git log --oneline

# 回滚到指定版本
git checkout <commit-hash>
```

---

## 参考链接

- [Maven Compiler Plugin](https://maven.apache.org/plugins/maven-compiler-plugin/)
- [Maven Shade Plugin](https://maven.apache.org/plugins/maven-shade-plugin/)
- [JCEF Maven](https://github.com/jcefmaven/jcefmaven)
- [Socket.IO Java Client](https://github.com/socketio/socket.io-client-java)
- [Java 8 to 17 Migration Guide](https://openjdk.org/)
