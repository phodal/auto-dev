# AutoDev 4 开发约定

## 架构与边界

- 仓库只保留 `autodev4/` 独立 Runtime。旧 IDEA 插件、`mpp-*` 和 `xiuper-*` 产品已移除。
- 根目录 `./gradlew` 转发到 `autodev4/` 的 Wrapper。构建脚本、版本目录和源集统一维护在 `autodev4/`。
- 修改前阅读 `autodev4/ARCHITECTURE.md`。模块依赖遵守其中的有向图，禁止回引 IntelliJ、PSI、Jewel 或旧内核。
- `schema`、`ai`、`agent`、`coding-agent`、`codemode`、`durable`、`host` 保持 Kotlin Multiplatform 边界，考虑 JVM、Android、iOS、JS、Wasm。
- JDBC 存储、Gateway、Worker 和 CLI 留在 JVM 模块。ACP SDK 限定在 CLI，编辑器通过协议连接。
- 工具通过端口访问文件、进程、授权和回执。新平台通过注入实现扩展，保留明确的能力错误。

## 构建与测试

完成修改前运行相应模块的构建和测试。KMP 的 JVM 测试需要显式调用 `jvmTest`。

```sh
./gradlew :cli:installDist :host:jvmTest :cli:test
node --test autodev4/conformance/architecture.test.mjs
npm ci --prefix autodev4/conformance --ignore-scripts --no-audit --no-fund
node --test autodev4/conformance/acp.test.mjs autodev4/conformance/cli-acp.test.mjs
```

- 清理只使用模块任务，例如 `./gradlew :ai:clean`，避免全局 clean 和删除共享缓存。
- 临时验证脚本放在 `docs/test-scripts/`，禁止提交密钥、个人配置、构建输出或本地日志。
- CLI 会话和回执目录以启动参数及当前文档为准。旧版日志可在 `~/.autodev/logs/autodev-app.log` 中排查，禁止把用户历史数据当作构建输出清理。
- 测试结果区分模拟模型、真实模型、真实设备和真实编辑器。编译成功不能视为真机验收。

## 实现规范

- 保留现有方案的意图。平台差异使用源集和必要的 `expect` / `actual`。
- `@JsExport` 使用可导出的具体类型，异步边界使用 `Promise`，避免直接导出 `Flow`。
- 源码注释使用英文。面向用户的新增文档和提示使用中文。源码避免 emoji。
- 凭据由宿主显式提供，禁止写入代码或日志。真实模型验证只使用用户指定的模型。
