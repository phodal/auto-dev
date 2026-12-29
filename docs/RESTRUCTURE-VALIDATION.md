# 独立 Runtime 重构验收

## 调整范围

本次按确认后的范围，仅保留 AutoDev 4。移除旧 IDEA 插件、Jewel、语言扩展、Desktop、Web、移动端应用、VS Code 扩展、Server，以及 `mpp-*` / `xiuper-*` 内核、旧示例、专用构建和发布流程。旧源码仍可通过 Git 历史访问，未操作用户机器上的配置、密钥和会话目录。

清理时保留的 12 个模块现已移至根目录。Unix 和 Windows 启动器直接使用根目录的 Gradle Wrapper。Gradle 工程名统一为 `autodev4`，同步更新 JS/Wasm 锁文件。CLI 文件名、JS SDK 导出名和 `AUTODEV3_` 环境变量继续兼容现有调用方。

本次保留现有工具端口和 Runtime 行为。新增架构回归检查与模块依赖图，明确 KMP、JDBC、ACP 和远程执行边界。未来 UI 通过宿主端口、ACP 或 Gateway 接入。

## 本地构建与测试结果

| 验证项 | 结果 | 范围 |
|---|---|---|
| JVM 测试 | 944 项通过，0 失败，0 跳过 | 12 个模块，显式重跑测试任务 |
| JS Node 测试 | 88 项通过，0 失败，0 跳过 | Host 与 Code Mode，包含共享用例 |
| Wasm Node 测试 | 82 项通过，0 失败，0 跳过 | Host，包含共享用例 |
| Android Host 测试 | 82 项通过，0 失败，0 跳过 | JVM Host Test，未连接设备 |
| iOS 编译 | 通过 | `iosArm64` 和 `iosSimulatorArm64`，覆盖 Host 的共享依赖 |
| Node SDK、会话和插件测试 | 59 项通过，0 失败，0 跳过 | SDK、工具、恢复、运行时替换、Host 生命周期、CLI 插件命令与路由 |
| CLI、ACP 与架构测试 | 23 项通过，0 失败，0 跳过 | 真实 JVM 子进程、本地模型夹具、4 项架构检查 |
| PostgreSQL 17 实例测试 | 通过 | 临时本机实例，实际执行 fencing、事务、回执、memo 与幂等提交检查 |
| JVM 模块 build | 通过 | CLI、Gateway、Worker、SQLite、PostgreSQL |
| CLI 发行物与 JS 库 | 通过 | installDist、ZIP、TAR、JS development libraries |
| 配置检查 | 通过 | Git diff whitespace、YAML 解析和 job 依赖、Shell/Python 语法、12 模块隔离快照 |

JVM 测试命令使用每个模块的 `jvmTest --rerun` 或 `test --rerun`，测试任务均实际执行，编译产物可使用 Gradle 缓存。各平台重复执行的共享用例分别计数。Android 使用本机 SDK 37，iOS 使用已安装 Xcode 工具链。

## DeepSeek Flash 真实模型验证

运行 `python3 docs/test-scripts/autodev4-deepseek-smoke.py`。脚本只选择 `deepseek-flash`，从进程环境或本机 Keychain 获取凭据，不把密钥写入仓库。

1. 在临时工作区创建随机输入，通过已安装 CLI 连接 DeepSeek HTTPS 接口。
2. 首个 JVM 调用 `read`、`write`、`bash`，将随机输入复制到输出文件，并通过 Shell 生成标记文件。
3. 使用 SQLite 保存会话，退出首个 JVM。
4. 第二个 JVM 以同一会话 ID 重新打开 SQLite，使用只读工具读取两个文件，并结合历史回答。
5. 检查输出文件时间戳未改变，无写入或 Shell 工具调用，输出与持久化状态不含凭据。

上述步骤全部通过。临时工作区在脚本退出时清理。

## 验收限制

- ACP 测试使用标准 TypeScript 客户端驱动真实 JVM 进程，模型侧使用本地夹具。未操作真实 JetBrains 客户端。
- 本次没有移动设备或浏览器 UI 验收。旧应用已删除，KMP 目标编译与 Host 测试不表示已有新移动应用。
- 本次未重跑完整 Pi 上游对照，原有覆盖范围继续以 `docs/CONFORMANCE.md` 为准。
- 真实 DeepSeek 验证覆盖本机 CLI、SQLite 和只读重开，没有验收跨机器 Worker。
- Windows 启动器已更新并检查内容，未在 Windows 系统执行。
- 构建仍有既存的 Gradle 弃用警告，尚不兼容 Gradle 10。
- 按要求完成本地验证后提交 PR，不等待 GitHub CI。
