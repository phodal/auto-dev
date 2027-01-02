# External Agent 如何接入 AutoDev 4

**已支持独立委派和直接打开已有会话。** 工作台和跨执行方交接仍为设计。调研基线为 [AutoDev 4 · 9ebb5a669](https://github.com/phodal/auto-dev/commit/9ebb5a669b4b505757f64fdd03823f61d6066224)、[AI Workforce Platform · f91ba07aa](https://github.com/WeiJiLab/aiworkforce-platform/commit/f91ba07aad41180e421799f668a13f33440c647b) 和 [T3 Code · d0468d4a3](https://github.com/pingdotgg/t3code/commit/d0468d4a3c6892d80bd66203d9429ea688f61fab)。

## 第一阶段如何使用

[共享契约](../host/src/commonMain/kotlin/cc/unitmesh/autodev/host/delegation/AgentProvider.kt)只要求驱动支持提交与观察。结果、精确取消、丢回执查询各自用独立接口。宿主按来源提供授权，注册表将授权与真实能力取交集。每个驱动实例绑定一个确定目标，多个目标注册多个绑定。[JVM 委派服务](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/delegation/DelegationService.kt)用单独的 SessionInboxStore 持久化请求和执行状态，不修改托管会话的规格。

以下为受信任 JVM 宿主的装配片段。由宿主提供路径、令牌回调、配置及实时授权查询。后台协程和数据库由服务持有，关闭数据库前先取消并等待调度协程。外部收件箱使用独立数据库，避免与 SessionSupervisor 竞争同一个队首。

```kotlin
val local = LocalCodexProvider(localBinding, binary, workspace, codexHome, receipts, model)
val remote = T3AgentProvider(t3Binding, T3HttpClient(endpoint, bearer), instanceId, t3Model)
val registry = AgentProviderRegistry(listOf(local, remote), access)
val service = DelegationService(externalStore, registry)
val scheduler = serviceScope.launch {
    service.run { ref, failure -> report(ref, failure) }
}

val ref = service.submit(origin, selectedBinding, requestId, prompt)
val view = service.status(origin, ref)
if (view.state == State.COMPLETED) {
    val answer = service.result(origin, ref).answer
}
```

- 由认证上下文生成 `Origin`。从 `discover(origin)` 明确选定绑定，实例、账号、项目、模型、目录或授权变化必须轮换绑定版本。同一来源的稳定请求 ID 只允许同一绑定及原文。入队就返回引用。调度器领取独占租约，写提交意图后才调用对端。未确认的提交只尝试找回原执行，找不到时暂停，可调用 `refresh` 复核。对尚未调度的请求，`refresh` 会尝试首次派发。只读操作使用 `status`。
- 需要主 Agent 委派时，将 [registrations](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/delegation/DelegationTools.kt) 返回的注册项传入当轮 ExecutionHost。使用该轮稳定的父请求 ID。模型只可从授权快照选择目标。宿主通过 Authorizer 审批 `delegate_agent` 与 `external_cancel` 的最终参数。查询用 `external_status` 和 `external_result`。父工具回执与独立收件箱分属两个事务，父回执丢失时仍应沿用 Host 的未知操作核对流程。
- [T3 驱动](../host/src/commonMain/kotlin/cc/unitmesh/autodev/host/delegation/T3AgentProvider.kt)要求明确项目、实例及模型。[HTTP 客户端](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/delegation/T3HttpClient.kt)接收宿主提供的 MCP 地址与有效 Bearer 令牌。生产 OAuth 登录、轮换和目标白名单由接入宿主负责。委派创建独立新线程。失联后用原请求键找唯一线程的首轮。只交付最近 100 条内完整且属于原运行的助手正文。
- [本机 Codex](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/delegation/LocalCodexProvider.kt)使用只读沙箱、单次临时进程、显式模型和专属配置目录。宿主提供已配置的绝对可执行文件、工作区、独立 CODEX_HOME 和私有回执目录。保护数据库、配置与回执目录，后两者须在工作区外。成功退出且收到完整回合事件后，原子保存结果。取消只操作本实例持有的进程句柄。JVM 消失后可读取已落盘的完成回执。若此前没有留下完成回执，无法仅凭 PID 恢复控制，保留待核对。
- 扩展通过宿主显式安装。直接会话使用独立入口，不会把打开历史或续聊的权限暴露给主 Agent。

## 第二阶段如何打开已有会话

[CLI](../cli/src/main/kotlin/cc/unitmesh/autodev/cli/External.kt) 直接调用宿主，跳过托管模型配置。先执行 `./gradlew :cli:installDist`。以下示例使用已有线程，配置目录和工作区必须已经存在。设置私有状态目录，每次切换账号、权限或运行配置时轮换版本。目录中会保存请求原文和已取回的回答。

```sh
cli=cli/build/install/autodev3/bin/autodev3
export AUTODEV_EXTERNAL_STATE="$HOME/.autodev3/external"
mkdir -p -m 700 "$AUTODEV_EXTERNAL_STATE"
export AUTODEV_EXTERNAL_REVISION=v1

# Codex 使用明确指定的独立配置，目录中应已有该工作区的持久线程
export AUTODEV_EXTERNAL_CODEX_BIN="$(command -v codex)"
export AUTODEV_EXTERNAL_CODEX_HOME=/path/to/dedicated-codex-home
export AUTODEV_EXTERNAL_WORKSPACE=/path/to/repository
driver=codex

# 如使用 T3，改为 driver=t3，并由宿主注入下表的连接参数
"$cli" external "$driver" list
"$cli" external "$driver" open "$thread_id"
# 从 open 的 ref.id 取得 chat_id，发送正文使用标准输入
printf '%s' '接着说明上次的结论' | "$cli" external "$driver" send "$chat_id" request-1
printf '%s' '给出支持这个结论的证据' | "$cli" external "$driver" send "$chat_id" request-2
"$cli" external "$driver" history "$chat_id"
"$cli" external "$driver" status "$chat_id" "$execution_id"
```

| 环境变量 | 来源和约束 |
| --- | --- |
| `AUTODEV_EXTERNAL_T3_URL`、`AUTODEV_EXTERNAL_T3_TOKEN` | 可信 T3 的 HTTPS 地址，路径为 `/mcp`。本机允许 `http://127.0.0.1:端口/mcp`。由宿主提供 OAuth Bearer，避免写进命令行和项目文件 |
| `AUTODEV_EXTERNAL_T3_PROJECT`、`AUTODEV_EXTERNAL_T3_PROVIDER`、`AUTODEV_EXTERNAL_T3_MODEL` | 项目 ID、实例 ID 和模型 ID。可浏览项目内历史，续聊要求实例及模型匹配，拒绝只读和归档线程 |
| `AUTODEV_EXTERNAL_LIMIT` | 可选，每页 1 到 100，默认 20。T3 按消息，Codex 按轮。将 `next` 追加到 list，将 `earlier` 追加到 history 读取更早的记录 |

`open` 读取最近一页并绑定原生线程，不发消息。[共享会话接口](../host/src/commonMain/kotlin/cc/unitmesh/autodev/host/delegation/ConversationProvider.kt) 以 OPEN 授权历史访问，SEND 另行授权。来源、绑定版本和线程共同决定会话引用。同一会话按队首次序派发。宿主租约只约束共享同一个收件箱和会话引用的客户端，使用 Codex 时请避免其他进程同时写原生线程。

`send` 输出两行 JSON。第一行是执行引用，第二行是本次观测，完整结果可用时包含 answer。重试同一消息须保持请求 ID 和正文不变。使用新的请求 ID 会新建一轮。`status` 查询既有执行，`refresh` 可派发排在队首的消息或重新观测，`cancel` 请求停止指定执行，三者参数相同。前一轮仍在运行时，CLI 返回 QUEUED，前一轮结束后对排队的执行调用 refresh。没有独立后台守护进程。若收到 UNCONFIRMED，先在原生端核对，宿主不会猜测最新一轮、自动重发或继续派发后续消息。T3 的远程审批仍由 T3 处理。

[Codex 会话驱动](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/delegation/CodexConversationProvider.kt) 对指定目录使用 app-server。查看时只读取，发送前复核工作区、原线程 ID、空闲状态和只读沙箱。跨进程取消由持有运行的发送进程执行，确认前请保持该进程运行。强制关闭进程不能保证后台继续执行。未缓存结果按原生运行 ID 在最近 20 轮内查找，T3 在最近 100 条中查找，较早的内容可翻页查看。历史仅展示用户和助手文本，T3 截断内容标记 truncated。

### 验证与复现

```sh
./gradlew :host:jvmTest --tests '*delegation.*'
python3 docs/test-scripts/external-agent-lab.py
```

[隔离实验](test-scripts/external-agent-lab.py)在 macOS 上使用 PATH 中的 T3 Code Beta 0.1.17 与 Codex CLI 0.179.0。启动本机 T3 服务，通过一次性配对和 OAuth 接入 MCP。两条路径分别使用隔离的 Codex 配置和 SQLite，模型端是本地 Responses 模拟服务。脚本核对记忆关闭和个人线程库隔离，结束后清理本次临时目录。原生运行计数依赖上述 T3 版本的本地投影表。

[两个实机用例](../host/src/jvmTest/kotlin/cc/unitmesh/autodev/host/delegation/ExternalAgentLiveTest.kt)复用同一个调用方。接受首条请求后故意丢弃提交回执，关闭再打开委派数据库，同键重试并通过查询找回答复。随后发起另一项独立任务并取消。实测两条路径各产生一个完成和一个停止的原生运行，零重复派发。此实验重建的是委派服务与数据库连接，保留原生运行端和进程句柄。它没有验证真实模型推理、生产授权或整机断电。

CLI 验证先用 Codex exec 创建持久线程，T3 复用委派已完成的线程。每一步均新开 CLI 进程。两轮追问各带一个随机标记，模拟端按收到的标记生成不同回复，检查后一轮输入含上一轮内容。再查原生历史、同键重试、跨页读取和第二客户端取消，复查前轮结果。测试覆盖真实协议、进程和数据库，模型端为模拟。

## 先决定谁运行这一轮

**宿主保存用户可见的会话记录和执行引用，执行方管理原生线程、模型上下文、工具循环和运行结果。** AutoDev 可以直接把一段对话交给外部 Agent，也可以在自己的对话中委派一项子任务。两种入口共用一套执行协议，区别在于谁接收结果、谁能继续对话。

| 用户意图 | 谁驱动模型和工具循环 | AutoDev 需要做什么 |
|---|---|---|
| “用这个模型在我的 Mac 上改代码” | AutoDev | 选模型，给 ExecutionHost 绑定获准的机器工具 |
| “接着我 Mac 上原来的编程会话聊” | 本机原生 Agent | 关联已授权线程，每条输入创建独立执行，展示可核验的回复 |
| “请 T3 在项目 P 查一下失败原因，我继续做别的” | AutoDev 处理主对话，T3 独立处理子任务 | 返回执行引用，允许稍后查询、追问、取消及验收 |
| “在 T3 里操作 AutoDev” | AutoDev | 单独实现入站客户端适配，独立签发授权 |

判别方法很简单。断开 AutoDev 后，如果对端仍能独立完成任务，并能按原运行查结果，它就是执行方。设备能执行 shell 只说明它有工具能力。仅接受消息并返回模型输出的端点继续走 `ModelStream`。

## 三个仓库提供的依据

**AI Workforce 的本地会话有两种用途。** [设备会话](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/backend/application/session/device_execution_target.py#L174-L203)可让托管内核在指定设备使用工具。[WorkerTransport](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/backend/application/local_execution/worker_transport.py#L131-L173) 还会为一次外部操作单独申请 `runtime_turn`。提交、查进度和取结果可以是三个 LocalRun，指向同一次原生执行。最后一个 RPC 成功只证明这次交换完成。

在任务入口，[选择器](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/frontend/src/features/chat/ui/DispatchLocationSelect.tsx#L92-L114)先验证设备和会话。[ProviderExecution](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/backend/application/workspace_tasks/provider_execution.py#L63-L143) 再校验绑定摘要，保存 `pending_delegation` 后才提交。部分适配器能预先计算执行编号，重启后直接查询。[current_binding](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/backend/application/workspace_tasks/native_target.py#L48-L63) 要求唯一的 Worker 绑定。把它作为所有 Provider 的入口会排除无设备的 T3 项目和多目标连接。

**Platform → T3 走另一条路。** [provider-t3](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/plugins/provider-t3/backend/aiwo_provider_t3/__init__.py) 用 OAuth 和 MCP 直连，声明八个产品操作。[ProviderOperation](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/backend/application/agent_control/plugin_agent_provider.py#L135-L172) 分开处理连接读取、配置和执行命令。`launch` 与 `send` 都映射为提交，后续命令经 [DelegationService](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/backend/application/agent_control/delegation_service.py#L68-L114) 复核来源、授权和原执行方。反向的 [t3-environment](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/plugins/t3-environment/README.md) 把平台员工投影给 T3 客户端。两边的凭据、作用域和取消能力各自独立。

**T3 自身还多一层运行时管理。** [AdapterRegistry](https://github.com/pingdotgg/t3code/blob/d0468d4a3c6892d80bd66203d9429ea688f61fab/apps/server/src/orchestration-v2/ProviderAdapterRegistry.ts#L46-L76) 按实例解析驱动和能力。[ProviderAdapter](https://github.com/pingdotgg/t3code/blob/d0468d4a3c6892d80bd66203d9429ea688f61fab/packages/provider-core/src/server/ProviderAdapter.ts#L1217-L1275) 打开运行时，[SessionManager](https://github.com/pingdotgg/t3code/blob/d0468d4a3c6892d80bd66203d9429ea688f61fab/apps/server/src/orchestration-v2/ProviderSessionManager.ts) 管理其存活和线程恢复。[切换策略](https://github.com/pingdotgg/t3code/blob/d0468d4a3c6892d80bd66203d9429ea688f61fab/apps/server/src/orchestration-v2/ProviderSessionTransitionPolicy.ts) 根据驱动、续接身份、实例、模型和工作区决定复用、切模型、重启恢复、交接或拒绝。AutoDev 直连 T3 时只需管理 T3 暴露的线程和执行。T3 后面的 Codex 进程由 T3 自己管理。

## AutoDev 的接入点

现有 [PlatformRuntime.launch / resolve](../platform/src/main/kotlin/cc/unitmesh/autodev/platform/PlatformRuntime.kt) 会绑定工作区、解析模型和工具。[SessionSpec](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/jvm/supervisor/SessionSpec.kt) v1 要求 `modelRef`，交付按 `SAFE` 恢复。[SessionSupervisor.deliver](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/jvm/supervisor/SessionSupervisor.kt) 构造 ExecutionHost，再调用 `prompt`。直接复用这条路径会额外创建一层模型循环，也会把现有重试策略带到外部写操作。

```mermaid
flowchart TB
  Client["CLI / Gateway / 工作台"] --> Route["宿主选择会话执行方"]
  Route -->|托管对话| Managed["SessionSupervisor · 现有托管交付"]
  Managed --> Host["ExecutionHost → AgentSession → ModelStream"]
  Host -->|工具执行| Env["ExecutionEnv · 本地或 Worker"]
  Host -->|获准的子任务| Delegate["DelegationService · 宿主授权与执行引用"]
  Route -->|外部对话| Delegate
  Delegate --> Journal["独立执行队列 · 意图、回执、下次查询"]
  Journal --> Driver["按实例解析的 AgentProvider"]
  Driver --> T3["T3 适配器 → OAuth / MCP"]
  Driver --> Native["本机适配器 → 本地进程或 Worker"]
  Driver --> Cloud["云任务适配器 → 服务 API"]
  Journal --> View["已提交的会话事件、结果与证据引用"]
  View --> Client
```

独立委派和直接对话已接入同一服务，分流发生在编译托管配置和分配机器之前。保留 v1 托管会话，新增带版本的 `ExternalSessionSpec`，仅存主体、工作区、授权目标引用和策略版本。外部项目可以没有本地目录。已有 `spawn_agent` 继续创建托管子 Agent。[现有子 Agent 配置](../platform/src/main/kotlin/cc/unitmesh/autodev/platform/AgentConfig.kt) 默认开启一组工具，[stopAgent](../platform/src/main/kotlin/cc/unitmesh/autodev/platform/PlatformRuntime.kt#L732-L749) 会遍历子会话输入。外部派发要单独授权，取消范围只到指定执行。

| 位置 | 建议职责 | 保持的边界 |
|---|---|---|
| `host/commonMain` | AgentProvider 端口、能力、授权绑定、执行引用、回执校验与状态转换 | 不依赖具体 SDK、网络、数据库或进程 |
| `durable` | 复用租约、文档、队列和原子提交 | 不识别 T3、Codex 或凭据 |
| `host/jvmMain` | 调度一次外部操作，恢复后核对回执，管理可选的本机进程 | 与托管 prompt 的重试规则分开 |
| `platform` | 登记连接实例、项目授权、密钥引用、确认策略和产品适配器装配 | 模型目录仍只描述模型，产品设置由相应插件提供 |
| `worker` | 发布获准的本机能力，验证设备、工作区和操作范围 | 设备断开不能代替原生运行终态 |
| `gateway`、CLI | 接收用户命令，按授权投影会话和执行详情 | ACP SDK 留在 CLI。JS、Wasm、Android、iOS 可消费网关，未注入本机能力时明确禁用 |

## 一套最小执行契约

下列 Kotlin 是后续多目标会话的设计草图，第一阶段实际签名见上方共享契约。宿主从认证请求构造 `Origin`，按当前授权解析短期 `BoundTarget`。调用者只持有不透明引用，不能传入账号、命令行、密钥、任意 URL 或本机路径来扩权。

```kotlin
interface AgentProvider {
    suspend fun discover(scope: AuthorizedScope): List<Target>
    suspend fun submit(target: BoundTarget, intent: Submission): SubmissionReceipt
    suspend fun observe(target: BoundTarget, run: NativeRunRef): Observation
}

interface ResultReader {
    suspend fun result(target: BoundTarget, run: NativeRunRef): ResultPage
}

interface ExactCancellation {
    suspend fun cancel(target: BoundTarget, run: NativeRunRef): CancelReceipt
}

interface SubmissionLookup {
    suspend fun lookup(target: BoundTarget, key: OperationKeyRef): LookupResult
}
```

发现结果按目标声明能力。可执行动作取驱动实现、实例当前能力、目标授权、来源策略和本次确认的交集。需要可交付结果的任务必须具备结果归属能力。只读目标仍可列出。续聊、插话、分叉、审批回传、模型配置和事件流各自可选。缺少精确取消时隐藏或拒绝该操作，不能扩大为关闭线程。

| 身份 | 生命周期和用途 |
|---|---|
| `Origin` | 组织、工作区或项目、实际发起人、来源种类及来源会话或任务。个人授权和工作区授权使用同一契约，自动化不能继承交互用户凭据 |
| `ProviderInstance` | 同一驱动可注册多个实例。实例持有连接与凭据引用，变更时记录版本 |
| `BindingRef` | 宿主绑定来源、实例、目标、授权版本及可选设备范围。列出多个目标时要求明确选择，不能默认取首项 |
| `ConversationRef` | 宿主对话映射到一个版本下的原生线程。一次性任务可没有线程。已有线程须验证项目、权限与归属 |
| `ExecutionRef` | 一次被受理的意图对应一个宿主引用，内部关联原执行方、绑定快照、原生运行标识及尝试。原生编号尚未返回也能查待核对状态 |
| `Exchange` | 一次提交、读取或中断的网络请求或设备租约。凭据和短期连接在操作结束时释放 |

所有读取、写入和返回结果前复核授权。暂停新派发时可按策略保留旧执行的观察和取消。撤权、跨项目或换账号时旧引用不能再访问远端，保留最小审计记录并提示远端可能仍在运行。宿主确认绑定最终目标、动作、全文、附件摘要及模型选项。远端工具审批由原执行方处理，只有明确声明且能关联原请求时才允许宿主回传决定。

## 追问、重启与切换

以用户“在 T3 的 P 项目检查失败测试，再追问修复方案”为例。以下编号仅为示意。

1. 宿主发现项目 P，用户确认目标、选定模型和首条消息。调用 `submit(New, K1)` 并得到线程 T、运行 R1。宿主将对话 C 绑定到 T，将 E1 绑定到 R1。
2. 用户追问时提交 `submit(Continue(C), K2)`。保持 T，获得 R2 和 E2。系统重试第二条消息时复用 K2。用户有意再发一次相同文本时生成 K3。操作键不能单靠消息内容生成。
3. E1 的迟到回复只更新 E1。读取 E2 时必须匹配 T 和 R2。T3 的[结果过滤](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/plugins/provider-t3/backend/aiwo_provider_t3/control.py#L297-L316)还排除子代理、非本线程和截断的消息。若完整原文已经不在读取窗口，保留“执行完成，结果缺失”，给出原线程入口。
4. 用户取消 E2 时只传 T 和 R2。T3 的 [interrupt 契约](https://github.com/pingdotgg/t3code/blob/d0468d4a3c6892d80bd66203d9429ea688f61fab/packages/contracts/src/orchestratorMcp.ts#L837-L850) 中 `stop=true` 会忽略指定运行，因而精确取消必须使用 `stop=false`。若 R2 先完成，保留完成结果并记录取消未生效。

外部会话支持多轮后，对同一会话按顺序投递，一次只让一个运行处于未决状态。待发输入在宿主队列可撤回，插话和远程排队分别协商。若另一个客户端也在原生线程发消息，宿主租约只能约束自己的写者。共享线程需要对端提供可归属的运行回执，否则只能查看或另开线程。

| 变化 | 决策 |
|---|---|
| 客户端重连或 Worker 重新上线 | 先复核原绑定并观察已有执行，避免发送第二份消息 |
| 原线程空闲、身份与续接能力匹配 | 复用原线程。运行时需要重启时由驱动恢复，再校验原生线程身份 |
| 切换模型 | 由适配器判定能否下一轮生效、重启恢复或需交接。默认值变化不改写已确认的请求 |
| 切换账号、项目或驱动，或从历史分支继续 | 无法证明原生连续性时，经过重新授权与用户确认后创建新对话，交接任务摘要、选定证据和来源引用。旧执行仍归原执行方 |
| 线程不存在、权限失效、当前执行归属不明 | 停止自动投递并说明原因。禁止静默换机、换账号或回退到托管模型 |

## 如何在崩溃后保证不重复派发

**在外部调用之前留下意图，在回执缺失时先核对。** 目标是防止宿主盲目重发。对端没有去重或查询契约时，无法同时承诺绝不重复和自动完成。

1. 宿主在来源会话内用稳定请求 ID 占位，冻结目标和授权版本。子任务再加稳定的委派序号，避免一个请求内多次委派相互覆盖。按身份、目标与操作键定位，另存规范化参数摘要。相同键改参数直接冲突，切换授权后不得把旧请求解释为新的派发。
2. 子任务用独立的外部会话队列，避免远端等待阻塞主对话。来源提交和子队列写入跨会话时，先在来源事务写待投递记录，按确定的子会话 ID 和请求 ID 幂等入队，再确认已接收。崩溃后只补齐入队。主对话工具回执表示宿主已受理，外部结果单独更新。
3. 在外部会话的写租约下写入 `submitting`、操作键和可提前计算的原生编号。提交事务后才执行网络调用。调度器接管已开始的提交时先查原执行。原调用若迟到，旧租约不能提交结果。远端是否已产生副作用需要原执行方证明。
4. 用 [DurableTransaction](../durable/src/commonMain/kotlin/cc/unitmesh/autodev/durable/DurableStore.kt) 一次提交执行文档、对话投影和 [Inbox](../durable/src/commonMain/kotlin/cc/unitmesh/autodev/durable/SessionInbox.kt) 的下次查询时间。释放设备与写租约，按退避时间重新领取。推送只负责提前唤醒核对。未知结果可用空到期时间暂停队首，提供显式复核入口。取消意图持久化并唤醒对应执行，不能排在它自己后面。
5. [DurableWorkflow](../durable/src/commonMain/kotlin/cc/unitmesh/autodev/durable/workflow/DurableWorkflow.kt) 的 `AT_MOST_ONCE` 接管可进入 `Verify`，适合保护单次提交。现有 `WAITING` 用于审批，`UNKNOWN` 是该工作流终态。外部轮询和人工复核需单独维护执行文档和唤醒机制，不能把远端等待塞入托管交付的 `SAFE` 重试。

| 回执缺失时已证实的能力 | 允许的恢复动作 |
|---|---|
| 提交前可确定原生任务 ID | 按原 ID 查询。如 [Codex CLI 适配器](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/plugins/provider-codex-cli/backend/aiwo_provider_codex_cli/adapter.py#L58-L84) |
| 可按请求键找回唯一执行 | 验证目标和原运行后补齐回执。一次未命中可能仍在途中 |
| 对端明确保证同键同参重放并返回原运行 | 仅在同一身份、有效窗口及当前授权下允许同键重发。不可换键 |
| 只有最新消息、匹配多条、去重期限已过或能力未知 | 保留 `unconfirmed`，不自动重发，不猜测运行，不取消整个线程 |

T3 是区分这些能力的例子。[上游 sendToThread](https://github.com/pingdotgg/t3code/blob/d0468d4a3c6892d80bd66203d9429ea688f61fab/apps/server/src/mcp/OrchestratorMcpService.ts#L4928-L5003) 从请求键生成稳定的消息与命令 ID，事件保留情况会影响重放时的内容校验。[Platform 插件](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/plugins/provider-t3/backend/aiwo_provider_t3/control.py#L179-L247) 先[持久化请求摘要](https://github.com/WeiJiLab/aiworkforce-platform/blob/f91ba07aad41180e421799f668a13f33440c647b/plugins/provider-t3/backend/aiwo_provider_t3/receipts.py#L55-L84)，只自动找回符合条件的首轮，追问丢回执保留待核对。首版沿用这个保守行为。仅凭存在 `clientRequestId` 字段无法承诺已部署版本的重放语义。

## 状态和验证

客户端分别展示连接可用性、运行状态、取消确认、交付完整性及验收结论。例如“设备离线 · 上次观测正在运行 · 取消待确认 · 暂无结果”。保留观测时间和原运行引用。远端待审批时指向原产品。完整回复也只证明结果可读，测试通过需要独立的日志、版本与证据，人工验收由用户决定。

外部运行的状态保存在执行文档。用户可见消息按会话树规则写入已提交日志，状态增量另行投影。[StoreConversationView](../gateway/src/main/kotlin/cc/unitmesh/autodev/gateway/ConversationView.kt) 当前读取日志和分支选择，单写文档不会把运行详情送给客户端。需要新增按执行引用查询的读模型，重连按游标补读。长历史分页读取，主对话默认只接收摘要和可追溯的结果引用。

### 建议分三步交付

1. **独立委派，已实现。** 同一调用方接入 T3 直连与本机 Codex 进程。覆盖同键并发、提交后断线、服务重建、撤权、错误回执和精确取消。
2. **直连已有会话，已实现。** CLI 支持发现已有线程、打开、续聊、历史分页与多客户端重连。验证第二轮回执丢失不会重发、第一轮迟到不能覆盖第二轮。用真实 T3 和隔离的本机 Agent 分别验收，核对原生运行数量。只有本机任务回执的适配器继续只提供单次委派。
3. **共享入口与扩展。** CLI、工作台和自动化复用宿主命令，分别授予权限。再按真实协议加入原生事件流、插话、审批回传和交接。AI Workforce 可先把任务入口对“唯一 Worker”的约束下沉为设备目标校验，复用现有 DelegationService，在保留原有来源权限的前提下逐项开放直连任务。

评审的首要验收场景是用户委派后继续主对话，再向原线程追问，随后断线重连并取消第二轮。必须能证明首轮和第二轮各自只派发一次，原线程没有被整体停止，权限变化不会泄露原结果，且主对话不受外部等待阻塞。
