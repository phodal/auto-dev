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
        "description" to "Public HTTP API for the AutoDev 4 managed agent control plane.",
    ))
    put("servers", buildJsonArray { add(jsonOf("url" to "/")) })
    put("tags", buildJsonArray {
        listOf("auth", "agents", "machines", "tools", "integrations", "secrets", "orgs", "daemon", "mcp", "health")
            .forEach { add(JsonPrimitive(it)) }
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
    path("/healthz", get = op("Liveness probe", tag = "health", secured = false, response = "text"))
    path("/readyz", get = op("Readiness probe", tag = "health", secured = false, response = "text"))
    path("/metrics", get = op("Prometheus-style process metrics", tag = "health", secured = false, response = "text"))
    path("/api/openapi.json", get = op("OpenAPI document", tag = "health", secured = false, response = "OpenApiDocument"))
    path("/", get = op("Console HTML", tag = "health", secured = false, response = "html"))
    path("/console", get = op("Console HTML", tag = "health", secured = false, response = "html"))

    path("/api/v1/bootstrap", post = op("Bootstrap the first organization", tag = "auth", secured = false, request = "BootstrapRequest", response = "Session"))
    path("/api/v1/login", post = op("Login", tag = "auth", secured = false, request = "LoginRequest", response = "Session"))
    path("/api/v1/me", get = op("Current principal", tag = "auth", response = "Principal"))
    path("/api/v1/me/api-keys", post = op("Issue a personal API key", tag = "auth", request = "ApiKeyRequest", response = "ApiKey"))
    path("/api/v1/provider-catalog", get = op("Built-in model provider catalog", tag = "auth", secured = false, response = "object"))

    path("/api/v1/orgs", post = op("Create an organization", tag = "orgs", request = "NameRequest", response = "Organization"))
    path("/api/v1/orgs/{org}/projects",
        get = op("List projects", tag = "orgs", response = "Project", array = true, params = listOf("org")),
        post = op("Create a project", tag = "orgs", request = "ProjectRequest", response = "Project", params = listOf("org")),
    )
    path("/api/v1/orgs/{org}/projects/{project}/repo", post = op("Set the project source repository", tag = "orgs", request = "RepoRequest", response = "Project", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/invitations", post = op("Invite a member", tag = "orgs", request = "InviteRequest", response = "Invitation", params = listOf("org")))
    path("/api/v1/invitations/{id}/accept", post = op("Accept an invitation", tag = "orgs", response = "Invitation", params = listOf("id")))
    path("/api/v1/invitations/{id}/redeem", post = op("Redeem an invitation", tag = "auth", secured = false, request = "RedeemRequest", response = "Session", params = listOf("id")))
    path("/api/v1/orgs/{org}/api-keys", post = op("Issue an organization API key", tag = "auth", request = "ApiKeyRequest", response = "ApiKey", params = listOf("org")))
    path("/api/v1/orgs/{org}/members", get = op("List organization members", tag = "orgs", response = "Member", array = true, params = listOf("org")))
    path("/api/v1/orgs/{org}/usage", get = op("List usage records", tag = "orgs", response = "object", array = true, params = listOf("org")))
    path("/api/v1/orgs/{org}/otel-exporters", post = op("Register an OTEL exporter", tag = "orgs", request = "OtelRequest", response = "object", params = listOf("org")))

    path("/api/v1/orgs/{org}/secrets",
        get = op("List secrets", tag = "secrets", response = "Secret", array = true, params = listOf("org")),
        post = op("Create a secret", tag = "secrets", request = "SecretCreateRequest", response = "Secret", params = listOf("org")),
    )
    path("/api/v1/orgs/{org}/secrets/{id}", post = op("Update secret allowed_hosts", tag = "secrets", request = "SecretUpdateRequest", response = "Secret", params = listOf("org", "id")))
    path("/api/v1/orgs/{org}/secrets/{id}/rotate", post = op("Rotate a secret value", tag = "secrets", request = "SecretRotateRequest", response = "Secret", params = listOf("org", "id")))

    path("/api/v1/orgs/{org}/model-providers", post = op("Create a model provider", tag = "orgs", request = "ProviderRequest", response = "Provider", params = listOf("org")))
    path("/api/v1/orgs/{org}/model-providers/{id}/models", post = op("Register a provider model", tag = "orgs", request = "NameRequest", response = "object", params = listOf("org", "id")))

    path("/api/v1/orgs/{org}/machines",
        get = op("List machines", tag = "machines", response = "Machine", array = true, params = listOf("org")),
        post = op("Register a BYO machine", tag = "machines", request = "NameRequest", response = "Machine", params = listOf("org")),
    )
    path("/api/v1/orgs/{org}/machines/{id}/disable", post = op("Disable a machine", tag = "machines", response = "Machine", params = listOf("org", "id")))
    path("/api/v1/orgs/{org}/machine-pools", post = op("Create a machine pool", tag = "machines", request = "MachinePoolRequest", response = "MachinePool", params = listOf("org")))
    path("/api/v1/orgs/{org}/projects/{project}/grants", post = op("Grant a resource to a project", tag = "orgs", request = "GrantRequest", response = "Grant", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/skills", post = op("Create a skill", tag = "orgs", request = "SkillRequest", response = "Skill", params = listOf("org")))
    path("/api/v1/orgs/{org}/skills/{id}", post = op("Update a skill", tag = "orgs", request = "SkillUpdateRequest", response = "Skill", params = listOf("org", "id")))
    path("/api/v1/orgs/{org}/skills/{id}/revisions", get = op("List skill revisions", tag = "orgs", response = "object", array = true, params = listOf("org", "id")))
    path("/api/v1/orgs/{org}/budgets", post = op("Create a budget", tag = "orgs", request = "BudgetRequest", response = "Budget", params = listOf("org")))

    path("/api/v1/orgs/{org}/projects/{project}/agent-configs", post = op("Create an agent config", tag = "agents", request = "AgentConfigRequest", response = "AgentConfig", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/agent-profiles", post = op("Create an agent profile", tag = "agents", request = "AgentProfileRequest", response = "AgentProfile", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/agent-profiles/{profile}/config", post = op("Advance a profile to another config", tag = "agents", request = "ProfileConfigRequest", response = "AgentProfile", params = listOf("org", "project", "profile")))

    path("/api/v1/orgs/{org}/projects/{project}/agents",
        get = op("List agents", tag = "agents", response = "Agent", array = true, params = listOf("org", "project")),
        post = op("Launch an agent", tag = "agents", request = "LaunchAgentRequest", response = "Agent", params = listOf("org", "project")),
    )
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs", post = op("Send input", tag = "agents", request = "AgentInputRequest", response = "AgentInput", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/backlog", get = op("List queued inputs", tag = "agents", response = "AgentInput", array = true, params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/{input}/cancel", post = op("Cancel an input", tag = "agents", response = "AgentInput", params = listOf("org", "project", "agent", "input")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/{input}/promote_to_steering", post = op("Promote a queued input to next_turn", tag = "agents", response = "AgentInput", params = listOf("org", "project", "agent", "input")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/{input}/demote_to_queued", post = op("Demote an input back to the queue", tag = "agents", response = "AgentInput", params = listOf("org", "project", "agent", "input")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/steer", post = op("Send next_turn input", tag = "agents", request = "SteerRequest", response = "AgentInput", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/capabilities", get = op("Read environment capabilities", tag = "agents", response = "object", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}", get = op("Read run completion, artifact delivery and verification facts", tag = "agents", response = "RunFacts", params = listOf("org", "project", "agent", "request")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}/reconcile", post = op("Audit an UNKNOWN or FAILED head and unblock the queue", tag = "agents", request = "ReconcileRequest", response = "RunFacts", params = listOf("org", "project", "agent", "request")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}/artifacts", post = op("Deliver a run artifact", tag = "agents", request = "ArtifactUploadRequest", response = "object", params = listOf("org", "project", "agent", "request")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}/verify", post = op("Record an external verification result", tag = "agents", request = "VerifyRequest", response = "RunFacts", params = listOf("org", "project", "agent", "request")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/config", post = op("Change a running agent config", tag = "agents", request = "ChangeConfigRequest", response = "Agent", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/invocations", get = op("List agent invocations", tag = "tools", response = "Invocation", array = true, params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/invocations/{invocation}", get = op("Read one invocation", tag = "tools", response = "Invocation", params = listOf("org", "project", "agent", "invocation")))
    path("/api/v1/orgs/{org}/projects/{project}/sessions/{session}/invocations", get = op("List session invocations", tag = "tools", response = "Invocation", array = true, params = listOf("org", "project", "session")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/workspace", get = op("Read workspace status", tag = "agents", response = "Workspace", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/workspace/enter", post = op("Enter a dirty workspace", tag = "agents", request = "WorkspaceEnterRequest", response = "Workspace", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/workspace/destroy", post = op("Destroy a session workspace", tag = "agents", request = "WorkspaceDestroyRequest", response = "Workspace", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/events", get = op("List agent events", tag = "agents", response = "Event", array = true, params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/events/stream", get = op("Stream agent events", tag = "agents", response = "text", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/turns/{turn}/trace", get = op("Read a turn trace", tag = "agents", response = "Event", array = true, params = listOf("org", "project", "agent", "turn")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/attachments", post = op("Upload an attachment", tag = "agents", request = "ArtifactUploadRequest", response = "Attachment", params = listOf("org", "project", "agent")))
    path("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/artifacts/{artifact}", get = op("Download an artifact", tag = "agents", response = "binary", params = listOf("org", "project", "agent", "artifact")))

    path("/api/v1/orgs/{org}/projects/{project}/interactions", get = op("List interactions", tag = "tools", response = "Interaction", array = true, params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/interactions/{id}/resolve", post = op("Resolve an interaction", tag = "tools", request = "ResolveInteractionRequest", response = "Interaction", params = listOf("org", "project", "id")))
    path("/api/v1/orgs/{org}/projects/{project}/tool-calls", get = op("List ready custom tool calls", tag = "tools", response = "ToolCall", array = true, params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/tool-calls/{id}/result", post = op("Submit a custom tool result", tag = "tools", request = "ToolResultRequest", response = "ToolCall", params = listOf("org", "project", "id")))
    path("/api/v1/orgs/{org}/projects/{project}/memory-stores", post = op("Create a memory store", tag = "tools", request = "NameRequest", response = "object", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/webhooks", post = op("Create an event webhook", tag = "integrations", request = "WebhookRequest", response = "Webhook", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/cron-triggers", post = op("Create a cron trigger", tag = "agents", request = "CronRequest", response = "Cron", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/integrations", post = op("Create an integration", tag = "integrations", request = "IntegrationRequest", response = "Integration", params = listOf("org", "project")))
    path("/api/v1/orgs/{org}/projects/{project}/integrations/{id}/events", post = op("Receive a signed integration event", tag = "integrations", secured = false, request = "object", response = "Agent", params = listOf("org", "project", "id")))
    path("/api/v1/orgs/{org}/projects/{project}/actors", post = op("Create an actor mapping", tag = "integrations", request = "ActorRequest", response = "Actor", params = listOf("org", "project")))

    path("/daemon/v1/connect", post = op("Machine daemon connect", tag = "daemon", request = "object", response = "DaemonConnect"))
    path("/daemon/v1/poll", post = op("Machine daemon poll", tag = "daemon", response = "DaemonJob"))
    path("/daemon/v1/cancel", post = op("Machine daemon cancel poll", tag = "daemon", response = "DaemonJob"))
    path("/daemon/v1/jobs/{id}/result", post = op("Submit a daemon job result", tag = "daemon", request = "object", response = "empty", params = listOf("id")))
    path("/mcp", post = op("Platform MCP server", tag = "mcp", request = "McpRequest", response = "McpResponse"))
}

private fun openApiSchemas(): JsonObject = buildJsonObject {
    schema("Error", mapOf("error" to "string"))
    schema("BootstrapRequest", mapOf("email" to "string", "password" to "string", "org_name" to "string"), required = listOf("email", "password"))
    schema("LoginRequest", mapOf("email" to "string", "password" to "string", "org_id" to "string"), required = listOf("email", "password"))
    schema("Session", mapOf("token" to "string", "user_id" to "string", "org_id" to "string", "project_id" to "string"))
    schema("Principal", mapOf("kind" to "string", "id" to "string", "org_id" to "string", "role" to "string"))
    schema("ApiKeyRequest", mapOf("name" to "string", "role" to "string", "project_ids" to "array"))
    schema("ApiKey", mapOf("id" to "string", "name" to "string", "token" to "string", "role" to "string"))
    schema("NameRequest", mapOf("name" to "string"), required = listOf("name"))
    schema("Organization", mapOf("id" to "string", "name" to "string", "token" to "string"))
    schema("ProjectRequest", mapOf("name" to "string", "source_repo" to "string"), required = listOf("name"))
    schema("Project", mapOf("id" to "string", "org_id" to "string", "name" to "string", "source_repo" to "string"))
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
    schema("Provider", mapOf("id" to "string", "name" to "string", "api" to "string", "base_url" to "string", "secret_id" to "string"))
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
    schema("LaunchAgentRequest", mapOf("config" to "string", "profile" to "string", "message" to "string", "actor" to "object"))
    schema("Agent", mapOf("id" to "string", "project_id" to "string", "state" to "string", "config_id" to "string"))
    schema("AgentInputRequest", mapOf("request_id" to "string", "text" to "string", "delivery_mode" to "string", "attachments" to "array", "deliver_at" to "integer"))
    schema("SteerRequest", mapOf("request_id" to "string", "text" to "string"), required = listOf("text"))
    schema("AgentInput", mapOf("id" to "string", "agent_id" to "string", "text" to "string", "state" to "string", "delivery_mode" to "string"))
    schema("RunFacts", mapOf("request_id" to "string", "run_completed" to "boolean", "artifact_delivered" to "boolean", "verification_passed" to "boolean", "status" to "string"))
    schema("ReconcileRequest", mapOf("outcome" to "string", "note" to "string"))
    schema("ArtifactUploadRequest", mapOf("name" to "string", "content_base64" to "string", "content_type" to "string"))
    schema("VerifyRequest", mapOf("verifier" to "string", "evidence_ref" to "string", "checked_at" to "string", "kind" to "string", "outcome" to "string"))
    schema("ChangeConfigRequest", mapOf("config_id" to "string"), required = listOf("config_id"))
    schema("Invocation", mapOf("id" to "string", "state" to "string", "input_summary" to "string", "output_summary" to "string"))
    schema("Workspace", mapOf("path" to "string", "dirty" to "boolean", "branch" to "string"))
    schema("WorkspaceEnterRequest", mapOf("acknowledge_dirty" to "boolean"))
    schema("WorkspaceDestroyRequest", mapOf("force" to "boolean"))
    schema("Event", mapOf("event_kind" to "string", "agent_id" to "string", "project_id" to "string", "sequence" to "integer", "data" to "object"))
    schema("Attachment", mapOf("artifact_id" to "string"))
    schema("Interaction", mapOf("id" to "string", "state" to "string", "kind" to "string"))
    schema("ResolveInteractionRequest", mapOf("approved" to "boolean", "answer" to "string"))
    schema("ToolCall", mapOf("id" to "string", "name" to "string", "state" to "string"))
    schema("ToolResultRequest", mapOf("result" to "string"))
    schema("WebhookRequest", mapOf("url" to "string", "secret" to "string", "event_types" to "array"), required = listOf("url"))
    schema("Webhook", mapOf("id" to "string", "url" to "string", "event_types" to "array"))
    schema("CronRequest", mapOf("cron" to "string", "timezone" to "string", "profile_id" to "string", "agent_id" to "string", "message" to "string"), required = listOf("cron"))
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
    response: String = "object",
    array: Boolean = false,
    params: List<String> = emptyList(),
): JsonObject = buildJsonObject {
    put("summary", summary)
    put("tags", buildJsonArray { add(JsonPrimitive(tag)) })
    if (secured) put("security", buildJsonArray { add(jsonOf("bearerAuth" to emptyList<String>())) })
    if (params.isNotEmpty()) {
        put("parameters", buildJsonArray {
            params.forEach { name -> add(jsonOf("\$ref" to "#/components/parameters/$name")) }
        })
    }
    if (request != null) {
        put("requestBody", buildJsonObject {
            put("required", true)
            put("content", content(request, array = false))
        })
    }
    put("responses", buildJsonObject {
        put("200", buildJsonObject {
            put("description", summary)
            if (response != "empty") put("content", content(response, array))
        })
        put("400", errorResponse("Bad request"))
        put("401", errorResponse("Unauthorized"))
        put("403", errorResponse("Forbidden"))
        put("404", errorResponse("Not found"))
    })
}

private fun content(schema: String, array: Boolean): JsonObject {
    val media = when (schema) {
        "text" -> "text/plain"
        "html" -> "text/html"
        "binary" -> "application/octet-stream"
        else -> "application/json"
    }
    val schemaObject = when (schema) {
        "text", "html", "binary" -> jsonOf("type" to "string")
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
) {
    put(name, buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            properties.forEach { (key, type) ->
                put(key, propertySchema(type))
            }
        })
        if (required.isNotEmpty()) put("required", JsonArray(required.map { JsonPrimitive(it) }))
    })
}

private fun propertySchema(type: String): JsonObject = when (type) {
    "array" -> jsonOf("type" to "array", "items" to jsonOf("type" to "string"))
    "object" -> jsonOf("type" to "object", "additionalProperties" to true)
    else -> jsonOf("type" to type)
}
