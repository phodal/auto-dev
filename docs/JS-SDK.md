# JavaScript SDK

在仓库根目录使用 `.node-version` 指定的 Node 版本，运行以下命令即可构建和验证本地 SDK。无需分别构建 `ai`、`agent` 或 `coding-agent`。

```sh
./gradlew :js-sdk:assembleSdk
node --test conformance/sdk-distribution.mjs
```

开发包和生产包位于 `js-sdk/build/distributions/development` 和 `js-sdk/build/distributions/production`。可以把整个生产目录复制到其他位置，再从应用项目中安装。下列路径请换成本地实际路径。

```sh
npm install /path/to/js-sdk/build/distributions/production
```

## 选择入口

| 入口 | 适用场景 |
|---|---|
| `@unit-mesh/autodev-sdk` | 自动选择 Node 或浏览器入口。其他环境默认使用 `core` |
| `/core` | 内存会话、模型流和显式注入的工具。没有工作目录时使用 `.` |
| `/browser` | 在 `core` 之上增加扩展工厂和资源加载器。路径加载需要宿主提供 `importer` 或 `activate` |
| `/node` | 文件会话和本地工具工厂。省略工作目录时使用 `process.cwd()`，本地 Shell 需要显式授权 |
| `/agent`、`/schema` | 单独使用 Agent 或校验工具参数 |
| `/host`、`/extensions` | 按环境选择扩展宿主与加载器。浏览器应用应启用打包器和 TypeScript 的 `browser` 条件 |
| `/runtime`、`/model-runtime`、`/trusted-local` | Node 服务组装、模型运行时和受信任的本机执行。`trusted-local` 可以执行本机命令，仅用于已获授权的工作区 |

表中的子路径均接在包名之后。已有 Node 项目仍可使用源码入口 `coding-agent/js/index.mjs`。开发源码只需构建 `:js-sdk:jsNodeDevelopmentLibraryDistribution`。旧模块的开发发行任务也会准备共享运行时。

## 复用已有 Agent

调用方把已配置模型和流函数的 `Agent` 传入会话。以下函数只使用内存存储，退出前释放会话。

```js
import { Agent } from "@unit-mesh/autodev-sdk/agent";
import { createAgentSession, SessionManager } from "@unit-mesh/autodev-sdk/core";

export async function ask(model, streamFn, text) {
  const agent = new Agent({ initialState: { model }, streamFn });
  const { session } = await createAgentSession({ agent, sessionManager: SessionManager.inMemory(".") });
  try {
    await session.prompt(text);
    return session.getLastAssistantText();
  } finally {
    session.dispose();
  }
}
```

[隔离客户端](../conformance/sdk-client/client.mjs) 使用固定回复验证跨入口调用，不需要模型密钥。请从同一个安装包导入各入口，避免混用多个安装路径或不同版本的 Kotlin/JS 对象。
