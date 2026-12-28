# AutoDev 4 Gradle 并行提速评估

基线为 `6ebe181af` 的独立 `autodev3` 构建，Gradle 9.8.1、Kotlin 2.5.0、AGP 9.4.1、Node 26.15.1。结论适用于这组版本和任务图。当前开发目录已改为 `autodev4/`。文末重建历史快照时仍使用当时的目录名。

## 建议

1. **先对固定的 JVM/CLI 日常入口启用 Configuration Cache**，保留严格校验。现有入口首次存储和再次复用均通过。保留已启用的 Build Cache。两个缓存分别复用任务图和可缓存任务的输出。
2. **对需要实际重编的 JVM/CLI 入口使用两个 worker**。关闭配置缓存时加 `--parallel`，本机重复强制执行的墙钟时间约降 15%。配置缓存已能调度同项目内独立任务，在这条主要受模块依赖链约束的 JVM 路径上，未观察到更高的吞吐。
3. **按目标拆 CI，保持独立 workspace**。Web 开发版和生产版沿用同一次调用的顺序保护，或者各用独立目录。从 JVM 开始推广配置缓存，逐个验证 Android、iOS 和 Web 的实际入口与产物。
4. **推迟 Isolated Projects 和并行写配置缓存**。前者在当前根脚本即失败，后者是孵化功能，针对缓存未命中的存储阶段，优先级低于解决 Web 暂存和验证各目标入口。

## 实测方法和 JVM/CLI 结果

在 Apple Silicon macOS 27.3、16 逻辑核、64 GiB 内存、Xcode 27.3 上，从提交用 `git archive` 提取到 `build/pi-logs/gradle-parallel-study/autodev3`。使用该副本的 wrapper、指定的 Homebrew JDK 21 和 Android SDK。按顺序运行，Gradle 限 2 workers，保留仓库的 Gradle JVM 和 Kotlin daemon 各 4 GiB 堆上限。使用预热的用户级依赖和工具缓存，`/usr/bin/time -p` 记录墙钟秒数。机器同时有主线开发活动，未独占 CPU、I/O 或 daemon，样本量也较小。以下数字是量级和方向，不能外推到冷 CI 或更多 workers。

| JVM/CLI 条件 | 墙钟时间 | 证据 |
|---|---:|---|
| 归档副本第一次生成 JVM 输出，关闭两种缓存 | 8.71 s | 30 个任务执行，JVM 测试和安装成功 |
| 暖输出，关闭配置缓存，串行 / 跨项目并行 | 0.60 / 0.60 s | 两次各执行 5 个任务，25 个 up-to-date |
| 暖输出，配置缓存首次 / 复用 | 1.07 / 0.43 s | 各执行 5 个任务，25 个 up-to-date。单次差值约 0.17 s |
| 强制全执行，串行 | 7.88 / 8.25 s | 31 个任务，关闭 Build Cache |
| 强制全执行，跨项目并行 | 6.82 / 6.81 s | 31 个任务，关闭 Build Cache。两样本均值约快 15.5% |
| 强制全执行，配置缓存存储 / 复用 | 7.01 / 6.96 s | 31 个任务，关闭 Build Cache。与跨项目并行的差异不足以判定收益 |

强制执行顺序为串行、并行、配置缓存首次、并行、串行、配置缓存复用，统一使用下列入口并附加 `--no-build-cache --rerun-tasks`。前两组暖输出对照使用 `:cli:installDist`，未经过宿主兼容安装任务。JVM XML 共 188 个测试，零失败、错误或跳过。该提交的 `:cli:test` 为 `NO-SOURCE`。通过宿主安装目录运行 `autodev3 --help`，返回正常用法。

```sh
cd autodev4
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew --max-workers=2 --configuration-cache \
  :schema:jvmTest :ai:jvmTest :agent:jvmTest :coding-agent:jvmTest \
  :host:jvmTest :cli:test :host:installCli
```

Gradle 的 `--parallel` 在常规模式下允许跨项目执行。配置缓存可让声明正确的同项目任务也并行，正常存储和复用时任务并行不依赖 `--parallel`。两个开关均受任务依赖与 worker 限额约束。这里依赖大致为 `schema/ai → agent → coding-agent → host → cli`，所以编译主链上的等待仍然存在。Gradle 另有 `org.gradle.configuration-cache.parallel=true`，主要并行化缓存写入，官方建议与 `org.gradle.parallel=true` 配合才能充分受益。当前六模块构建先保持默认。 [Gradle 配置缓存](https://docs.gradle.org/current/userguide/configuration_cache.html) · [启用和配置选项](https://docs.gradle.org/current/userguide/configuration_cache_enabling.html)

## Isolated Projects 和 Kotlin 2.5 的新能力

`-Dorg.gradle.unsafe.isolated-projects=true` 在 JVM 任务图构建时报错。`build.gradle.kts:32` 中根项目通过 `subprojects` 写入子项目 `group`，触发 `Project ':' cannot access 'Project.group' functionality on subprojects`。配置缓存条目被丢弃，任务尚未执行。Isolated Projects 并行配置项目，适合配置开销较大的缓存未命中和 IDE 同步场景。现有暖态 CC 命中已经跳过配置，这条路径的预期收益有限。 [Gradle Isolated Projects](https://docs.gradle.org/current/userguide/isolated_projects.html)

将来若推进，先把根脚本的插件应用、目标和依赖约定移入各模块显式应用的 convention plugin。有两处额外的跨项目访问需要复测。宿主 `installCli` 应通过 CLI 发布的 Gradle artifact/provider 取得安装目录并追踪生产任务，CLI 的 NOTICE 应通过项目自身目录或 Gradle 提供的隔离安全路径取得。保留原安装入口和包结构。每次迁移后用严格隔离模式跑真实入口，再衡量配置未命中和 IDE 同步。

Kotlin 2.5.0 提供实验性的 **Node.js toolchain build service**，能在机器上按平台及版本复用安装，延迟到任务需要时获取，并替代旧的根项目 Node/Ivy 配置。本提交 JS 和 Wasm 仍通过根项目插件读取 `.node-version`。若试迁移，可使用 `org.jetbrains.kotlin.ecosystem` settings 插件注册 toolchain，并显式用 `kotlin.defaultNodeJsVersion=26.15.1` 或受控安装路径保留版本。新工具链忽略原 `NodeJsEnvSpec.version`，应验证 JS 和 Wasm 实际使用的可执行文件。该工具链解决 Node 提供方式，Web 产物路径和 npm 工作空间仍需单独检查。Kotlin 2.5 已默认给 JS、Wasm、metadata 使用 Build Tools API 并在单次会话保留编译器缓存，拆成多次本地调用会失去这部分复用。 [Kotlin 2.5.0 发布说明](https://kotlinlang.org/docs/whatsnew25.html)

### 后续复测

在独立副本里把根项目的跨项目配置移到约定插件，安装任务改用 CLI 发布的构建产物。严格项目隔离仍报五处错误，分别来自 `schema`、`ai`、`agent`、`coding-agent` 和 `host` 应用的 `NpmResolverPlugin` 读取根项目 `Project.extensions`。改用 [Kotlin 2.5 的 Node 工具链](https://kotlinlang.org/docs/whatsnew25.html)，固定 `kotlin.defaultNodeJsVersion=26.15.1` 重跑，五处错误仍在。工程保留现有配置，暂不启用 [Isolated Projects](https://docs.gradle.org/current/userguide/isolated_projects.html)。

加入 Java 与 JS 动态插件后，保留 Build Cache，使用 `--max-workers=2 --configuration-cache` 连续运行同一命令两次。计时包含 Wrapper 启动。第二次没有改源码，配置缓存和任务输出都可复用。两次时间差不能单独归因于配置缓存。

| 任务 | 首次存储 | 不改代码直接重跑 |
|---|---|---|
| 五个模块的 JVM 测试、`:cli:test :host:installCli` | 7.54 s，24 个执行、7 个最新 | 0.45 s，5 个执行、26 个最新 |
| `build jsNodeDevelopmentLibraryDistribution :host:installCli --continue` | 89.15 s，293 个执行、14 个缓存、185 个最新 | 1.97 s，37 个执行、455 个最新 |

## 各目标的验证范围

每个入口均使用严格 Configuration Cache。Android、iOS、JS Node 和 Wasm Node 的首次调用使用已有任务缓存，所以首次耗时包含部分输出恢复。复用列是紧接着同命令的热构建，包含 up-to-date 检查。各测试目标覆盖 `:host` 和其编译依赖，未遍历各模块的所有非 JVM 测试。

| 入口 | 首次 / 复用 | 结果 |
|---|---:|---|
| `:host:compileAndroidMain :host:testAndroidHostTest` | 1.50 / 1.07 s | 首次 6 个任务从缓存恢复，6 个宿主测试通过 |
| `:host:iosSimulatorArm64Test` | 4.95 / 0.56 s | 首次 7 个任务从缓存恢复，包含测试链接，6 个模拟器测试实际运行并通过 |
| `:host:jsNodeTest` + 宿主 Node Dev/Prod library distribution | 4.71 / 0.90 s | 首次 12 个任务从缓存恢复，6 个 Node 测试通过，两个发布目录均生成 |
| `:host:wasmJsNodeTest` | 4.76 / 0.80 s | 首次 7 个任务从缓存恢复，6 个 Node 测试通过 |
| 宿主 JS Node/Browser Dev/Prod library distribution + `:host:jsBrowserTest :host:wasmJsBrowserTest` | 14.63 s 首次 | Chrome 下两组各 6 个测试通过，关闭 Build Cache，90 个任务强制执行 |
| `:host:iosSimulatorArm64Test :host:compileKotlinIosArm64` | 15.43 s 首次 | 关闭 Build Cache，41 个任务强制执行，真机目标仅编译，模拟器重新链接并运行测试 |

环境中的 Kotlin Gradle 工具目录里的 Node 可执行文件确认为 26.15.1，终端 PATH 的 Node 为另一版本。并行写配置缓存用 `--parallel -Dorg.gradle.configuration-cache.parallel=true --configuration-cache :cli:installDist` 通过并存储，首次 1.22 s。这是兼容性探针，缺少相同任务集的成对对照。

### JS Dev/Prod 暂存目录

根脚本已有 `jsProductionLibraryCompileSync.mustRunAfter(jsNodeDevelopmentLibraryDistribution, jsBrowserDevelopmentLibraryDistribution)`。混跑测试特意把两个 Prod 请求写在 CLI 前面，日志仍显示 Dev 的两个 distribution 完成后才执行生产同步。检查 `host/build/dist/js/{developmentLibrary,productionLibrary}/autodev3-host.mjs`，两份 SHA-256 分别以 `f7f7a22d`、`e0d5f109` 开头，逐一匹配各自 `host/build/compileSync/js/main/<mode>/kotlin/` 的文件。共享路径 `build/js/packages/autodev3-host/kotlin/autodev3-host.mjs` 在构建结束后匹配 Prod。消费发布目录时应显式选择模式。

`mustRunAfter` 只约束同一张任务图中已请求的任务。两个进程在同一 checkout 中各自请求 Dev 和 Prod 时，这条约束无法协调它们。也应隔离 `build/js`、`build/wasm`、`.gradle` 和 KGP 可能更新的 `kotlin-js-store`。单进程同目录保留现有边，CI 若要同时产两种包，则给每种模式独立 checkout，或将两种分发放在同一 Web job 的同一次 Gradle 调用。若以后需要消除图内串行段，应先迁移到互斥的模式输出路径，重新验证 distribution 和 npm 入口实际消费的文件，再调整顺序约束。

### Native、Web 与内存

配置缓存命中、禁用 Build Cache、强制执行全部任务时，先测 1→2 workers，再反向测 2→1。Web 混跑的 90 个任务在 1 worker 下为 38.33 / 13.04 s，在 2 workers 下为 7.88 / 8.46 s。两个 2-worker 样本均更快，1-worker 首次样本明显偏高，无法把全部差值归因给并行。Native 的 41 个任务在 1 worker 下为 17.76 / 6.82 s，在 2 workers 下为 5.72 / 9.88 s，两轮方向相反。Native 目前只有两种限额均能通过的证据，无法确定加速幅度。这些日志为 `web-one*`、`web-two*`、`native-one*`、`native-two*`。

Native 的编译及链接包含 JVM 堆以外的消耗。Web 侧还有 Kotlin 编译器、npm/Node 和浏览器。现有 4 GiB + 4 GiB 是 Gradle 和 Kotlin daemon 各自的堆上限，`--max-workers` 也只约束每次 Gradle 调用的调度，无法限制整机 RSS 或工具内部并行。在共享主机上，约 2 秒间隔的进程名采样曾同时看到 2 个 Gradle 9.8.1 daemon、3 个 Kotlin daemon，匹配到的 RSS 分别约 2.7 GiB、3.3 GiB。这个采样包含其他工作，可能漏掉短命编译器、浏览器及共享内存，不能作为单次构建峰值或 CI sizing 数据。

这台共享机器的起点是重任务每个构建 1–2 workers，同时安排至多一个完整 Native 或 Web 重任务构建。单任务性能以相同目标、相同缓存命中状态重复测量。增加 workers 前记录整机内存压力、swap、任务耗时和 CPU，并单独比较 Release link。开发和预提交优先 Debug simulator 与 Dev 包，必要的 Production / iOS Release 在独立 job 执行。Kotlin 官方提到 Native Release 的 LTO、实验性的 Release binary cache，以及配置缓存下多 link 并行的内存压力。这些 Release 选项未在本次试验验证。 [Kotlin/Native 编译性能](https://kotlinlang.org/docs/native-improving-compilation-time.html)

## 多 Agent 和可复用缓存

从仓库根目录运行 [autodev4-agent-check.sh](../docs/test-scripts/autodev4-agent-check.sh)。脚本需要 Git、Python 3 和本机已缓存的 Gradle 工具链。每次用独立临时目录复制当前源码，包含工作区里尚未提交的代码，跳过符号链接、构建输出、`.env` 和依赖目录。脚本保留副本供检查，改动需人工审阅合入。源码快照只用于隔离构建输出，不能限制进程访问其它文件。

```sh
docs/test-scripts/autodev4-agent-check.sh
docs/test-scripts/autodev4-agent-check.sh :host:jsNodeTest :host:wasmJsNodeTest
work=$(docs/test-scripts/autodev4-agent-check.sh --snapshot-only)
```

第二份同提交归档拥有全新的项目目录。第一份以 `--build-cache --rerun-tasks` 执行 31 个 JVM/CLI 任务后，第二份使用共享 Gradle 用户缓存，在 2.32 s 完成相同入口，**16 个任务 FROM-CACHE，15 个实际执行**。命中覆盖 5 个模块的 JVM 主/测试编译、5 个 JVM 测试任务和 CLI 编译。CLI 安装、归档与部分装配仍执行。公共任务缓存预先已有内容，因此证据是跨绝对路径可恢复，无法归因每个条目都由该次 seed 新写入。两份副本随后各以 1 worker 同时发起有暖输出的相同入口，均成功，分别 0.79 s 和 1.99 s。这个并发探针验证目录隔离下可同时调用，吞吐和重负载扩展仍需验证。

- **同一台开发机**：每个 Agent 使用自己的工作树或归档副本，并拥有独立项目级输出和缓存。可沿用本机可协调加锁的 Gradle User Home，从中复用 wrapper、依赖和 Build Cache。Kotlin/Native 与 Node 工具安装按版本复用。单个 Agent 常规用 2 workers，多 Agent 同时工作时先各限 1 worker，并对大型链接和 Web 任务设整机并发配额。
- **跨容器与 CI**：每个 job 有自己的可写 Gradle User Home。依赖用 CI cache restore 或离线种子 `GRADLE_RO_DEP_CACHE`，避免多容器共写同一个文件锁缓存。任务输出可试远程 Build Cache，可信 CI 写入，其他构建只读。按 OS/架构、Gradle/JDK、版本目录和依赖定义组织依赖缓存，npm 缓存按 Node 与锁文件，Native 工具缓存按平台、Kotlin/Xcode 版本。保留配置缓存于本地工作目录，跨 job 复用需要独立验证命中率、加密和生命周期。 [Gradle Dependency Caching](https://docs.gradle.org/current/userguide/dependency_caching.html) · [Gradle Build Cache](https://docs.gradle.org/current/userguide/build_cache.html) · [Gradle CI 指南](https://docs.gradle.org/current/userguide/gradle_on_ci.html)

## CI 分片与落地顺序

| Job | 起步任务 | 策略 |
|---|---|---|
| JVM / CLI | 5 个 `jvmTest` 加 `:cli:test :host:installCli` | 每次 PR，独立 job。复用编译输出，保留 CLI 安装产物 |
| Android | `:host:compileAndroidMain :host:testAndroidHostTest` | SDK 37，先跑宿主测试。有设备测试需求时单独排设备 |
| Web Node | `:host:jsNodeTest :host:wasmJsNodeTest` | 固定 Node 26.15.1。合并入口已本机通过严格配置缓存首次存储，1.79 s，69 个任务 up-to-date |
| Web Browser / 分发 | 两个 `BrowserTest` 加所需 Node/Browser Dev/Prod distribution | 安装 Chrome。同目录同次调用保留排序，上传模式明确的文件 |
| iOS | `:host:iosSimulatorArm64Test :host:compileKotlinIosArm64` | macOS ARM64 runner，限制并发。Release 产物另设 job |

现有旧工程的 workflows 在所测提交未引用 `autodev3`。上表是拟建分片，未运行远端 CI。先按目标分片，避免短任务被 Native 和浏览器拖住。每目标内部优先让 Gradle 处理模块依赖，避免把仅数秒的 JVM 任务再拆散后多次支付启动和配置成本。CI 成效以 PR 从触发到最慢必需 job 完成、总 runner-minutes、缓存命中率和产物正确性共同衡量。

落地先固定入口和严格 CC 的存储/复用验证，再实施独立 workspace 与分片、记录 `FROM-CACHE`，最后以数据决定是否试 Node toolchain、Isolated Projects 或并行存储。配置缓存不兼容的个别入口可暂时加 `--no-configuration-cache`，记录触发任务，再单独处理。采用默认的 `fail` 模式作为接受标准。通过各入口验证后，可在隔离的 CI job 或开发入口中使用下列等效属性。当前报告未建议把完整属性组直接写入仓库。

```properties
org.gradle.caching=true
org.gradle.configuration-cache=true
org.gradle.workers.max=2
```

原始日志位于仓库根 `build/pi-logs/gradle-parallel-study/`，其中 `rerun-*.log` 为 JVM 强制执行对照，`web-mixed.log` 包含 Dev/Prod 顺序，`ip.log` 保存隔离错误，`cache-fresh.log` 保存跨归档命中。此次只新增报告，实验未使用主线 checkout 的 Gradle 输出，无远程缓存或发布操作。

### 重跑 Web 对照

```sh
export CHROME_BIN='/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
./gradlew --max-workers=2 --configuration-cache --no-build-cache --rerun-tasks \
  :host:jsNodeProductionLibraryDistribution :host:jsBrowserProductionLibraryDistribution \
  :host:jsNodeDevelopmentLibraryDistribution :host:jsBrowserDevelopmentLibraryDistribution \
  :host:jsBrowserTest :host:wasmJsBrowserTest

for mode in developmentLibrary productionLibrary; do
  cmp "host/build/dist/js/$mode/autodev3-host.mjs" \
      "host/build/compileSync/js/main/$mode/kotlin/autodev3-host.mjs" || exit 1
done
```

可先在外层仓库用下面的命令建立副本，对照时再进入其 `autodev3` 目录。使用 `--offline` 前需已有对应版本的 Gradle 依赖和工具，本次使用现有 npm 缓存，Gradle 的离线开关不会限制所有外部工具。

```sh
study=build/pi-logs/gradle-parallel-study
mkdir -p "$study"
git archive 6ebe181af autodev3 | tar -xf - -C "$study"
cd "$study/autodev3"
```
