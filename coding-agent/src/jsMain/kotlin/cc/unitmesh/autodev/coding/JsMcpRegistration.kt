package cc.unitmesh.autodev.coding

import kotlin.js.json

private const val STATELESS_PROTOCOL = "2026-07-28"
private val SERVER_NAME = Regex("^[A-Za-z0-9_-]+$")
private val EXPOSURES = setOf("codemode", "deferred", "direct", "hidden")
private val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")

private fun present(value: dynamic): Boolean = value != null && jsTypeOf(value) != "undefined"

private fun isRecord(value: dynamic): Boolean =
    value != null && jsTypeOf(value) == "object" && js("Array").isArray(value) != true

private fun isStringRecord(value: dynamic): Boolean {
    if (!isRecord(value)) return false
    val keys = js("Object").keys(value)
    for (index in 0 until (keys.length as Int)) {
        if (jsTypeOf(value[keys[index]]) != "string") return false
    }
    return true
}

private fun parseUrl(value: String): dynamic =
    js("(function(href){try{return new URL(href);}catch(_){return null;}})")(value)

private fun items(value: dynamic): List<dynamic> =
    if (value == null) emptyList() else List(value.length as Int) { value[it] }

private fun mcpNamespace(server: String): String = "mcp__" + server.replace("-", "_")

private fun cloneOpaque(value: dynamic): dynamic {
    if (value == null) return value
    val kind = jsTypeOf(value)
    if (kind == "function" || kind != "object") return value
    if (js("Array").isArray(value) == true) {
        val copy = js("[]")
        for (index in 0 until (value.length as Int)) copy.push(cloneOpaque(value[index]))
        return copy
    }
    val copy = js("({})")
    val keys = js("Object").keys(value)
    for (index in 0 until (keys.length as Int)) {
        val key = keys[index] as String
        copy[key] = cloneOpaque(value[key])
    }
    return copy
}

/** Clone JSON-like config and keep opaque factories by identity. Never invoke them. */
private fun cloneConfig(value: dynamic): dynamic {
    if (value == null || jsTypeOf(value) != "object") return value
    return try {
        js("structuredClone")(value)
    } catch (_: dynamic) {
        cloneOpaque(value)
    }
}

private fun resolveExposureAlias(value: dynamic): dynamic =
    if (value == "codemode-deferred") "codemode" else value

private fun resolveExposureAliases(value: dynamic): dynamic {
    val resolved = cloneConfig(value)
    if (present(value.exposure)) resolved.exposure = resolveExposureAlias(value.exposure)
    if (isRecord(value.toolExposure)) {
        val mapped = js("({})")
        val keys = js("Object").keys(value.toolExposure)
        for (index in 0 until (keys.length as Int)) {
            val key = keys[index] as String
            mapped[key] = resolveExposureAlias(value.toolExposure[key])
        }
        resolved.toolExposure = mapped
    }
    return resolved
}

private fun isExposure(value: dynamic): Boolean = value is String && value in EXPOSURES

private fun checkExposures(entry: dynamic): String? {
    val names = EXPOSURES.joinToString(", ") { "\"$it\"" }
    if (present(entry.exposure) && !isExposure(entry.exposure)) return "exposure must be one of $names"
    if (present(entry.toolExposure)) {
        if (!isRecord(entry.toolExposure)) return "toolExposure must map tool names to exposures"
        val keys = js("Object").keys(entry.toolExposure)
        for (index in 0 until (keys.length as Int)) {
            val tool = keys[index] as String
            if (!isExposure(entry.toolExposure[tool])) return "toolExposure \"$tool\" must be one of $names"
        }
    }
    return null
}

private fun isLoopbackRedirectUri(value: String): Boolean {
    val url = parseUrl(value) ?: return false
    return url.protocol == "http:" && (url.hostname as String) in LOOPBACK &&
        url.search == "" && url.hash == ""
}

private fun metadataDocumentCallback(callbackUrl: String?): String? {
    if (callbackUrl == null) return null
    val url = parseUrl(callbackUrl) ?: return "oauth.clientRegistration \"cimd\" requires oauth.callbackUrl on localhost or 127.0.0.1 with path /callback"
    return if (url.hostname != "[::1]" && url.pathname == "/callback") null
    else "oauth.clientRegistration \"cimd\" requires oauth.callbackUrl on localhost or 127.0.0.1 with path /callback"
}

private fun validateOAuth(value: dynamic): String? {
    if (!present(value)) return null
    if (!isRecord(value)) return "oauth must be an object"
    if (present(value.clientId) && jsTypeOf(value.clientId) != "string") return "oauth.clientId must be a string"
    if (present(value.clientSecret) && jsTypeOf(value.clientSecret) != "string") {
        return "oauth.clientSecret must be a string"
    }
    val port = value.callbackPort
    if (present(port) && (jsTypeOf(port) != "number" || js("Number").isInteger(port) != true ||
            (port as Double) < 1.0 || (port as Double) > 65535.0)
    ) {
        return "oauth.callbackPort must be a port number"
    }
    if (present(value.callbackUrl)) {
        if (jsTypeOf(value.callbackUrl) != "string" || !isLoopbackRedirectUri(value.callbackUrl as String)) {
            return "oauth.callbackUrl must be an http URI on localhost, 127.0.0.1, or [::1] without query or fragment"
        }
        val urlPort = parseUrl(value.callbackUrl as String)?.port as? String
        if (!urlPort.isNullOrEmpty() && present(port) && urlPort.toInt() != (port as Double).toInt()) {
            return "oauth.callbackUrl and oauth.callbackPort name different ports"
        }
    }
    if (present(value.scope) && jsTypeOf(value.scope) != "string") return "oauth.scope must be a string"
    if (present(value.clientName) && (jsTypeOf(value.clientName) != "string" || (value.clientName as String).isBlank())) {
        return "oauth.clientName must be a non-empty string"
    }
    val registration = value.clientRegistration
    if (present(registration) && registration != "auto" && registration != "dcr") {
        if (registration != "cimd") return "oauth.clientRegistration must be \"auto\", \"dcr\", or \"cimd\""
        if (present(value.clientId) || present(value.clientName)) {
            return "oauth.clientRegistration \"cimd\" cannot be combined with oauth.clientId or oauth.clientName"
        }
        val callbackError = metadataDocumentCallback(value.callbackUrl as? String)
        if (callbackError != null) return callbackError
    }
    val metadataUrl = value.authServerMetadataUrl
    if (present(metadataUrl)) {
        val url = if (jsTypeOf(metadataUrl) == "string") parseUrl(metadataUrl as String) else null
        val host = url?.hostname as? String
        if (url == null || !(url.protocol == "https:" || (url.protocol == "http:" && host in LOOPBACK))) {
            return "oauth.authServerMetadataUrl must be an https URL, or http on localhost, 127.0.0.1, or [::1]"
        }
    }
    return null
}

private fun validateBaseFields(entry: dynamic): String? {
    if (present(entry.enabled) && jsTypeOf(entry.enabled) != "boolean") return "enabled must be a boolean"
    if (present(entry.protocol) && entry.protocol != "auto" && entry.protocol != STATELESS_PROTOCOL) {
        return "protocol must be \"auto\" or \"$STATELESS_PROTOCOL\""
    }
    if (present(entry.description) && jsTypeOf(entry.description) != "string") return "description must be a string"
    if (present(entry.timeout) && (jsTypeOf(entry.timeout) != "number" || !((entry.timeout as Double) > 0.0))) {
        return "timeout must be a positive number of seconds"
    }
    return null
}

private fun validateHttpFields(entry: dynamic, url: String): String? {
    val parsed = parseUrl(url)
    if (parsed == null || (parsed.protocol != "http:" && parsed.protocol != "https:")) {
        return "url must be an http or https URL"
    }
    if (present(entry.headers) && !isStringRecord(entry.headers)) return "headers must map names to strings"
    return validateOAuth(entry.oauth)
}

private fun validateStdioFields(entry: dynamic): String? {
    if (present(entry.args)) {
        if (js("Array").isArray(entry.args) != true) return "args must be an array of strings"
        for (item in items(entry.args)) if (jsTypeOf(item) != "string") return "args must be an array of strings"
    }
    if (present(entry.env) && !isStringRecord(entry.env)) return "env must map names to strings"
    if (present(entry.cwd) && jsTypeOf(entry.cwd) != "string") return "cwd must be a string"
    return null
}

private fun checkAuth(auth: dynamic, url: String): String? {
    if (!present(auth)) return null
    if (!isRecord(auth) || jsTypeOf(auth.provider) != "string" || (auth.provider as String).isEmpty()) {
        return "auth.provider must be a provider name"
    }
    val parsed = parseUrl(url) ?: return "auth requires an https URL, or http on localhost, 127.0.0.1, or [::1]"
    if (parsed.protocol != "https:" && (parsed.hostname as String) !in LOOPBACK) {
        return "auth requires an https URL, or http on localhost, 127.0.0.1, or [::1]"
    }
    return null
}

/** Validate one mcpServers entry. Returns the resolved config, or an error message. */
internal fun validateMcpServerConfig(name: String, raw: dynamic): dynamic {
    if (!SERVER_NAME.matches(name)) return "invalid server name \"$name\" (use letters, digits, \"_\" and \"-\")"
    if (!isRecord(raw)) return "server \"$name\" must be an object"
    val resolved = resolveExposureAliases(raw)
    val fieldsError = validateBaseFields(resolved)
    if (fieldsError != null) return "server \"$name\": $fieldsError"
    if (resolved.type == "sse") {
        return "server \"$name\": legacy SSE transport is not supported; use the streamable HTTP URL"
    }
    val http = jsTypeOf(resolved.url) == "string" &&
        (!present(resolved.type) || resolved.type == "http" || resolved.type == "streamable-http")
    val stdio = jsTypeOf(resolved.command) == "string" && (!present(resolved.type) || resolved.type == "stdio")
    val transportError = when {
        http -> validateHttpFields(resolved, resolved.url as String)
        stdio -> validateStdioFields(resolved)
        else -> return "server \"$name\" needs either \"command\" (stdio) or \"url\" (streamable HTTP)"
    }
    if (transportError != null) return "server \"$name\": $transportError"
    val extra = checkExposures(resolved) ?: if (http) checkAuth(resolved.auth, resolved.url as String) else null
    if (extra != null) return "server \"$name\": $extra"
    return resolved
}

private fun newRegistry(): dynamic {
    val servers: dynamic = js("new Map()")
    var listener: dynamic = null
    fun notify() {
        if (listener != null) listener()
    }
    val registry: dynamic = json()
    registry.register = { server: dynamic ->
        servers.set(server.name, server)
        notify()
    }
    registry.unregister = { name: String, extensionPath: String ->
        if (servers.get(name)?.extensionPath == extensionPath) {
            servers.delete(name)
            notify()
        }
    }
    registry.get = { name: String -> servers.get(name) }
    registry.list = {
        val listed = js("[]")
        val values = js("Array").from(servers.values())
        for (index in 0 until (values.length as Int)) {
            val server = values[index]
            listed.push(json(
                "name" to server.name,
                "config" to cloneConfig(server.config),
                "extensionPath" to server.extensionPath,
            ))
        }
        listed
    }
    registry.setChangeListener = { next: dynamic -> listener = next }
    return registry
}

private fun registryOf(runtime: dynamic): dynamic {
    installMcpRuntime(runtime)
    return runtime.mcpServers
}

/** Metadata is only announced to the current host. No transport is created here. */
internal class McpRegistrationEvents(runtime: dynamic, private val dispatch: JsExtensionDispatch) {
    private val registry = registryOf(runtime)
    private val reported = mutableSetOf<String>()
    private var closed = false

    init {
        registry.setChangeListener {
            val event = json("type" to "mcp_servers_change", "servers" to registry.list())
            dispatch.emit(event).catch<dynamic> { error: dynamic ->
                if (!closed) dispatch.reportError(json(
                    "event" to "mcp_servers_change", "error" to extensionErrorMessage(error),
                    "extensionPath" to "<runtime>",
                ))
                undefined
            }
            reportUnhandled()
        }
    }

    fun reportUnhandled() {
        if (closed || dispatch.hasHandlers("mcp_servers_change")) return
        for (entry in items(registry.list())) {
            val name = entry.name as String
            if (!reported.add(name)) continue
            dispatch.reportError(json(
                "extensionPath" to entry.extensionPath, "event" to "register_mcp_server",
                "error" to ("MCP server \"$name\" is registered, but no loaded extension connects MCP servers; " +
                    "another extension may have replaced the built-in MCP support"),
            ))
        }
    }

    fun close() {
        closed = true
        registry.setChangeListener(undefined)
        reported.clear()
    }
}

private fun registrationError(message: String): Nothing {
    throw js("new Error(message)")
}

/** Committed servers with this factory's still-queued writes overlaid. */
private fun overlayQueued(registry: dynamic, queued: Map<String, dynamic>): List<dynamic> {
    val visible = mutableListOf<dynamic>()
    for (server in items(registry.list())) {
        if (!queued.containsKey(server.name as String)) visible.add(server)
    }
    for (stored in queued.values) visible.add(stored)
    return visible
}

private fun mcpConflict(path: String, servers: List<dynamic>, name: String): String? {
    val current = servers.firstOrNull { it.name == name }
    val owner = current?.extensionPath as? String
    if (owner != null && owner != path) {
        return "MCP server \"$name\" is already registered by extension \"$owner\""
    }
    val clash = servers.firstOrNull { server ->
        server.name != name && mcpNamespace(server.name as String) == mcpNamespace(name)
    }
    if (clash != null) return "MCP server \"$name\" conflicts with registered server \"${clash.name}\""
    return null
}

private fun rejectMcpConflict(path: String, servers: List<dynamic>, name: String) {
    val conflict = mcpConflict(path, servers, name) ?: return
    registrationError(conflict)
}

/** Attach Pi-shaped in-memory MCP registry and pending namespaces to a runtime. */
internal fun installMcpRuntime(runtime: dynamic) {
    if (runtime.mcpServers == null || jsTypeOf(runtime.mcpServers.list) != "function") {
        runtime.mcpServers = newRegistry()
    }
    if (runtime.pendingNamespaces == null || jsTypeOf(runtime.pendingNamespaces.set) != "function") {
        runtime.pendingNamespaces = js("new Map()")
    }
}

/**
 * Bind MCP registration methods. Pass the loader applyRuntimeChange so load-time writes
 * commit only after a successful factory. onRelease receives the unload rollback.
 */
internal fun installMcpApi(
    api: dynamic,
    runtime: dynamic,
    path: String,
    guard: () -> Unit,
    onRelease: (() -> Unit) -> Unit,
    applyChange: (() -> Unit) -> Unit = { change -> change() },
) {
    installMcpRuntime(runtime)
    val pending = mutableListOf<dynamic>()
    // Track committed objects from this API instance. Path-only cleanup would drop a sibling factory.
    val owned = mutableMapOf<String, dynamic>()
    // Load-time writes stay queued, so later calls in the same factory must see them.
    val queued = mutableMapOf<String, dynamic>()
    api.registerMcpServer = { name: dynamic, config: dynamic ->
        guard()
        val serverName = name as? String ?: ""
        val validated = validateMcpServerConfig(serverName, config)
        if (validated is String) {
            registrationError("Invalid MCP server registered by extension \"$path\": $validated")
        }
        val registry = registryOf(runtime)
        rejectMcpConflict(path, overlayQueued(registry, queued), serverName)
        val stored = json(
            "name" to serverName,
            "config" to cloneConfig(validated),
            "extensionPath" to path,
        )
        queued[serverName] = stored
        applyChange {
            val live = registryOf(runtime)
            // Another factory may have committed the same name or namespace while this load waited.
            rejectMcpConflict(path, items(live.list()), serverName)
            live.register(stored)
            owned[serverName] = stored
            if (queued[serverName] === stored) queued.remove(serverName)
        }
    }
    api.unregisterMcpServer = { name: dynamic ->
        guard()
        val serverName = name as? String ?: ""
        queued.remove(serverName)
        applyChange {
            val registry = registryOf(runtime)
            val current = registry.get(serverName)
            // Same path is not ownership: a sibling or later generation may hold the live object.
            if (current != null && current === owned[serverName]) registry.unregister(serverName, path)
            if (registry.get(serverName) !== owned[serverName]) owned.remove(serverName)
        }
    }
    api.getMcpServers = {
        guard()
        registryOf(runtime).list()
    }
    api.registerPendingNamespace = { namespace: dynamic, ready: dynamic ->
        guard()
        val settled = ready.then { _: dynamic -> undefined }
        val entry = json("namespace" to namespace, "ready" to settled)
        runtime.pendingNamespaces.set(namespace.name, entry)
        pending.add(entry)
        val end = {
            if (runtime.pendingNamespaces.get(namespace.name) === entry) {
                runtime.pendingNamespaces.delete(namespace.name)
            }
            pending.removeAll { it === entry }
        }
        settled.then(end, end)
        Unit
    }
    api.getPendingNamespaces = {
        guard()
        js("Array").from(runtime.pendingNamespaces.values())
    }
    onRelease {
        val registry = runtime.mcpServers
        if (registry != null && jsTypeOf(registry.get) == "function") {
            for ((name, stored) in owned.entries.toList()) {
                if (registry.get(name) === stored) registry.unregister(name, path)
            }
        }
        owned.clear()
        queued.clear()
        val namespaces = runtime.pendingNamespaces
        if (namespaces != null) {
            for (entry in pending.toList()) {
                val name = entry.namespace?.name
                if (name != null && namespaces.get(name) === entry) namespaces.delete(name)
            }
        }
        pending.clear()
    }
}
