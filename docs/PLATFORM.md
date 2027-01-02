# 托管 Agent 平台

AutoDev 4 在现有 `cloudGateway`、`SessionSupervisor` 和 Durable 回执之上增加 `:platform` 控制面，以及 `:worker` 的出站机器守护进程。本地 CLI 与 ACP 入口保持不变。

对照能力来自托管 Agent 平台的常见需求：组织与项目、密钥、机器、工具审批、事件流和自托管启动。实现留在本仓库的 Kotlin/JVM 模块中，不引入 Omnara 的 Go 控制面。

## 启动

```sh
./gradlew :platform:installDist :worker:classes
export AUTODEV4_PLATFORM="$PWD/platform/build/install/autodev4-platform/bin/autodev4-platform"
"$AUTODEV4_PLATFORM" --data-dir "$PWD/.tmp/platform" --port 8080 --faux
```

`--faux` 使用本地固定回复，便于无模型密钥时验收控制面。生产环境去掉该开关，并在组织中配置模型供应商与密钥。`--allow-private-network` 仅用于本地测试 webhook 与 MCP。本地或池机器上的 shell 默认关闭，因为命令会以平台进程用户运行；只有受信任的单租户部署才应加上 `--allow-local-shell`。

也可以用 Compose 启动同一入口：

```sh
docker compose -f compose.platform.yaml up --build
```

示例配置见 [`examples/platform-agent/agent.json`](../examples/platform-agent/agent.json)。

打开 [http://127.0.0.1:8080](http://127.0.0.1:8080) 使用控制台。首次部署调用 `POST /api/v1/bootstrap`。

## DeepSeek

平台通过 DeepSeek 的 OpenAI 兼容接口访问模型。`GET /api/v1/provider-catalog` 中的 `deepseek` 项默认 `api` 为 `openai-completions`，`base_url` 为 `https://api.deepseek.com`，默认模型为 `deepseek-flash`。创建组织供应商时可以省略 `api` 和 `base_url`，平台会填入上述默认值。

密钥只通过组织 secret 保存，再把 `secret_id` 绑到供应商。创建或编辑密钥时必须显式声明 `allowed_hosts`。未配置 `allowed_hosts` 的密钥会失败关闭：Egress 代理拒绝注入，不会把真实凭据发往任意主机。宿主在模型请求里注入凭据，事件、日志和控制台响应都不回显密钥。供应商必须 grant 给项目后，Agent 才能使用。控制台的密钥表单包含 `allowed_hosts` 字段，可用 API `POST /api/v1/orgs/{org}/secrets` 与 `POST /api/v1/orgs/{org}/secrets/{id}` 写入同一字段。

```sh
# 去掉 --faux 后启动平台，再用组织管理员 token 配置
curl -s http://127.0.0.1:8080/api/v1/provider-catalog
# POST /api/v1/orgs/{org}/secrets  {"name":"deepseek","value":"<从环境或密钥库读取>"}
# POST /api/v1/orgs/{org}/model-providers  {"name":"deepseek","secret_id":"<secret-id>"}
# POST /api/v1/orgs/{org}/projects/{project}/grants  {"kind":"provider","resource_id":"<provider-id>"}
```

Agent 配置示例见 [`examples/platform-agent/deepseek-agent.json`](../examples/platform-agent/deepseek-agent.json)：

```json
{
  "instruction": "You are an engineering assistant. Answer clearly.",
  "model": { "provider_config": "deepseek", "name": "deepseek-flash" }
}
```

本地 CLI 仍可用仓库根目录的 `.env` 与 `DEEPSEEK_API_KEY`，见[使用说明](usage.md)。平台路径不读取该文件，只使用组织 secret。真实模型验收可运行 `python3 docs/test-scripts/autodev4-platform-deepseek-smoke.py`，脚本只从环境读取密钥，默认测试与 CI 不执行该付费调用。

## 调用日志、事件流与工作区

平台把本地和远端机器上的文件、搜索与进程调用记入 `invocations.db`。查询结果包含 `state`、`input_summary`、`started_at`、`ended_at`、`exit_code`、`output_summary` 和 `error`。`RUNNING` 表示仍在执行；Worker 或平台重启后，未完成记录变为 `UNKNOWN`，需要先核对再决定是否重试。

## 机器

自带机器先在 API 创建记录，保存一次性 token，再在目标机器运行：

```sh
export AUTODEV4_MACHINE_TOKEN='mdt_...'
./gradlew :worker:runDaemon --args="--api-url http://127.0.0.1:8080 --workspace /absolute/path --allow-shell"
```

守护进程只向外连接。机器离线时，绑定该机器的工具调用显式失败，不会改到另一台机器。Worker 与 Daemon 的默认调用日志目录在用户主目录下，按工作区真实路径区分，不要求工作区父目录可写。同一日志库同时只允许一个进程持有。`local` 机器池在平台本机目录创建工作区，用于自托管和测试。第三方沙箱账号需要宿主自行接入提供方凭据。

## API 与 MCP

- OpenAPI：`GET /api/openapi.json`（覆盖现有公开路由，并给出稳定 JSON 请求/响应 schema）
- 启动 Agent：`POST /api/v1/orgs/{org}/projects/{project}/agents`
- 发送输入：`POST .../agents/{agent}/inputs`
- 事件：`GET .../events` 与 `GET .../events/stream`
- 审批与提问：`GET .../interactions`、`POST .../interactions/{id}/resolve`
- 平台 MCP：`POST /mcp`
- 健康检查：`/healthz`、`/readyz`、`/metrics`

命令行：

```sh
"$AUTODEV4_PLATFORM" cli login http://127.0.0.1:8080
# 非交互：cli login http://127.0.0.1:8080 owner@example.com password
"$AUTODEV4_PLATFORM" cli launch examples/platform-agent/agent.json "检查仓库"
"$AUTODEV4_PLATFORM" cli chat <agent-id>
```

## 工具与权限

Agent 配置支持 JSON 或 YAML。工具权限为 `always_allow`、`always_ask`、`always_deny`。`always_ask` 会打开交互，直到控制台或 API 给出决定。内置工具包括文件与搜索、`web_search`、`web_fetch`、`web_request`、`ask_question`、进程工具、调度、存储、skill、子 Agent、自定义工具和 MCP 代理。`web_fetch` 只允许 GET 与 HEAD，属于只读工具，默认拒绝回环与私网地址。POST、PUT、PATCH、DELETE 必须走单独的 `web_request`，该工具登记为写入效果并在崩溃恢复时核对回执。超过 50KB 的抓取结果会存成 artifact，并返回预览。

受控出站 HTTP 走平台 Egress 凭据代理。Agent 和工具只能看到 `{{secret:<id>}}` 占位符，真实密钥只在代理出站时从现有 AES-GCM 密钥库读取并注入。注入要求目标主机出现在该密钥的显式 `allowed_hosts` 中；名单为空或不在名单上的主机一律拒绝，失败关闭。占位符只能出现在 URL 路径或查询中，不能改变目标主机；校验主机、允许名单和 SSRF 之后才替换占位符。跨主机重定向会去掉已注入凭据，包括此前写入 URL 查询或路径的真实密钥及其百分号编码形式，不会把密钥带到另一台主机。默认拒绝回环和私网 SSRF 目标；测试可以显式允许本地 mock 服务。响应、事件和日志会自动抹去已注入的真实凭据。Agent 配置可用 `egress.allowed_hosts` 再收紧该 Agent 的出站主机，MCP `tools/list` 与后续调用同样遵守该名单。容器执行环境是可选的 `ExecutionEnv` 后端，默认不替代本地机器或出站守护进程。

一个 Agent 可以绑定多台机器。`machine_sources` 里的自带机器和机器池必须先 grant 给项目。`switch_machine` 切换当前机器；目标离线时显式失败。输入可以带图片或其他附件，平台把它们存成 artifact，并在提示中给出引用。小于 32KB 的图片会以内联 data URL 交给模型。

自定义工具进入 `ready` 后，由外部系统 `POST .../tool-calls/{id}/result` 提交结果。

`run_command` 在本地机器上以后台进程运行。`wait_ms` 为 0 时立即返回 `process_id`，随后可用 `read_process`、`write_process`、`watch_process`、`stop_process`、`list_processes` 跟进。容器机器上的 `run_command` 进入该容器的执行环境，不会在平台宿主机上启动 shell。

Slack、Discord、GitHub 集成会把供应商事件归一成 Agent 输入，并记录 actor。Slack 使用 `X-Slack-Signature`，GitHub 使用 `X-Hub-Signature-256`，Discord 使用应用公钥校验 Ed25519 签名。入站 `signing_secret` 仍可写在集成 settings 中，也可以改用组织 secret 的 `signing_secret_id`；两者不能同时提供。使用 `signing_secret_id` 时必须先把该 secret grant 给项目，创建和每次验签都会检查授权。由已验签入站事件启动的 Agent，会保存该来源的 Slack `thread_ts`/`ts`、Discord 频道与消息、GitHub issue/PR 评论上下文；该会话随后通过同一集成的 `int__<name>__post_message` 回复时默认回到原线程。入站线程与当前集成匹配时，会先清掉固定配置里的 `message_id`、`thread_ts`、`issue_number`、`pull_number` 和 `comment_id`，再写入来源字段；GitHub 事件如果没有 issue/PR 编号，不会把配置中的 issue 和来源仓库拼在一起。通过其他集成发送时，仍使用该集成自己的固定目标。只有不是由入站事件启动的 Agent，才使用集成 settings 里的固定频道、仓库和 issue/PR。模型不能通过工具参数改写发送目标。集成会忽略自己发出的入站事件并返回成功确认，避免回复再次启动 Agent。Slack 识别 `bot_id` 与 `subtype=bot_message`，Discord 识别 `author.bot`；PAT 或无法仅凭 bot 标记识别的账号，需要在 settings 中配置 `bot_user_id`、`bot_id`、`bot_login` 或 `account_login`。

出站投递由 `int__<name>__post_message` 和平台内部的集成发送路径完成。凭据只通过组织 secret 引用：先 `POST /api/v1/orgs/{org}/secrets` 写入 token 或 webhook 密钥，并声明 `allowed_hosts`，再 grant 给项目，最后在集成 settings 里填写 `secret_id`。平台不会把真实 token 写进事件、工具结果或日志。缺少 `secret_id`、密钥未授权、集成被禁用，或供应商返回失败时，调用显式失败，不会记成已发送。

```json
{
  "name": "slackbot",
  "kind": "slack_thread",
  "settings": {
    "signing_secret_id": "<inbound-secret-id>",
    "secret_id": "<bot-token-secret-id>",
    "channel": "C123",
    "profile_id": "<existing-agent-profile-id>",
    "bot_user_id": "<slack-bot-user-id>"
  }
}
```

普通 Slack / Discord / GitHub 入站事件通常不带 `config` 或 `profile`。`profile_id` 必须指向项目中已存在的 Agent 配置档，入站处理才会用它启动 Agent。

- Slack：`secret_id` 指向 bot token，必填 `channel`；默认请求 `https://slack.com/api/chat.postMessage`。
- Discord：`secret_id` 指向 bot token，必填 `channel_id`；默认请求 Discord API `/channels/{channel_id}/messages`。
- Agent 配置需要启用对应的 `int__<name>__post_message` 工具后，模型才能调用出站投递。
- GitHub：`secret_id` 指向 token，必填 `owner`、`repo` 和 `issue_number` 或 `pull_number`；默认在对应 issue/PR 下创建评论。
- 自定义：必填 `webhook_url` 与 `secret_id`，平台对 JSON 正文做 HMAC，并放在 `Webhook-Signature`。

Slack / Discord / GitHub 的目标主机固定为官方 API。`api_base` 只允许官方主机，或在 `--allow-private-network` 下指向本地测试服务，避免把适配器变成开放代理。自定义 webhook 与其它出站 HTTP 一样走 SSRF 检查；密钥的 `allowed_hosts` 为空或不包含目标主机时失败关闭。默认测试用本地假 HTTP 服务验收投递合同。真实 Slack / Discord / GitHub App 账号验收尚未执行。

## Managed Agent 控制面

`:durable` 的租约和 fencing token 是唯一执行权威。`SessionSupervisor` 只领取并投递收件箱，`PlatformRuntime.drainOnce` 把执行交给 Supervisor。`Maintenance` 只做输入投递、审批到期、webhook 和机器健康检查，不另开调度器。`:worker` 守护进程的 heartbeat / poll 只证明机器在线，不授予会话执行权。

Run 处于 `RUNNING` 而原 executor 消失时，新的 Supervisor 在租约过期后领取同一会话。`AT_MOST_ONCE` 步骤只能核对，不能重做。无法确认副作用时进入 `UNKNOWN` 并阻塞队首。人工核对接口是 `POST .../runs/{request}/reconcile`，只记录审计结果并解除队首，不重新执行原操作。核对标记绑定到本次已核对的 requestId 和当时未确认的 receipt 集合，同会话后续新的未确认回执仍会进入 `UNKNOWN`。

运行中的请求通过持久 cancel signal 取消。取消方不抢占执行租约；正在运行的 executor 在步骤、模型和工具边界看到该信号后中止，并收束到 `CANCELLED`。若取消时仍有未核对的写入回执，终态保持 `UNKNOWN`。重复取消是幂等的。

执行环境通过 `ExecutionEnv.capabilities` 声明四层恢复和隔离能力：

| 字段 | 本地机器 | 出站 BYO 机器 |
|---|---|---|
| 历史恢复 `history_recovery` | 是 | 是，日志在控制面 |
| 逻辑恢复 `logical_recovery` | 是 | 是 |
| 现场恢复 `live_recovery` | `semantic_continuation` | `none` |
| 副作用安全恢复 `side_effect_safe_recovery` | 是，靠回执 | 是，靠控制面回执 |
| 凭据出口 `credential_egress` | 否 | 否 |
| 网络隔离 `network_isolation` | 否 | 否 |

请求 `required_capabilities` 超出目标环境时返回 409，不静默降级。远端机器离线时显式失败，并说明现场不能迁移到另一台机器或本地目录。

一次 Run 分别记录三个事实：`run_completed`、`artifact_delivered`、`verification_passed`。执行完成不会自动把后两项标为通过。产物上传或验证失败可以单独重试。`POST .../runs/{request}/verify` 记录外部校验结果，必须带 `verifier`、`evidence_ref`、`checked_at`，并且只能在 `run_completed` 之后标记通过。`kind=attestation` 记录人工确认，不改写自动验证结果。非法 `outcome` 或 `live_recovery` 返回 400。产物接口不接受客户端故障开关；空内容返回 400。

忙时输入策略是显式枚举：`next_turn`、`follow_up`、`cancel`、`enqueue`。`priority` 与旧字段 `steer` / `steering` 仍可解析，并归一成 `next_turn`。`next_turn` 表示下一回合优先投递：它会尽快排入 Durable 收件箱，在当前回合结束后作为下一回合执行，**不是**回合内打断，也不会改写正在执行的工具调用。`follow_up` 等当前回合结束后优先于普通 `enqueue` 队列投递；`enqueue` 按入队顺序等待空闲。`cancel` 写入持久取消信号，不要求会话空闲。逐工具审批写入持久 interaction，带 `deadline_at`，相同决定重放是幂等的，冲突决定返回 409。崩溃循环上限沿用会话 `maxAttempts`，默认 3。

`spawn_agent` 仍是唯一的子 Agent 委派入口。强制 `maxDepth = 1`，子 Agent 不能再次 `spawn_agent`。每个父 Agent 的并发上限默认 4，可用运行时参数或配置里的 `subagent_concurrency` / `subagents.concurrency` 调整。子任务超时默认 300 秒，可用 `subagent_timeout_ms` 配置，到期后停止该子 Agent。`read_agent` 与 `send_agent_message` 只允许父子链或显式 grant。`read_agent` 默认返回结构化摘要：状态、最终输出或错误、产物引用、耗时和费用，不倾倒对方的完整原始事件流。费用按 `:ai` 模块的 token/cost 估算入账；供应商用量不可用时回退到可审计估算。子 Agent 费用汇总进父 Agent 与项目预算。超出预算时拒绝新的 spawn 与投递。

Worker 与本地机器把每次调用写入 SQLite 调用日志，记录状态、输入摘要、起止时间、退出码和输出摘要。进程重启后，仍为 `RUNNING` 的调用会变成显式 `UNKNOWN`，不会静默消失。查询接口：

- `GET /api/v1/orgs/{org}/projects/{project}/agents/{agent}/invocations`
- `GET /api/v1/orgs/{org}/projects/{project}/agents/{agent}/invocations/{invocation}`
- `GET /api/v1/orgs/{org}/projects/{project}/sessions/{session}/invocations`
- Worker：`GET /v1/invocations/{invocationId}`，以及 `GET /v1/invocations?sessionId=` / `agentId=`

事件 SSE 为每个客户端维护独立有界队列。历史重放使用背压，不会因为超过队列容量而误判为慢客户端。慢客户端只影响自己；发送超时后发送 `event: gap` 与 `{"type":"resync","reason":"overflow"}`，然后断开该连接。每个事件带单调 `id`。空闲连接会发送 keepalive；客户端断开后停止轮询。重连时 `Last-Event-ID` 优先于 `after_sequence` 或 `after_offset`，从该偏移之后精确重放。

项目可设置 `source_repo`。默认拒绝任意主机路径；启动平台时用 `--allowed-repo-root` 声明允许的仓库根目录，路径会按真实路径规范化。启动本地 Agent 时，平台为该会话创建独立 git worktree 和分支 `autodev/{agentId}`，本地机器、本机机器池和容器机器池都在该 worktree 中执行。两个会话可以同时改文件，互不共享工作树。工作区文件接口拒绝改写 `.git`。平台执行 git 时固定记录的 git-dir，并关闭 hooks、fsmonitor 和外部 diff。查看状态：`GET .../agents/{agent}/workspace`。进入脏工作区需要 `POST .../workspace/enter` 且 `acknowledge_dirty=true`。销毁默认拒绝未提交改动、未跟踪文件和未合并提交，也拒绝仍在运行的会话；只有 `force=true` 才继续。平台不会改动或删除自己没有创建的 worktree 或分支。

## 隔离、版本兼容与多副本治理

### 容器沙箱

机器池 `provider` 为 `docker`、`podman` 或 `container` 时，平台为会话创建 `ContainerExecutionEnv`。文件和搜索走绑定挂载的工作目录，进程和 `run_command` 都在容器内执行。项目配置了 `source_repo` 时，即使首台绑定机器是 BYO，也会创建会话 worktree；容器只挂载该会话 worktree，而不是机器池目录或未建成 worktree 的原始路径。容器不会解析工作区里的 `.git` 文件，也不会额外挂载宿主 git 元数据或共享 `.git`。同一机器上的不同工作区使用独立容器。默认隔离基线是：CPU `1.0`、内存 `512m`、PID `256`、只读 rootfs、工作目录挂载到 `/workspace`、`--network none`。只读 rootfs 同时挂载 `--tmpfs /tmp:rw,nosuid,nodev`，以便 `TMPDIR=/tmp` 可写。只有显式把网络设为 `egress` 时，才改走出口代理网络。传入容器的环境变量只保留 `PATH`、`LANG`、`LC_ALL`、`LC_CTYPE`、`TMPDIR`、`TZ`、`HOME`，不会把宿主密钥带进去。容器 CLI 分别读取 stdout 和 stderr，并按到达顺序合并为命令输出；容器 ID 只取 stdout 的最后一行非空输出。stderr 不会把原始命令输出写入平台日志。容器命令在独立进程组中执行并等待真实退出码；超时返回 `124`，只终止该命令的进程组，而不只结束宿主机上的 CLI 客户端。销毁会话工作区时会先收回绑定到该工作区的容器。平台重启后会按机器名找回遗留容器：属于该机器且仍在运行则复用，已停止则先删除再创建；不属于该机器的同名容器不会被删除。删除容器机器池实例时，即使进程刚重启、内存缓存为空，也会按该机器在组织内全部绑定项目的已记录工作区收回遗留容器，不会为已销毁的 worktree 重新创建目录。容器不存在视为成功；其他删除失败会保留机器记录以便重试。`stop()` / `close()` 只停止并删除该容器，并只清理该容器的 CLI 子进程。机器列表把容器机器视为可在线。默认测试用假的 `ContainerRunner`，不依赖 Docker daemon。真实容器验收需要设置 `AUTODEV4_CONTAINER_TESTS=1`。

### 版本化 Run

启动 Agent 或提交输入时，平台写入 `agent_version`、`runtime_schema_version` 和 `tool_manifest_hash`。`tool_manifest_hash` 是当前已注册工具清单的稳定摘要。恢复或重放时，如果运行时 schema 或工具清单与快照不一致，返回 `409 Conflict`，响应里带当前值和期望值。若仍有排队输入、已排期输入或进行中的运行，不兼容的配置变更会直接返回 `409 Conflict`，不会先接受变更再让这些输入失败。排队投递遇到不兼容输入时，会把该输入标为失败并写明原因，避免堵住后续队列。平台不会在运行时不匹配时静默继续。升级前没有快照的旧会话会先补写当前快照，再按同一规则检查。

### MachineHub 租约

机器注册、心跳和租约写入 `PlatformStore`。每条租约包含 `owner_replica_id`、`lease_expires_at` 和 `lease_generation`。持有者通过心跳续租；租约过期后其他副本可以接管并递增 generation。被接管的旧副本不能覆盖新租约。启用持久化后，poll 只领取存储中的作业，不会回放到本地队列。排队作业会写入 `expires_at`；领取时跳过并标记已过期作业，避免调用方崩溃或超时后作业在很久以后才被执行。`markOffline` 之后机器视为离线。进程重启后从存储恢复在线状态，不会只靠内存 Map。机器离线时仍然显式失败，不会改到另一台机器。

### 项目级 RBAC

API Key 支持 `org_id`、可选 `project_ids` 允许名单，以及角色 `admin` / `operator` / `viewer`：

- `viewer` 只读
- `operator` 可以在允许的项目里运行会话和工具
- `admin` 可以管理密钥、策略和跨项目配置

未配置角色或项目名单的旧密钥保持兼容：组织密钥默认 `admin` 且可访问全部项目；用户密钥沿用成员角色，其中 `owner` / `admin` 视为管理员，`member` 视为 `operator`。未写 `project_ids` 表示组织内全部项目。

签发新密钥时，角色不能高于调用方，项目名单必须是调用方范围的子集。项目范围密钥不能签发无项目名单的密钥。用户密钥认证时取已存角色与当前成员角色中较低的一方，成员被降为 `viewer` 后旧密钥不能继续按管理员使用。组织级管理接口（密钥、secret、供应商、机器、机器池、邀请、预算等）要求调用方密钥没有 `project_ids` 限制。`viewer` 不能上传附件。跨项目的 profile、skill 读写按 `project_ids` 拒绝。写入组织级 skill（未指定项目）要求调用方密钥没有 `project_ids` 限制；项目范围的 operator 不能创建或修改组织级 skill。`GET /api/v1/orgs/{org}/usage` 只返回调用方可访问项目的用量。

### 数据保留

`Maintenance` 按 TTL 清理过期事件、已结束调用日志和已结束会话产物。可用 `--retention-event-ttl-ms`、`--retention-log-ttl-ms`、`--retention-artifact-ttl-ms` 调整，默认 30 天。清理按独立间隔执行，默认 60 秒，不会每秒写库。只有显式 `stopped` 的会话才会清理事件和产物；`idle`、运行中或仍可继续接收输入的会话会保留。过期事件在查询层就排除未停止会话，避免大量旧的空闲或运行中事件占满清理窗口后，已停止会话的过期事件永远清不掉。`--retention-dry-run` 只报告将要删除的项目，不删除数据，也不写入 `retention_audit`。实际清理会写入 `retention_audit`。单条失败不会中断其余项目。`--disable-retention` 可关闭该策略。

本阶段仍不覆盖真实多租户 microVM，以及原生 provider session 续接。

## 验收范围

`:platform:test` 覆盖初始化、登录、个人与组织 API Key、密钥轮换、grant、离线机器拒绝与切换失败、容器隔离参数与销毁、版本不匹配 409、MachineHub 租约接管与 fencing、旧密钥默认角色、viewer 只读、保留策略 dry-run、配置热更新后的下一回合模型与指令、输入排队/插话/取消/定时、记忆与存储工具、skill 工具、Agent 消息、机器池工具、Cron 表达式、Discord 与自定义集成、后台进程读写、自定义工具、提问、always_allow/always_ask/always_deny、MCP 客户端与平台 MCP `tools/call`、子 Agent 查看与追加指令、Webhook 签名与失败重试、事件流、预算拦截、控制台页面、CLI 登录/启动/聊天、Bedrock 签名、Gemini 目录解析、DeepSeek 目录、默认端点、配置编译和密钥注入，以及 8 个 Managed Agent 故障合同：接受后重启、模型中途崩溃与崩溃循环上限、回执丢失进入 `UNKNOWN`、接管后旧写者失效、审批跨副本、取消与完成竞争、远端离线、完成但产物或验证失败。Part C 还覆盖 Egress SSRF 拒绝、跨主机重定向不泄露凭据、响应与事件脱敏、子 Agent 深度/并发/预算熔断、`busy`/`publishCompletedAnswers` 增量查询，以及 `steer` 兼容解析与 `next_turn` 下一回合优先语义。Part C 跟进覆盖多轮模型调用合计计费、只读 `web_fetch` 与写入 `web_request`、MCP 出站允许名单、URL 占位符注入、并发 spawn 上限、升级后已完成输入的幂等结算，以及控制台/API 持久化 `allowed_hosts`。审查收口还覆盖跨主机重定向不转发查询密钥、升级时仍在执行的旧输入完成后发布并结算，以及连续回合不交叉计费。`:worker:test` 覆盖守护进程启动校验、出站 connect/poll/result 循环、文件与进程作业，以及接管后过期 fencing token 写回被拒绝。`:ai:jvmTest` 覆盖 Gemini `generateContent` 映射。真实 Slack/Discord/GitHub App、真实第三方沙箱账号需要另行验收。本切片的出站集成测试只使用本地假 HTTP 服务，没有接入真实第三方账号。本仓库默认测试与 CI 不跑付费模型；平台 DeepSeek Flash 真调用需在具备凭据的环境执行 `python3 docs/test-scripts/autodev4-platform-deepseek-smoke.py`。集成入口把 Slack、Discord、GitHub 和自定义事件映射为启动或输入。Slack 与 GitHub 使用 HMAC；Discord 的 `signing_secret` 是应用公钥，按 Ed25519 校验 `X-Signature-Ed25519` 与 `X-Signature-Timestamp`。供应商 OAuth 需在部署时补上真实凭据。Gemini 使用 `google-generative`，DeepSeek 使用 OpenAI 兼容的 `openai-completions`，Bedrock 由平台注入 Converse + SigV4 流。控制台可以创建 Agent、查看事件与工具调用、处理审批，并登记机器和密钥。排队输入在当前回合结束后投递。`next_turn`（兼容旧名 `steer`）会作为下一回合优先入队，不是回合内打断。取消可以作用于尚未投递的输入，也可以取消已投递但仍在执行的请求；取消后的完成结果不能复活该请求。回合完成后，事件流会写出 `assistant_message`。事件、附件和自定义工具结果都按项目校验归属。供应商 `secret_id` 由宿主注入模型请求，不进入事件或日志。
