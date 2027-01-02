# AutoDev 4 云端会话与可恢复执行

本版在 `:durable` 增加 [Kotlin Multiplatform 工作流包](../durable/src/commonMain/kotlin/cc/unitmesh/autodev/durable/workflow/DurableWorkflow.kt)，沿用 AutoDev 的会话树、任务、租约和回执。在 JVM 上，服务可以显式安装 [cloudGateway](../gateway/src/main/kotlin/cc/unitmesh/autodev/gateway/CloudGateway.kt)，独立运行 [SessionSupervisor](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/jvm/supervisor/SessionSupervisor.kt)。现有本地 CLI、ACP 和同步 Gateway 继续使用原入口。生产构建没有引入 Temporal 或 DBOS。

## 为什么采用短工作流

一次用户提交对应一个工作流。会话和工作区可以保留多轮，HTTP 连接的生命周期由客户端决定。模型与工具的顺序仍由 AgentLoop 控制。这样，模型回答已经归档、但进程还没来得及确认队列时，新进程可以直接认领这份结果。

| 一手资料 | 能确认的设计与取舍 |
|---|---|
| [Cursor Cloud Agents 工程复盘](https://cursor.com/blog/cloud-agent-lessons) | Cursor 明确提到使用 Temporal，并从长生命周期工作流调整为按任务结束的短工作流。对话存储和流式传输独立演进。 |
| [Claude Code 网页版](https://code.claude.com/docs/en/claude-code-on-the-web)、[Remote Control](https://code.claude.com/docs/en/remote-control)、[Anthropic Managed Agents](https://www.anthropic.com/research/managed-agents) | 网页版和本机远控的执行位置不同。Managed Agents 介绍了会话、执行循环与环境分离。未找到 Anthropic 确认 Claude Code 生产后端使用 Temporal 的一手材料。[Temporal 对 Claude Agent SDK 的集成](https://docs.temporal.io/develop/python/integrations/claude-agent-sdk)说明开发者可以自行接入。 |
| [Temporal Java SDK 与 Kotlin 扩展](https://github.com/temporalio/sdk-java)、[pi-temporal 的保证](https://github.com/temporalio/pi-temporal/blob/09d7c82576eeb34656403e692354bedf5e8e1fbd/docs/guarantees.md) | JVM 上可通过 `temporal-kotlin` 使用确定性工作流和 Activity。需要部署或托管 Temporal 服务。以后若跨服务补偿、海量计时器和多版本回放成为主要成本，再评估把调度迁入 Temporal。 |
| [DBOS Transact Java 的 Kotlin 扩展](https://github.com/dbos-inc/dbos-transact-java/blob/8b5587830cea7d32e685c457c5b252f99f9616b1/transact/src/main/kotlin/dev/dbos/transact/DBOSExtensions.kt) | PostgreSQL 上的嵌入式 JVM 方案支持 `runStep` 和 `startWorkflow`。AutoDev 已有提交与回执事务，再维护一套步骤历史会增加核对成本。 |
| [Restate Kotlin](https://docs.restate.dev/develop/java/services)、[Infinitic](https://docs.infinitic.io/)、[Koog Persistence](https://docs.koog.ai/features/agent-persistence/) | 可分别借鉴按键串行、分布式任务调度和 Agent 图检查点。前两者需要额外服务，采用 Koog 还需要划分两套 Agent 状态的归属。 |

前期同机对照中，自研、Temporal、DBOS 三种编排在无回执保护的追加操作后崩溃，重试都追加了第二次。加上相同的意图和回执核对后，三者都能保留未知状态。基于该结果，本版把可重放的界限放在应用层。仓库内的[复现实验](test-scripts/autodev4-cloud-lab/README.md)只运行已合入的 AutoDev 实现。

## 服务如何接入

```mermaid
flowchart LR
    Client[客户端] -->|提交、审批、查询| Gateway[受鉴权保护的 Ktor 路由]
    Gateway -->|入队| Store[(PostgreSQL 或 SQLite)]
    Store -->|已提交对话与双游标| Gateway
    Gateway -->|SSE| Client
    Supervisor[SessionSupervisor] -->|扫描队首、领取租约、提交检查点| Store
    Supervisor --> Factory[HostFactory]
    Factory -->|受信任的模型与工具能力| Host[ExecutionHost]
    Supervisor -->|原 requestId| Host
    Host -->|会话、子任务、回执| Store
    Host --> Agent[AgentSession 与 AgentLoop]
    Agent --> Model[模型服务]
    Agent -->|工具经 Host 授权| Worker[工作区或独立 Worker]
```

1. 服务端选择 `SessionInboxStore`。PostgreSQL 用数据库时钟判断租约、到期时间和审批期限，SQLite 适合同机持久化，内存实现用于嵌入式测试。可写连接打开时创建 `session_inbox` 及队首、到期索引。旧会话不会自动托管。
2. 在受信任的管理流程中调用 `supervisor.provision(spec)`。`SessionSpec` 固定会话 ID、主体、执行目标、工作区及版本、模型与策略引用。只对未使用的会话初始化，相同配置可以重试。会话 ID 在库内全局唯一。配置引用中不可放凭据。
3. 由服务实现 [HostFactory](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/jvm/supervisor/SessionSpec.kt)，按引用解析凭据、检查当前权限和工作区版本，返回允许的工具、模型流、授权器及资源释放函数。工作区版本的实际校验由工厂负责。只有确认可安全重复且没有写入的工具才可声明为 `READ`。
4. 多会话服务应在服务级协程中使用 `supervisor.run { sessionId, failure -> … }`。它默认并发 4、每 250 毫秒扫描，按会话隔离异常。每页各会话最多交付一个队首。调度器记录本轮开始时的最大入队位置，到达后从头扫描，持续入队也能回访刚解锁的旧请求。异常回调应避免抛错或记录敏感内容。停服时取消并等待调度协程退出，再关闭存储。

   单会话嵌入和重启测试可用 `drainOnce()` 执行一轮。首个异常会终止该轮并传给调用方。如果最早的会话在领取前持续出错，例如配置无法解码或会话无法打开，反复调用可能一直阻塞后面的会话。`HostFactory` 在领取后解析能力，解析失败会消耗 `maxAttempts`，预算耗尽后再次领取只核对已有结果，无法确认完成时将该队首设为 `FAILED`。
5. 在独立的 Ktor 应用上安装 `cloudGateway(supervisor, authenticate = authenticate)`。鉴权函数验证请求后返回可信主体。HTTP 与执行端可以分进程连接同一数据库，见[运行示例](test-scripts/autodev4-cloud-lab/src/HttpProbe.kt)。客户端断开只结束订阅。服务需要自行配置 TLS、身份系统、资源配额和隔离执行环境。不要向外暴露旧的本地路由。

## 客户端协议

日常使用可直接启动[个人会话服务](REMOTE-SESSIONS.md)，通过网页或 `autodev3 attach` 接续。下面列出通用云端路由，个人服务还提供设备配对、会话发现和文本快照。

也可通过[多终端交接实验](test-scripts/autodev4-cloud-lab/HANDOFF.md)启动只监听回环地址的网关，在另一台机器经 SSH 继续同一会话。实验入口只在显式运行时编译，未增加普通 CLI 子命令。

下表中 `{id}` 为服务端已配置的会话，`{request}` 为该会话内由客户端生成的稳定请求 ID。每次请求和 SSE 重连都要鉴权。未认证返回 401，其他主体的会话和不存在的会话都返回 404。

| 方法和路径 | 请求或响应 |
|---|---|
| `POST /v1/sessions/{id}/submissions` | 提交 `{"requestId":"r1","text":"检查当前改动"}`。持久化后返回 202、`Location` 和状态。相同 ID 与文本重发沿用原句柄，文本冲突返回 409。客户端不能指定执行目标。 |
| `GET /v1/sessions/{id}/submissions/{request}` | 返回 `status`、`attemptId`、`untilMillis`、`answer` 等字段。只有完成的请求返回归档回答。 |
| `POST /v1/sessions/{id}/submissions/{request}/decision` | 提交 `{"id":"decision-1","approved":true}`。首次和相同决定重发返回 200。冲突、已关闭或租约忙返回 409，重新查询状态后再决定是否重发。 |
| `GET /v1/sessions/{id}/watch` | SSE 发送对话快照和增量。每个客户端有独立有界队列，慢客户端不会阻塞执行或其他订阅者。队列溢出时发送 gap/resync 后断开。重连使用 `Last-Event-ID` 的 `journalSeq:revision`，也可用 `afterSeq` 或 `after_offset`。兼容 `/sessions/{id}/watch`。审批及队列状态通过上面的查询接口读取。 |

`QUEUED` 表示已受理。只有到达队首后才开始计算可选的请求级审批期限。`WAITING` 会释放租约，恰好到期时超时优先。批准只允许继续处理这一请求，工具仍按最终参数授权。`READY`、`RUNNING`、`VERIFYING` 表示等待领取、执行和核对。`DENIED`、`TIMED_OUT`、`CANCELLED` 和 `COMPLETED` 会让后续请求可调度。`UNKNOWN` 或 `FAILED` 保留队首并停止自动推进，后续请求保持排队。运维人员需先核对原操作和会话证据。本版没有提供人工解除阻塞的 API。

## 恢复协议

通用 `DurableWorkflow` 只处理有版本的顺序阶段。`start` 校验定义、输入和已完成阶段，`claim` 在事务中记录代次，提交后才能执行 I/O。`Phase.Step` 默认 `AT_MOST_ONCE`，接管只能得到 `Dispatch.Verify`。没有证据就调用 `unknown`。只有显式 `SAFE` 步骤可在预算内重新执行。`complete` 可以在同一事务中提交证据和下一个状态。`cancel` 对已经领取的非安全步骤保留不确定性。升级定义需要保留旧版本或显式迁移。

Supervisor 的工作流保存队列位置和请求引用。每次转移在同一个受租约保护的事务内写检查点并更新队首。另一个请求可以在推理期间入队。候选扫描不授予执行权，实际交付前重新获取会话租约、校验绑定并复查队首。模型和 Worker 调用期间不持有数据库事务。

| 崩溃或重试位置 | 处理方式 |
|---|---|
| 已入队，尚未交给 Host | 用相同 `requestId` 交付。默认最多领取执行三次，预算耗尽后只核对归档。 |
| 模型已返回，消息尚未提交 | 根据原 attempt、选中叶、用途、provider 和 model 复用仍未结束的模型任务，递增 `attemptNo` 并记录租约代次。可能再次请求模型并产生费用。 |
| 已记录工具调用，缺少工具结果 | 已完成的匹配读取复用保存结果。未完成的读取可按当前授权重新执行。写入和进程操作需要匹配的任务归属、参数与签名、已完成回执。无法证明时停止。 |
| 写操作传输失败 | 受管会话中含写入或进程调用的批次串行执行。未决回执阻止进一步写入和模型请求。即使文件符合期望、独立测试通过，结果仍可能是 `UNKNOWN`。 |
| Host 已提交，队列未确认 | 核对提交、父任务、选中叶 ID 与末条消息，复用结果。即使兄弟分支内容相同也不代为确认。 |
| 旧会话连续接管 | 同步 Gateway 用 `resumeIfNeeded` 检查活动提交和选中分支。仅清理可证实已完成提交下仍在等待的直属前台安全模型任务。后台任务与不确定的写入不随之清理。 |

租约只能拒绝过期提交，无法撤回已经发到外部的请求。当前每会话单写者，多个会话共享工作区时需要宿主另行协调。独立 Worker 把调用状态写入本地 SQLite，重启后未完成调用变为 `UNKNOWN`，可通过 invocation 查询接口核对。个人服务支持短时配对与设备退出。跨主机高可用、工作区迁移、逐工具异步审批、云端插话与取消接口、人工核对界面均未覆盖。
