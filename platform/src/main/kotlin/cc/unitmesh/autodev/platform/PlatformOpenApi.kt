package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** OpenAPI 3 document for the public platform HTTP API. */
internal fun platformOpenApi(): String = platformJson.encodeToString(JsonObject.serializer(), openApiDocument())

private fun openApiDocument(): JsonObject = buildJsonObject {
    put("openapi", "3.0.3")
    put("info", jsonOf(
        "title" to "AutoDev Platform API",
        "version" to "4.0.0",
        "description" to "AutoDev 4 托管 Agent 控制面的公开 HTTP API。",
    ))
    put("servers", buildJsonArray { add(jsonOf("url" to "/")) })
    put("tags", buildJsonArray {
        listOf("auth", "agents", "machines", "tools", "integrations", "secrets", "orgs", "daemon", "mcp", "health")
            .forEach { add(jsonOf("name" to it)) }
    })
    put("paths", openApiPaths())
    put("components", buildJsonObject {
        put("securitySchemes", buildJsonObject {
            put("bearerAuth", jsonOf("type" to "http", "scheme" to "bearer"))
        })
        put("schemas", openApiSchemas())
        put("parameters", openApiParameters())
    })
}

private fun openApiPaths(): JsonObject = buildJsonObject {
    path("/healthz", get = op("存活探测", tag = "health", secured = false, response = "text"))
    path("/readyz", get = op("就绪探测", tag = "health", secured = false, response = "text"))
    path("/metrics", get = op("进程指标", tag = "health", secured = false, response = "text"))
    path("/api/openapi.json", get = op("OpenAPI 文档", tag = "health", secured = false, response = "OpenApiDocument"))
    path("/", get = op("控制台页面", tag = "health", secured = false, response = "html"))
    path("/console", get = op("控制台页面", tag = "health", secured = false, response = "html"))

    path("/api/v1/bootstrap", post = op("初始化首个组织", tag = "auth", secured = false, request = "BootstrapRequest", response = "Session"))
    path("/api/v1/login", post = op("登录", tag = "auth", secured = false, request = "LoginRequest", response = "Session"))
    path("/api/v1/me", get = op("当前主体", tag = "auth", response = "Principal"))
    path("/api/v1/me/api-keys", post = op("签发个人 API Key", tag = "auth", request = "ApiKeyRequest", response = "ApiKey"))
    path("/api/v1/provider-catalog", get = op("内置模型供应商目录", tag = "auth", secured = false, response = "CatalogProvider", array = true))

    path("/api/v1/orgs", post = op("创建组织", tag = "orgs", request = "NameRequest", response = "Organization"))
    path("/api/v1/orgs/{org}/projects",
        get = op("列出项目", tag = "orgs", response = "Project", array = true, params = listOf("org")),
        post = op("创建项目", tag = "orgs", request = "ProjectRequest", response = "Project", params = listOf("org")),
    )
    path("/api/v1/orgs/{org}/projects/{project}/repo", post = op("设置项目源仓库", tag = "orgs", request = "RepoRequest", response = "Project", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/invitations", post = op("邀请成员", tag = "orgs", request = "InviteRequest", response = "Invitation", params = listOf("org")))
    path("/api/v1/invitations/{id}/accept", post = op("接受邀请", tag = "orgs", response = "AcceptInviteResponse", params = listOf("id"), errors = listOf("400", "401", "403", "404", "409")))
    path("/api/v1/invitations/{id}/redeem", post = op("兑换邀请", tag = "auth", secured = false, request = "RedeemRequest", response = "Session", params = listOf("id")))
    path("/api/v1/orgs/{org}/api-keys", post = op("签发组织 API Key", tag = "auth", request = "ApiKeyRequest", response = "ApiKey", params = listOf("org")))
    path("/api/v1/orgs/{org}/members", get = op("列出组织成员", tag = "orgs", response = "Member", array = true, params = listOf("org")))
    path("/api/v1/orgs/{org}/usage", get = op("列出用量记录", tag = "orgs", response = "object", array = true, params = listOf("org")))
    path("/api/v1/orgs/{org}/otel-exporters", post = op("登记 OTEL 导出器", tag = "orgs", request = "OtelRequest", response = "object", params = listOf("org")))

    path("/api/v1/orgs/{org}/secrets",
        get = op("列出密钥", tag = "secrets", response = "Secret", array = true, params = listOf("org")),
        post = op("创建密钥", tag = "secrets", request = "SecretCreateRequest", response = "Secret", params = listOf("org")),
    )
    path("/api/v1/orgs/{org}/secrets/{id}", post = op("更新密钥 allowed_hosts", tag = "secrets", request = "SecretUpdateRequest", response = "Secret", params = listOf("org", "id")))
    path("/api/v1/orgs/{org}/secrets/{id}/rotate", post = op("轮换密钥值", tag = "secrets", request = "SecretRotateRequest", response = "Secret", params = listOf("org", "id")))

    path("/api/v1/orgs/{org}/model-providers", post = op("创建模型供应商", tag = "orgs", request = "ProviderRequest", response = "Provider", params = listOf("org")))
    path("/api/v1/orgs/{org}/model-providers/{id}/models", post = op("登记供应商模型", tag = "orgs", request = "NameRequest", response = "object", params = listOf("org", "id")))

    path("/api/v1/orgs/{org}/machines",
        get = op("列出机器", tag = "machines", response = "Machine", array = true, params = listOf("org")),
        post = op("登记自带机器", tag = "machines", request = "NameRequest", response = "Machine", params = listOf("org")),
    )
    path("/api/v1/orgs/{org}/machines/{id}/disable", post = op("停用机器", tag = "machines", response = "Machine", params = listOf("org", "id")))
    path("/api/v1/orgs/{org}/machine-pools", post = op("创建机器池", tag = "machines", request = "MachinePoolRequest", response = "MachinePool", params = listOf("org")))
    path("/api/v1/orgs/{org}/projects/{project}/grants", post = op("向项目授予资源", tag = "orgs", request = "GrantRequest", response = "Grant", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/skills", post = op("创建技能", tag = "orgs", request = "SkillRequest", response = "Skill", params = listOf("org")))
    path("/api/v1/orgs/{org}/skills/{id}", post = op("更新技能", tag = "orgs", request = "SkillUpdateRequest", response = "Skill", params = listOf("org", "id")))
    path("/api/v1/orgs/{org}/skills/{id}/revisions", get = op("列出技能修订", tag = "orgs", response = "object", array = true, params = listOf("org", "id")))
    path("/api/v1/orgs/{org}/budgets", post = op("创建预算", tag = "orgs", request = "BudgetRequest", response = "Budget", params = listOf("org")))

    path("/api/v1/orgs/{org}/projects/{project}/agent-configs", post = op("创建 Agent 配置", tag = "agents", request = "AgentConfigRequest", response = "AgentConfig", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/agent-profiles", post = op("创建 Agent 配置档", tag = "agents", request = "AgentProfileRequest", response = "AgentProfile", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/agent-profiles/{profile}/config", post = op("将配置档推进到另一份配置", tag = "agents", request = "ProfileConfigRequest", response = "AgentProfile", params = listOf("org", "project", "profile")))

    path("/api/v1/orgs/{org}/projects/{project}/agents",
        get = op("列出 Agent", tag = "agents", response = "Agent", array = true, params = listOf("org", "project")),
        post = op("启动 Agent", tag = "agents", request = "LaunchAgentRequest", response = "Agent", params = listOf("org", "project")),
    )
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs", post = op("发送输入", tag = "agents", request = "AgentInputRequest", response = "InputAck", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/backlog", get = op("列出排队输入", tag = "agents", response = "AgentInput", array = true, params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/{input}/cancel", post = op("取消输入", tag = "agents", response = "AgentInput", params = listOf("org", "project", "agent", "input"), errors = listOf("400", "401", "403", "404", "409")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/{input}/promote_to_steering", post = op("将排队输入提升为 next_turn", tag = "agents", response = "InputAck", params = listOf("org", "project", "agent", "input"), errors = listOf("400", "401", "403", "404", "409")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/{input}/demote_to_queued", post = op("将输入降回队列", tag = "agents", response = "AgentInput", params = listOf("org", "project", "agent", "input"), errors = listOf("400", "401", "403", "404", "409")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/steer", post = op("发送 next_turn 输入", tag = "agents", request = "SteerRequest", response = "InputAck", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/capabilities", get = op("读取环境能力", tag = "agents", response = "object", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}", get = op("读取运行完成、产物交付与验证事实", tag = "agents", response = "RunFacts", params = listOf("org", "project", "agent", "request")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}/reconcile", post = op("核对 UNKNOWN 或 FAILED 队首并解除阻塞", tag = "agents", request = "ReconcileRequest", response = "RunFacts", params = listOf("org", "project", "agent", "request"), errors = listOf("400", "401", "403", "404", "409")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}/artifacts", post = op("交付运行产物", tag = "agents", request = "ArtifactUploadRequest", response = "object", params = listOf("org", "project", "agent", "request"), errors = listOf("400", "401", "403", "404", "502")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}/verify", post = op("记录外部验证结果", tag = "agents", request = "VerifyRequest", response = "RunFacts", params = listOf("org", "project", "agent", "request"), errors = listOf("400", "401", "403", "404", "409")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/config", post = op("更换运行中 Agent 的配置", tag = "agents", request = "ChangeConfigRequest", response = "Agent", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/invocations", get = op("列出 Agent 调用", tag = "tools", response = "Invocation", array = true, params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/invocations/{invocation}", get = op("读取一次调用", tag = "tools", response = "Invocation", params = listOf("org", "project", "agent", "invocation")))
    path("/api/v1/orgs/{org}/projects/{project}/sessions/{session}/invocations", get = op("列出会话调用", tag = "tools", response = "Invocation", array = true, params = listOf("org", "project", "session")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/workspace", get = op("读取工作区状态", tag = "agents", response = "Workspace", params = listOf("org", "project", "agent"), errors = listOf("400", "401", "403", "404", "409")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/workspace/enter", post = op("进入脏工作区", tag = "agents", request = "WorkspaceEnterRequest", response = "Workspace", params = listOf("org", "project", "agent"), errors = listOf("400", "401", "403", "404", "409")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/workspace/destroy", post = op("销毁会话工作区", tag = "agents", request = "WorkspaceDestroyRequest", requestRequired = false, response = "WorkspaceDestroyResponse", params = listOf("org", "project", "agent"), errors = listOf("400", "401", "403", "404", "409")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/events", get = op("列出 Agent 事件", tag = "agents", response = "Event", array = true, params = listOf("org", "project", "agent"), query = listOf("after_offset", "after_sequence")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/events/stream", get = op("订阅 Agent 事件流", tag = "agents", response = "sse", params = listOf("org", "project", "agent"), query = listOf("after_offset", "after_sequence"), headers = listOf("Last-Event-ID")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/turns/{turn}/trace", get = op("读取回合追踪", tag = "agents", response = "Event", array = true, params = listOf("org", "project", "agent", "turn")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/attachments", post = op("上传附件", tag = "agents", request = "ArtifactUploadRequest", response = "Attachment", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/artifacts/{artifact}", get = op("下载产物", tag = "agents", response = "binary", params = listOf("org", "project", "agent", "artifact")))

    path("/api/v1/orgs/{org}/projects/{project}/interactions", get = op("列出交互", tag = "tools", response = "Interaction", array = true, params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/interactions/{id}/resolve", post = op("处理交互", tag = "tools", request = "ResolveInteractionRequest", response = "Interaction", params = listOf("org", "project", "id"), errors = listOf("400", "401", "403", "404", "409")))
    path("/api/v1/orgs/{org}/projects/{project}/tool-calls", get = op("列出待处理自定义工具调用", tag = "tools", response = "ToolCall", array = true, params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/tool-calls/{id}/result", post = op("提交自定义工具结果", tag = "tools", request = "ToolResultRequest", response = "ToolCall", params = listOf("org", "project", "id"), errors = listOf("400", "401", "403", "404", "409")))
    path("/api/v1/orgs/{org}/projects/{project}/memory-stores", post = op("创建记忆库", tag = "tools", request = "NameRequest", response = "object", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/webhooks", post = op("创建事件 Webhook", tag = "integrations", request = "WebhookRequest", response = "Webhook", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/cron-triggers", post = op("创建定时触发器", tag = "agents", request = "CronRequest", response = "Cron", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/integrations", post = op("创建集成", tag = "integrations", request = "IntegrationRequest", response = "Integration", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/integrations/{id}/events", post = op("接收已签名的集成事件", tag = "integrations", secured = false, request = "object", response = "Agent", params = listOf("org", "project", "id")))
    path("/api/v1/orgs/{org}/projects/{project}/actors", post = op("创建角色映射", tag = "integrations", request = "ActorRequest", response = "Actor", params = listOf("org", "project")))

    path("/daemon/v1/connect", post = op("机器守护进程连接", tag = "daemon", response = "DaemonConnect"))
    path("/daemon/v1/poll", post = op("机器守护进程领取作业", tag = "daemon", response = "DaemonJob", noContent = true))
    path("/daemon/v1/cancel", post = op("机器守护进程领取取消", tag = "daemon", response = "DaemonJob", noContent = true))
    path("/daemon/v1/jobs/{id}/result", post = op("提交守护进程作业结果", tag = "daemon", request = "object", response = "empty", params = listOf("id"), success = "204"))
    path("/mcp", post = op("平台 MCP 服务", tag = "mcp", request = "McpRequest", response = "McpResponse"))
}

private fun openApiSchemas(): JsonObject = buildJsonObject {
    schema("Error", mapOf("error" to "string"))
    schema("BootstrapRequest", mapOf("email" to "string", "password" to "string", "org_name" to "string"), required = listOf("email", "password"))
    schema("LoginRequest", mapOf("email" to "string", "password" to "string", "org_id" to "string"), required = listOf("email", "password"))
    schema("Session", mapOf("token" to "string", "user_id" to "string", "org_id" to "string", "project_id" to "string"))
    schema("Principal", mapOf("kind" to "string", "user_id" to "string?", "org_id" to "string", "role" to "string", "project_ids" to "array?", "projects" to "projects"))
    schema("CatalogProvider", mapOf("name" to "string", "api" to "string", "base_url" to "string", "default_model" to "string"))
    schema("ApiKeyRequest", mapOf("name" to "string", "role" to "string", "project_ids" to "array"))
    schema("ApiKey", mapOf("id" to "string", "name" to "string", "token" to "string", "role" to "string"))
    schema("NameRequest", mapOf("name" to "string"), required = listOf("name"))
    schema("Organization", mapOf("id" to "string", "name" to "string", "token" to "string"))
    schema("ProjectRequest", mapOf("name" to "string", "source_repo" to "string"), required = listOf("name"))
    schema("Project", mapOf("id" to "string", "org_id" to "string", "name" to "string", "source_repo" to "string?"))
    schema("AcceptInviteResponse", mapOf("org_id" to "string", "role" to "string", "token" to "string"), required = listOf("org_id", "role", "token"))
    schema("RepoRequest", mapOf("source_repo" to "string"), required = listOf("source_repo"))
    schema("InviteRequest", mapOf("email" to "string", "role" to "string"), required = listOf("email"))
    schema("Invitation", mapOf("id" to "string", "email" to "string", "role" to "string", "state" to "string"))
    schema("RedeemRequest", mapOf("password" to "string"), required = listOf("password"))
    schema("Member", mapOf("org_id" to "string", "user_id" to "string", "role" to "string"))
    schema("OtelRequest", mapOf("endpoint" to "string", "variant" to "string"), required = listOf("endpoint"))
    schema("SecretCreateRequest", mapOf("name" to "string", "value" to "string", "kind" to "string", "allowed_hosts" to "array"), required = listOf("name", "value"))
    schema("SecretUpdateRequest", mapOf("allowed_hosts" to "array"), required = listOf("allowed_hosts"))
    schema("SecretRotateRequest", mapOf("value" to "string"), required = listOf("value"))
    schema("Secret", mapOf("id" to "string", "name" to "string", "kind" to "string", "version" to "integer", "allowed_hosts" to "array"))
    schema("ProviderRequest", mapOf("name" to "string", "api" to "string", "base_url" to "string", "secret_id" to "string"), required = listOf("name"))
    schema("Provider", mapOf("id" to "string", "name" to "string", "api" to "string", "base_url" to "string", "secret_id" to "string?"))
    schema("Machine", mapOf("id" to "string", "name" to "string", "source_kind" to "string", "lifecycle_state" to "string", "connection_state" to "string", "token" to "string"))
    schema("MachinePoolRequest", mapOf("name" to "string", "provider" to "string", "workspace_root" to "string", "image" to "string", "network" to "string"), required = listOf("name"))
    schema("MachinePool", mapOf("id" to "string", "name" to "string", "provider" to "string"))
    schema("GrantRequest", mapOf("kind" to "string", "resource_id" to "string"), required = listOf("kind", "resource_id"))
    schema("Grant", mapOf("id" to "string", "kind" to "string", "resource_id" to "string", "project_id" to "string"))
    schema("SkillRequest", mapOf("name" to "string", "description" to "string", "body" to "string", "project_id" to "string"), required = listOf("name"))
    schema("SkillUpdateRequest", mapOf("description" to "string", "body" to "string"))
    schema("Skill", mapOf("id" to "string", "name" to "string", "description" to "string"))
    schema("BudgetRequest", mapOf("scope" to "string", "scope_id" to "string", "interval" to "string", "amount_usd" to "string"), required = listOf("amount_usd"))
    schema("Budget", mapOf("id" to "string", "scope" to "string", "amount_usd" to "string"))
    schema("AgentConfigRequest", mapOf("source" to "string", "source_format" to "string"), required = listOf("source"))
    schema("AgentConfig", mapOf("id" to "string", "source" to "string", "source_format" to "string"))
    schema("AgentProfileRequest", mapOf("name" to "string", "config_id" to "string"), required = listOf("name", "config_id"))
    schema("ProfileConfigRequest", mapOf("config_id" to "string"), required = listOf("config_id"))
    schema("AgentProfile", mapOf("id" to "string", "name" to "string", "config_id" to "string"))
    schema("LaunchAgentRequest", mapOf("config" to "string", "profile" to "string", "message" to "string", "actor" to "object"), anyOfRequired = listOf(listOf("config"), listOf("profile")))
    schema("Agent", mapOf("id" to "string", "project_id" to "string", "state" to "string", "config_id" to "string"))
    schema("AgentInputRequest", mapOf("request_id" to "string", "text" to "string", "delivery_mode" to "string", "attachments" to "attachments", "deliver_at" to "integer", "actor" to "object", "required_capabilities" to "object"), anyOfRequired = listOf(listOf("text"), listOf("attachments")))
    schema("SteerRequest", mapOf("request_id" to "string", "text" to "string"), required = listOf("text"))
    schema("InputAck", mapOf("request_id" to "string", "status" to "string", "agent_id" to "string", "mode" to "string", "duplicate" to "boolean"), required = listOf("request_id", "status", "agent_id"))
    schema("AgentInput", mapOf("id" to "string", "agent_id" to "string", "text" to "string", "state" to "string", "mode" to "string"))
    schema("RunFacts", mapOf("request_id" to "string", "run_completed" to "boolean", "artifact_delivered" to "boolean", "verification_passed" to "boolean", "status" to "string"))
    schema("ReconcileRequest", mapOf("outcome" to "string", "note" to "string"))
    schema("ArtifactUploadRequest", mapOf("name" to "string", "content_base64" to "string", "content_type" to "string"), required = listOf("content_base64"))
    schema("VerifyRequest", mapOf("verifier" to "string", "evidence_ref" to "string", "checked_at" to "string", "kind" to "string", "passed" to "boolean"), required = listOf("verifier", "evidence_ref", "checked_at"))
    schema("ChangeConfigRequest", mapOf("config_id" to "string"), required = listOf("config_id"))
    schema("Invocation", mapOf("invocation_id" to "string", "session_id" to "string", "agent_id" to "string", "state" to "string", "input_summary" to "string", "output_summary" to "string"))
    schema("Workspace", mapOf("path" to "string", "dirty" to "boolean", "branch" to "string"))
    schema("WorkspaceEnterRequest", mapOf("acknowledge_dirty" to "boolean"))
    schema("WorkspaceDestroyRequest", mapOf("force" to "boolean"))
    schema("WorkspaceDestroyResponse", mapOf("destroyed" to "boolean", "agent_id" to "string"), required = listOf("destroyed", "agent_id"))
    schema("Event", mapOf("event_kind" to "string", "agent_id" to "string", "project_id" to "string", "sequence" to "integer", "data" to "object"))
    schema("Attachment", mapOf("artifact_id" to "string"))
    schema("Interaction", mapOf("id" to "string", "state" to "string", "kind" to "string"))
    schema("ResolveInteractionRequest", mapOf("approved" to "boolean", "answer" to "string"))
    schema("ToolCall", mapOf("id" to "string", "name" to "string", "state" to "string"))
    schema("ToolResultRequest", mapOf("result" to "string"))
    schema("WebhookRequest", mapOf("url" to "string", "secret" to "string", "event_types" to "array"), required = listOf("url"))
    schema("Webhook", mapOf("id" to "string", "url" to "string", "event_types" to "array"))
    schema("CronRequest", mapOf("cron" to "string", "timezone" to "string", "profile_id" to "string", "agent_id" to "string", "message" to "string"), required = listOf("cron"), anyOfRequired = listOf(listOf("agent_id"), listOf("profile_id")))
    schema("Cron", mapOf("id" to "string", "cron" to "string", "enabled" to "boolean"))
    schema("IntegrationRequest", mapOf("name" to "string", "kind" to "string", "settings" to "object"), required = listOf("name", "kind"))
    schema("Integration", mapOf("id" to "string", "name" to "string", "kind" to "string", "state" to "string", "settings" to "object"))
    schema("ActorRequest", mapOf("provider" to "string", "provider_tenant_id" to "string", "provider_user_id" to "string", "display_name" to "string"), required = listOf("provider", "provider_user_id"))
    schema("Actor", mapOf("id" to "string", "provider" to "string", "provider_user_id" to "string"))
    schema("DaemonConnect", mapOf("machine_id" to "string", "poll_seconds" to "integer"))
    schema("DaemonJob", mapOf("id" to "string", "kind" to "string", "payload" to "object"))
    schema("McpRequest", mapOf("jsonrpc" to "string", "id" to "string", "method" to "string", "params" to "object"))
    schema("McpResponse", mapOf("jsonrpc" to "string", "id" to "string", "result" to "object"))
    schema("OpenApiDocument", mapOf("openapi" to "string", "info" to "object", "paths" to "object"))
}

private fun openApiParameters(): JsonObject = buildJsonObject {
    listOf("org", "project", "agent", "id", "input", "request", "invocation", "session", "artifact", "profile", "turn").forEach { name ->
        put(name, buildJsonObject {
            put("name", name)
            put("in", "path")
            put("required", true)
            put("schema", jsonOf("type" to "string"))
        })
    }
}

private fun kotlinx.serialization.json.JsonObjectBuilder.path(
    path: String,
    get: JsonObject? = null,
    post: JsonObject? = null,
) {
    put(path, buildJsonObject {
        if (get != null) put("get", get)
        if (post != null) put("post", post)
    })
}

private fun op(
    summary: String,
    tag: String,
    secured: Boolean = true,
    request: String? = null,
    requestRequired: Boolean = true,
    response: String = "object",
    array: Boolean = false,
    params: List<String> = emptyList(),
    query: List<String> = emptyList(),
    headers: List<String> = emptyList(),
    success: String = "200",
    noContent: Boolean = false,
    errors: List<String> = listOf("400", "401", "403", "404"),
): JsonObject = buildJsonObject {
    put("summary", summary)
    put("tags", buildJsonArray { add(JsonPrimitive(tag)) })
    if (secured) put("security", buildJsonArray { add(jsonOf("bearerAuth" to emptyList<String>())) })
    if (params.isNotEmpty() || query.isNotEmpty() || headers.isNotEmpty()) {
        put("parameters", buildJsonArray {
            params.forEach { name -> add(jsonOf("\$ref" to "#/components/parameters/$name")) }
            query.forEach { name ->
                add(buildJsonObject {
                    put("name", name)
                    put("in", "query")
                    put("required", false)
                    put("schema", jsonOf("type" to "integer"))
                })
            }
            headers.forEach { name ->
                add(buildJsonObject {
                    put("name", name)
                    put("in", "header")
                    put("required", false)
                    put("schema", jsonOf("type" to "string"))
                })
            }
        })
    }
    if (request != null) {
        put("requestBody", buildJsonObject {
            put("required", requestRequired)
            put("content", content(request, array = false))
        })
    }
    put("responses", buildJsonObject {
        put(success, buildJsonObject {
            put("description", summary)
            if (response != "empty" && success != "204") put("content", content(response, array))
        })
        if (noContent) {
            put("204", buildJsonObject { put("description", "当前没有可领取的作业") })
        }
        errors.forEach { code ->
            put(code, errorResponse(errorDescription(code)))
        }
    })
}

private fun errorDescription(code: String): String = when (code) {
    "400" -> "请求无效"
    "401" -> "未授权"
    "403" -> "禁止访问"
    "404" -> "未找到"
    "409" -> "状态冲突"
    "502" -> "上游交付失败"
    else -> "错误"
}

private fun content(schema: String, array: Boolean): JsonObject {
    val media = when (schema) {
        "text" -> "text/plain"
        "html" -> "text/html"
        "binary" -> "*/*"
        "sse" -> "text/event-stream"
        else -> "application/json"
    }
    val schemaObject = when (schema) {
        "binary" -> jsonOf("type" to "string", "format" to "binary")
        "text", "html", "sse" -> jsonOf("type" to "string")
        "object" -> jsonOf("type" to "object", "additionalProperties" to true)
        else -> jsonOf("\$ref" to "#/components/schemas/$schema")
    }
    val resolved = if (array) jsonOf("type" to "array", "items" to schemaObject) else schemaObject
    return buildJsonObject { put(media, jsonOf("schema" to resolved)) }
}

private fun errorResponse(description: String) = buildJsonObject {
    put("description", description)
    put("content", content("Error", array = false))
}

private fun kotlinx.serialization.json.JsonObjectBuilder.schema(
    name: String,
    properties: Map<String, String>,
    required: List<String> = emptyList(),
    anyOfRequired: List<List<String>> = emptyList(),
) {
    put(name, buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            properties.forEach { (key, type) ->
                put(key, propertySchema(type))
            }
        })
        if (required.isNotEmpty()) put("required", JsonArray(required.map { JsonPrimitive(it) }))
        if (anyOfRequired.isNotEmpty()) {
            put("anyOf", buildJsonArray {
                anyOfRequired.forEach { fields ->
                    add(buildJsonObject {
                        put("required", JsonArray(fields.map { JsonPrimitive(it) }))
                    })
                }
            })
        }
    })
}

private fun propertySchema(type: String): JsonObject {
    val nullable = type.endsWith("?")
    val base = if (nullable) type.dropLast(1) else type
    val schema = when (base) {
        "array" -> jsonOf("type" to "array", "items" to jsonOf("type" to "string"))
        "attachments" -> jsonOf("type" to "array", "items" to jsonOf("\$ref" to "#/components/schemas/ArtifactUploadRequest"))
        "projects" -> jsonOf("type" to "array", "items" to jsonOf("\$ref" to "#/components/schemas/Project"))
        "object" -> jsonOf("type" to "object", "additionalProperties" to true)
        else -> jsonOf("type" to base)
    }
    return if (!nullable) schema else JsonObject(schema + ("nullable" to JsonPrimitive(true)))
}
