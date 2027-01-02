package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path

data class Principal(
    val kind: String,
    val id: String,
    val orgId: String?,
    val userId: String?,
    val role: String,
    val projectIds: Set<String>? = null,
)

class PlatformException(
    val status: Int,
    message: String,
    val details: JsonObject? = null,
) : RuntimeException(message)

/** Control-plane operations. Credentials stay in this process and are never written to logs. */
class PlatformService(
    val store: PlatformStore,
    val secrets: SecretBox,
    val machines: MachineHub,
    val dataDir: Path,
    val allowPrivateNetwork: Boolean = false,
    val allowLocalShell: Boolean = true,
    allowedRepoRoots: List<Path> = emptyList(),
) {
    val allowedRepoRoots: List<Path> = allowedRepoRoots.map { root ->
        val real = root.toRealPath()
        require(java.nio.file.Files.isDirectory(real)) { "Allowed repo root must be a directory" }
        real
    }

    fun normalizeSourceRepo(raw: String): String {
        if (allowedRepoRoots.isEmpty()) throw PlatformException(403, "source_repo is not allowed")
        val real = try {
            Path.of(raw).toRealPath()
        } catch (_: Exception) {
            throw PlatformException(400, "source_repo is not a readable repository path")
        }
        if (allowedRepoRoots.none { real.startsWith(it) }) {
            throw PlatformException(403, "source_repo is outside the allowed roots")
        }
        return real.toString()
    }
    fun bootstrap(email: String, password: String, orgName: String): JsonObject {
        require(store.list("user").isEmpty()) { "Platform is already bootstrapped" }
        val userId = newId("usr")
        val orgId = newId("org")
        val projectId = newId("proj")
        store.put("user", userId, jsonOf("id" to userId, "email" to email.lowercase(), "password" to hashPassword(password), "name" to email.substringBefore('@')))
        store.put("org", orgId, jsonOf("id" to orgId, "name" to orgName), orgId)
        store.put("member", "$orgId:$userId", jsonOf("org_id" to orgId, "user_id" to userId, "role" to "owner"), orgId)
        store.put("project", projectId, jsonOf("id" to projectId, "org_id" to orgId, "name" to "default"), orgId, projectId)
        val token = issueKey("user", userId, orgId, "bootstrap")
        return jsonOf("user_id" to userId, "org_id" to orgId, "project_id" to projectId, "token" to token)
    }

    fun login(email: String, password: String, orgId: String? = null): JsonObject {
        val user = store.find("user") { it.data.str("email") == email.lowercase() }
            ?: throw PlatformException(401, "Invalid credentials")
        if (!verifyPassword(password, user.data.str("password").orEmpty())) throw PlatformException(401, "Invalid credentials")
        val memberships = store.list("member").filter { it.data.str("user_id") == user.id }
        val member = if (orgId.isNullOrBlank()) memberships.firstOrNull()
            else memberships.firstOrNull { it.data.str("org_id") == orgId }
        if (member == null) throw PlatformException(403, if (orgId.isNullOrBlank()) "User has no organization" else "User is not a member of that organization")
        val selected = member.data.str("org_id")!!
        return jsonOf("token" to issueKey("user", user.id, selected, "login"), "user_id" to user.id, "org_id" to selected)
    }

    fun authenticate(header: String?): Principal {
        val token = header?.removePrefix("Bearer ")?.trim().orEmpty()
        if (token.isBlank()) throw PlatformException(401, "Missing bearer token")
        val key = store.find("api_key") { it.data.str("hash") == sha256Hex(token) && it.data.bool("revoked") != true }
            ?: throw PlatformException(401, "Invalid token")
        val kind = key.data.str("kind") ?: "user"
        val orgId = key.orgId
        val membershipRole = if (kind == "org") "admin" else {
            store.get("member", "$orgId:${key.data.str("user_id")}")?.data?.str("role") ?: "member"
        }
        val storedRole = key.data.str("role")
        val membershipDefault = defaultRoleForLegacyKey(kind, membershipRole)
        val role = when {
            kind != "user" -> storedRole ?: membershipDefault
            storedRole == null -> membershipDefault
            else -> lowerRole(storedRole, membershipDefault)
        }
        val projectIds = key.data.arr("project_ids").mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            .takeIf { it.isNotEmpty() }?.toSet()
        return Principal(kind, key.id, orgId, key.data.str("user_id"), role, projectIds)
    }

    fun me(principal: Principal) = jsonOf(
        "kind" to principal.kind,
        "user_id" to principal.userId,
        "org_id" to principal.orgId,
        "role" to principal.role,
        "project_ids" to principal.projectIds?.toList(),
        "projects" to store.list("project", principal.orgId).map { it.data }.filter { project ->
            principal.allowsProject(project.str("id").orEmpty())
        },
    )

    fun createOrg(principal: Principal, name: String): JsonObject {
        val userId = principal.userId ?: throw PlatformException(403, "Organization keys cannot create organizations")
        val orgId = newId("org")
        store.put("org", orgId, jsonOf("id" to orgId, "name" to name), orgId)
        store.put("member", "$orgId:$userId", jsonOf("org_id" to orgId, "user_id" to userId, "role" to "owner"), orgId)
        return JsonObject(store.get("org", orgId)!!.data + ("token" to JsonPrimitive(issueKey("user", userId, orgId, "org"))))
    }

    fun createProject(principal: Principal, name: String, sourceRepo: String? = null): JsonObject {
        requireOrgAdmin(principal)
        val projectId = newId("proj")
        val normalized = sourceRepo?.let(::normalizeSourceRepo)
        val data = jsonOf("id" to projectId, "org_id" to principal.orgId, "name" to name, "source_repo" to normalized)
        store.put("project", projectId, data, principal.orgId, projectId)
        return store.get("project", projectId)!!.data
    }

    fun setProjectRepo(principal: Principal, projectId: String, sourceRepo: String): JsonObject {
        requireAdmin(principal)
        project(principal, projectId)
        val normalized = normalizeSourceRepo(sourceRepo)
        store.update("project", projectId) { current -> JsonObject(current.data + ("source_repo" to JsonPrimitive(normalized))) }
        return store.get("project", projectId)!!.data
    }

    fun invite(principal: Principal, email: String, role: String): JsonObject {
        requireOrgAdmin(principal)
        val id = newId("inv")
        val data = jsonOf("id" to id, "org_id" to principal.orgId, "email" to email.lowercase(), "role" to role, "state" to "pending")
        store.put("invitation", id, data, principal.orgId)
        return data
    }

    fun acceptInvite(principal: Principal, invitationId: String): JsonObject {
        val invitation = store.get("invitation", invitationId) ?: throw PlatformException(404, "Invitation not found")
        if (invitation.data.str("state") == "accepted") throw PlatformException(409, "Invitation already accepted")
        val user = store.get("user", principal.userId ?: "") ?: throw PlatformException(403, "User required")
        if (user.data.str("email") != invitation.data.str("email")) throw PlatformException(403, "Invitation email mismatch")
        val orgId = invitation.data.str("org_id")!!
        store.put("member", "$orgId:${user.id}", jsonOf("org_id" to orgId, "user_id" to user.id, "role" to invitation.data.str("role")), orgId)
        store.put("invitation", invitationId, JsonObject(invitation.data + ("state" to JsonPrimitive("accepted"))), orgId)
        return jsonOf(
            "org_id" to orgId,
            "role" to invitation.data.str("role"),
            "token" to issueKey("user", user.id, orgId, "invite"),
        )
    }

    fun redeemInvite(invitationId: String, password: String): JsonObject {
        require(password.isNotBlank()) { "password is required" }
        val invitation = store.get("invitation", invitationId) ?: throw PlatformException(404, "Invitation not found")
        if (invitation.data.str("state") == "accepted") throw PlatformException(409, "Invitation already accepted")
        val email = invitation.data.str("email") ?: throw PlatformException(400, "Invitation email is required")
        val existing = store.find("user") { it.data.str("email") == email }
        if (existing != null) throw PlatformException(409, "User already exists; login and accept the invitation")
        val userId = newId("usr")
        store.put("user", userId, jsonOf("id" to userId, "email" to email, "password" to hashPassword(password), "name" to email.substringBefore('@')))
        val principal = Principal("user", userId, invitation.data.str("org_id"), userId, invitation.data.str("role") ?: "member")
        return JsonObject(acceptInvite(principal, invitationId) + jsonOf("user_id" to userId))
    }

    fun createSecret(
        principal: Principal,
        name: String,
        value: String,
        kind: String = "generic",
        allowedHosts: List<String> = emptyList(),
    ): JsonObject {
        requireOrgAdmin(principal)
        val id = newId("sec")
        val data = buildJsonObject {
            put("id", id)
            put("name", name)
            put("kind", kind)
            put("ciphertext", secrets.encrypt(value))
            put("version", 1)
            put("allowed_hosts", kotlinx.serialization.json.JsonArray(allowedHosts.map { JsonPrimitive(it) }))
        }
        store.put("secret", id, data, principal.orgId)
        return publicSecret(data)
    }

    fun listSecrets(principal: Principal): List<JsonObject> {
        requireOrgAdmin(principal)
        return store.list("secret", principal.orgId).map { publicSecret(it.data) }
    }

    fun updateSecret(principal: Principal, secretId: String, allowedHosts: List<String>): JsonObject {
        requireOrgAdmin(principal)
        owned(principal, "secret", secretId)
        val updated = store.update("secret", secretId) { current ->
            JsonObject(current.data + ("allowed_hosts" to kotlinx.serialization.json.JsonArray(allowedHosts.map { JsonPrimitive(it) })))
        } ?: throw PlatformException(404, "Secret not found")
        return publicSecret(updated.data)
    }

    fun rotateSecret(principal: Principal, secretId: String, value: String): JsonObject {
        requireOrgAdmin(principal)
        owned(principal, "secret", secretId)
        val updated = store.update("secret", secretId) { current ->
            val version = (current.data.int("version") ?: 1) + 1
            JsonObject(current.data + mapOf("ciphertext" to JsonPrimitive(secrets.encrypt(value)), "version" to JsonPrimitive(version)))
        } ?: throw PlatformException(404, "Secret not found")
        return publicSecret(updated.data)
    }

    fun secretValue(orgId: String, secretId: String): String {
        val secret = store.get("secret", secretId) ?: throw PlatformException(404, "Secret not found")
        if (secret.orgId != orgId) throw PlatformException(404, "Secret not found")
        return secrets.decrypt(secret.data.str("ciphertext")!!)
    }

    fun grant(principal: Principal, kind: String, resourceId: String, projectId: String): JsonObject {
        requireAdmin(principal)
        project(principal, projectId)
        owned(principal, kind, resourceId)
        val id = newId("grt")
        val data = jsonOf("id" to id, "kind" to kind, "resource_id" to resourceId, "project_id" to projectId)
        store.put("grant", id, data, principal.orgId, projectId)
        return data
    }

    fun createProvider(principal: Principal, name: String, api: String?, baseUrl: String?, secretId: String?): JsonObject {
        requireOrgAdmin(principal)
        val catalog = ProviderCatalog.find(name)
        val resolvedApi = api?.takeIf { it.isNotBlank() } ?: catalog?.api ?: "openai-completions"
        val resolvedBase = baseUrl?.takeIf { it.isNotBlank() } ?: catalog?.baseUrl
            ?: throw PlatformException(400, "base_url is required")
        if (secretId != null) {
            val secret = store.get("secret", secretId) ?: throw PlatformException(404, "Secret not found")
            if (secret.orgId != principal.orgId) throw PlatformException(404, "Secret not found")
        }
        val id = newId("mpc")
        val data = jsonOf("id" to id, "name" to name, "api" to resolvedApi, "base_url" to resolvedBase, "secret_id" to secretId)
        store.put("provider", id, data, principal.orgId)
        return data
    }

    fun createModel(principal: Principal, providerId: String, name: String): JsonObject {
        requireOrgAdmin(principal)
        owned(principal, "provider", providerId)
        val id = newId("mdl")
        val data = jsonOf("id" to id, "provider_id" to providerId, "name" to name)
        store.put("model", id, data, principal.orgId)
        return data
    }

    fun createMachine(principal: Principal, name: String): JsonObject {
        requireOrgAdmin(principal)
        val id = newId("mch")
        val token = newToken("mdt_")
        val data = jsonOf(
            "id" to id, "name" to name, "source_kind" to "byo", "lifecycle_state" to "active",
            "token_hash" to sha256Hex(token), "workspace" to dataDir.resolve("machines").resolve(id).toString(),
        )
        store.put("machine", id, data, principal.orgId)
        return JsonObject(data + ("token" to JsonPrimitive(token)))
    }

    fun createPool(
        principal: Principal,
        name: String,
        provider: String,
        workspaceRoot: String?,
        image: String? = null,
        network: String? = null,
    ): JsonObject {
        requireOrgAdmin(principal)
        val id = newId("pol")
        val data = jsonOf(
            "id" to id, "name" to name, "provider" to provider,
            "workspace_root" to (workspaceRoot ?: dataDir.resolve("pools").resolve(id).toString()),
            "image" to image, "network" to (network ?: if (provider in setOf("docker", "podman", "container")) "none" else null),
        )
        store.put("pool", id, data, principal.orgId)
        return data
    }

    fun authenticateMachine(token: String, touch: Boolean = true): Record {
        val machine = store.find("machine") { it.data.str("token_hash") == sha256Hex(token) }
            ?: throw PlatformException(401, "Invalid machine token")
        if (machine.data.str("lifecycle_state") == "disabled") throw PlatformException(409, "Machine is disabled")
        if (!touch) {
            machines.heartbeat(machine.id)
            return machine
        }
        val updated = store.update("machine", machine.id) { current ->
            if (current.data.str("lifecycle_state") == "disabled") throw PlatformException(409, "Machine is disabled")
            JsonObject(current.data + ("connection_state" to JsonPrimitive("online")))
        } ?: throw PlatformException(401, "Invalid machine token")
        machines.heartbeat(updated.id)
        return updated
    }

    fun createConfig(principal: Principal, projectId: String, source: String, format: String): JsonObject {
        requireOperate(principal)
        project(principal, projectId)
        val compiled = compileAgentConfig(parseConfigSource(source, format))
        val id = newId("acfg")
        val data = buildJsonObject {
            put("id", id)
            put("project_id", projectId)
            put("source", source)
            put("source_format", format)
            put("compiled", compiled.toJson())
        }
        store.put("config", id, data, principal.orgId, projectId)
        return data
    }

    fun createProfile(principal: Principal, projectId: String, name: String, configId: String): JsonObject {
        requireOperate(principal)
        project(principal, projectId)
        ownedProject(projectId, "config", configId)
        val id = newId("aprf")
        val data = jsonOf("id" to id, "project_id" to projectId, "name" to name, "config_id" to configId)
        store.put("profile", id, data, principal.orgId, projectId)
        return data
    }

    fun advanceProfile(principal: Principal, profileId: String, configId: String, projectId: String? = null): JsonObject {
        requireOperate(principal)
        val profile = owned(principal, "profile", profileId)
        if (projectId != null && profile.projectId != projectId) throw PlatformException(404, "profile not found")
        ownedProject(profile.projectId!!, "config", configId)
        val data = JsonObject(profile.data + ("config_id" to JsonPrimitive(configId)))
        store.put("profile", profileId, data, principal.orgId, profile.projectId)
        return data
    }

    fun createSkill(principal: Principal, name: String, description: String, body: String, projectId: String?): JsonObject {
        requireOperate(principal)
        if (projectId != null) project(principal, projectId) else requireOrgScope(principal)
        val id = newId("skl")
        val revision = newId("skr")
        val data = jsonOf("id" to id, "name" to name, "description" to description, "revision" to revision, "body" to body)
        store.put("skill", id, data, principal.orgId, projectId)
        store.put("skill_revision", revision, data, principal.orgId, projectId)
        return jsonOf("id" to id, "name" to name, "description" to description, "revision" to revision)
    }

    fun createMemoryStore(principal: Principal, projectId: String, name: String): JsonObject {
        requireOperate(principal)
        project(principal, projectId)
        val id = newId("mem")
        val data = jsonOf("id" to id, "name" to name, "project_id" to projectId)
        store.put("memory", id, data, principal.orgId, projectId)
        return data
    }

    fun writeMemory(projectId: String, storeName: String, path: String, content: String) {
        val memory = store.list("memory", projectId = projectId).firstOrNull { it.data.str("name") == storeName }
            ?: throw PlatformException(404, "Memory store not found")
        store.putBlob("memory-file", "${memory.id}:$path", content.toByteArray(), "text/plain")
    }

    fun readMemory(projectId: String, storeName: String, path: String): String {
        val memory = store.list("memory", projectId = projectId).firstOrNull { it.data.str("name") == storeName }
            ?: throw PlatformException(404, "Memory store not found")
        return store.getBlob("memory-file", "${memory.id}:$path")?.second?.decodeToString()
            ?: throw PlatformException(404, "Memory file not found")
    }

    fun createWebhook(principal: Principal, projectId: String, url: String, secret: String?, eventTypes: List<String>): JsonObject {
        requireOperate(principal)
        project(principal, projectId)
        UrlPolicy.checkPublicHttp(url, allowPrivateNetwork)
        val id = newId("wh")
        val data = buildJsonObject {
            put("id", id)
            put("url", url)
            put("secret", secret)
            put("event_types", buildJsonArray { eventTypes.forEach { add(JsonPrimitive(it)) } })
            put("project_id", projectId)
        }
        store.put("webhook", id, data, principal.orgId, projectId)
        return JsonObject(data.filterKeys { it != "secret" })
    }

    fun createCron(principal: Principal, projectId: String, cron: String, timezone: String, profileId: String?, agentId: String?, message: String): JsonObject {
        requireOperate(principal)
        project(principal, projectId)
        if (agentId.isNullOrBlank() && profileId.isNullOrBlank()) throw PlatformException(400, "agent_id or profile_id is required")
        if (!agentId.isNullOrBlank()) ownedProject(projectId, "agent", agentId)
        if (!profileId.isNullOrBlank()) ownedProject(projectId, "profile", profileId)
        val id = newId("cron")
        val data = jsonOf(
            "id" to id, "project_id" to projectId, "cron" to cron, "timezone" to timezone,
            "profile_id" to profileId, "agent_id" to agentId, "message" to message, "enabled" to true,
            "next_run_at" to nextCron(cron, timezone),
        )
        store.put("cron", id, data, principal.orgId, projectId)
        return data
    }

    fun createBudget(principal: Principal, scope: String, scopeId: String, interval: String, amountUsd: String): JsonObject {
        requireOrgAdmin(principal)
        val id = newId("bdg")
        val data = jsonOf("id" to id, "scope" to scope, "scope_id" to scopeId, "interval" to interval, "amount_usd" to amountUsd, "usage" to "0")
        store.put("budget", id, data, principal.orgId)
        return data
    }

    fun createIntegration(principal: Principal, projectId: String, name: String, kind: String, settings: JsonObject): JsonObject {
        requireOperate(principal)
        project(principal, projectId)
        if (kind !in integrationKinds) throw PlatformException(400, "Unsupported integration kind")
        rejectPlaintextIntegrationCredentials(settings)
        val signingSecret = settings.str("signing_secret")?.takeIf { it.isNotBlank() }
        val signingSecretId = settings.str("signing_secret_id")?.takeIf { it.isNotBlank() }
        if (signingSecret != null && signingSecretId != null) {
            throw PlatformException(400, "Provide either signing_secret or signing_secret_id, not both")
        }
        settings.str("secret_id")?.let { secretId -> requireGrantedSecret(principal, projectId, secretId) }
        signingSecretId?.let { secretId -> requireGrantedSecret(principal, projectId, secretId) }
        settings.str("webhook_url")?.let { url -> checkIntegrationUrl(url, allowPrivateNetwork) }
        val id = newId("itg")
        val data = buildJsonObject {
            put("id", id)
            put("name", name)
            put("kind", kind)
            put("settings", settings)
            put("project_id", projectId)
            put("state", "connected")
            put("enabled", true)
        }
        store.put("integration", id, data, principal.orgId, projectId)
        return publicIntegration(data)
    }

    fun integrationSigningSecret(integration: Record): String? {
        val settings = integration.data.obj("settings") ?: return null
        settings.str("signing_secret")?.takeIf { it.isNotBlank() }?.let { return it }
        val secretId = settings.str("signing_secret_id")?.takeIf { it.isNotBlank() } ?: return null
        val orgId = integration.orgId ?: return null
        val projectId = integration.projectId ?: return null
        val secret = store.get("secret", secretId) ?: return null
        if (secret.orgId != orgId) return null
        if (!granted(projectId, "secret", secretId)) {
            throw PlatformException(403, "Secret is not granted to this project")
        }
        return runCatching { secretValue(orgId, secretId) }.getOrNull()
    }

    private fun requireGrantedSecret(principal: Principal, projectId: String, secretId: String) {
        val secret = store.get("secret", secretId) ?: throw PlatformException(404, "Secret not found")
        if (secret.orgId != principal.orgId) throw PlatformException(404, "Secret not found")
        if (!granted(projectId, "secret", secretId)) {
            throw PlatformException(403, "Secret is not granted to this project")
        }
    }

    private fun publicIntegration(data: JsonObject): JsonObject {
        val settings = data.obj("settings") ?: JsonObject(emptyMap())
        return JsonObject(data + ("settings" to publicIntegrationSettings(settings)))
    }

    fun createActor(principal: Principal, projectId: String, provider: String, tenant: String, user: String, name: String): JsonObject {
        requireOperate(principal)
        project(principal, projectId)
        val existing = store.list("actor", projectId = projectId).firstOrNull {
            it.data.str("provider") == provider && it.data.str("provider_tenant_id") == tenant && it.data.str("provider_user_id") == user
        }
        if (existing != null) return existing.data
        val id = newId("act")
        val data = jsonOf("id" to id, "provider" to provider, "provider_tenant_id" to tenant, "provider_user_id" to user, "display_name" to name)
        store.put("actor", id, data, principal.orgId, projectId)
        return data
    }

    fun issueOrgKey(principal: Principal, name: String, role: String? = null, projectIds: List<String> = emptyList()): JsonObject {
        requireOrgAdmin(principal)
        val resolvedRole = normalizeKeyRole(role) ?: "admin"
        requireIssuedRole(principal, resolvedRole)
        val scopedProjects = issuedProjectIds(principal, projectIds)
        val token = issueKey("org", principal.orgId!!, principal.orgId, name, resolvedRole, scopedProjects)
        return jsonOf("token" to token, "name" to name, "role" to resolvedRole, "project_ids" to scopedProjects.ifEmpty { null })
    }

    fun issuePersonalKey(principal: Principal, name: String, role: String? = null, projectIds: List<String> = emptyList()): JsonObject {
        val userId = principal.userId ?: throw PlatformException(403, "Personal keys require a user login")
        val resolvedRole = normalizeKeyRole(role) ?: defaultRoleForLegacyKey("user", principal.role)
        requireIssuedRole(principal, resolvedRole)
        val scopedProjects = issuedProjectIds(principal, projectIds)
        val token = issueKey("user", userId, principal.orgId, name, resolvedRole, scopedProjects)
        return jsonOf("token" to token, "name" to name, "kind" to "user", "role" to resolvedRole, "project_ids" to scopedProjects.ifEmpty { null })
    }

    fun updateSkill(principal: Principal, skillId: String, description: String?, body: String?): JsonObject {
        requireOperate(principal)
        val skill = owned(principal, "skill", skillId)
        if (skill.projectId == null) requireOrgScope(principal)
        val revision = newId("skr")
        val data = JsonObject(skill.data + mapOf(
            "description" to JsonPrimitive(description ?: skill.data.str("description").orEmpty()),
            "body" to JsonPrimitive(body ?: skill.data.str("body").orEmpty()),
            "revision" to JsonPrimitive(revision),
        ))
        store.put("skill", skillId, data, principal.orgId, skill.projectId)
        store.put("skill_revision", revision, data, principal.orgId, skill.projectId)
        return jsonOf("id" to skillId, "name" to data.str("name"), "description" to data.str("description"), "revision" to revision)
    }

    fun disableMachine(principal: Principal, machineId: String): JsonObject {
        requireOrgAdmin(principal)
        val machine = owned(principal, "machine", machineId)
        machines.markOffline(machineId)
        val data = JsonObject(machine.data + mapOf(
            "lifecycle_state" to JsonPrimitive("disabled"),
            "connection_state" to JsonPrimitive("offline"),
        ))
        store.put("machine", machineId, data, principal.orgId)
        return JsonObject(data.filterKeys { it != "token_hash" })
    }

    fun project(principal: Principal, projectId: String): Record {
        val project = store.get("project", projectId) ?: throw PlatformException(404, "Project not found")
        if (project.orgId != principal.orgId) throw PlatformException(404, "Project not found")
        if (!principal.allowsProject(projectId)) throw PlatformException(404, "Project not found")
        if (!principal.canRead()) throw PlatformException(403, "Read access required")
        return project
    }

    fun owned(principal: Principal, kind: String, id: String): Record {
        val record = store.get(kind, id) ?: throw PlatformException(404, "$kind not found")
        if (record.orgId != null && record.orgId != principal.orgId) throw PlatformException(404, "$kind not found")
        if (record.projectId != null && !principal.allowsProject(record.projectId)) {
            throw PlatformException(404, "$kind not found")
        }
        return record
    }

    fun ownedProject(projectId: String, kind: String, id: String): Record {
        val record = store.get(kind, id) ?: throw PlatformException(404, "$kind not found")
        if (record.projectId != null && record.projectId != projectId) throw PlatformException(404, "$kind not found")
        return record
    }

    fun requireAdmin(principal: Principal) {
        if (!principal.canAdmin()) throw PlatformException(403, "Admin role required")
    }

    fun requireOrgScope(principal: Principal) {
        if (principal.projectIds != null) throw PlatformException(403, "Organization-wide key required")
    }

    fun requireOrgAdmin(principal: Principal) {
        requireAdmin(principal)
        requireOrgScope(principal)
    }

    private fun requireIssuedRole(principal: Principal, role: String) {
        if (roleRank(role) > roleRank(principal.role)) {
            throw PlatformException(403, "Cannot issue a key with a higher role")
        }
    }

    private fun issuedProjectIds(principal: Principal, requested: List<String>): List<String> {
        val allowed = principal.projectIds ?: return requested
        if (requested.isEmpty()) throw PlatformException(403, "Project-scoped keys must specify project_ids")
        if (requested.any { it !in allowed }) throw PlatformException(403, "project_ids exceed the caller scope")
        return requested
    }

    fun requireOperate(principal: Principal) {
        if (!principal.canOperate()) throw PlatformException(403, "Operator role required")
    }

    fun requireRead(principal: Principal) {
        if (!principal.canRead()) throw PlatformException(403, "Read access required")
    }

    fun granted(projectId: String, kind: String, resourceId: String): Boolean {
        val resource = store.get(kind, resourceId) ?: return false
        if (resource.projectId == projectId) return true
        return store.list("grant", projectId = projectId).any { it.data.str("kind") == kind && it.data.str("resource_id") == resourceId }
    }

    private fun issueKey(
        kind: String,
        subject: String,
        orgId: String?,
        name: String,
        role: String? = null,
        projectIds: List<String> = emptyList(),
    ): String {
        val token = newToken(if (kind == "org") "adk_org_" else "adk_pat_")
        val id = newId("key")
        val resolvedRole = normalizeKeyRole(role)
        projectIds.forEach { projectId ->
            val project = store.get("project", projectId) ?: throw PlatformException(404, "Project not found")
            if (project.orgId != orgId) throw PlatformException(404, "Project not found")
        }
        store.put(
            "api_key", id,
            jsonOf(
                "id" to id, "kind" to kind, "user_id" to if (kind == "user") subject else null,
                "hash" to sha256Hex(token), "name" to name, "revoked" to false,
                "org_id" to orgId, "role" to resolvedRole,
                "project_ids" to projectIds.ifEmpty { null },
            ),
            orgId,
        )
        return token
    }

    private fun publicSecret(data: JsonObject) = jsonOf(
        "id" to data.str("id"), "name" to data.str("name"), "kind" to data.str("kind"), "version" to data.int("version"),
        "allowed_hosts" to allowedHosts(data),
    )
}
