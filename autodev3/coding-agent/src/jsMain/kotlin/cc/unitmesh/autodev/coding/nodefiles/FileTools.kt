@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.nodefiles

import cc.unitmesh.autodev.coding.tools.*
import kotlin.js.Promise
import kotlin.js.json
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal suspend fun awaitNode(value: dynamic): dynamic =
    if (value == null || jsTypeOf(value.then) != "function") value else value.unsafeCast<Promise<dynamic>>().await()

internal fun checkAbort(signal: dynamic) {
    check(signal?.aborted != true) { "Operation aborted" }
}

// Register reservations synchronously, before the first asynchronous filesystem probe.
private fun request(block: suspend () -> dynamic): Promise<dynamic> =
    CoroutineScope(Dispatchers.Unconfined).promise(start = CoroutineStart.UNDISPATCHED) {
        try {
            block()
        } catch (failure: dynamic) {
            if (failure is Throwable) throw failure
            error(failure?.message as? String ?: js("String")(failure) as String)
        }
    }

internal fun fileResult(text: String, details: dynamic = undefined): dynamic = json(
    "content" to arrayOf(json("type" to "text", "text" to text)), "details" to details
)

// A public diff boundary lets the Node host supply the same implementation for preview and commit.
@JsExport
fun generateEditDiff(path: String, base: String, changed: String, replacements: dynamic, contextLines: Int = 4): dynamic =
    jsGenerateEditDiff(path, base, changed, replacements, contextLines)

private fun NodeFiles.queued(names: Array<String>, action: dynamic) = request {
    val keys = names.mapIndexed { i, name -> key(binding(path.resolve(name), i > 0)) }
    queue.withPaths(keys) { awaitNode(action()) }
}

private fun NodeFiles.factory(name: String, description: String, schema: JsonObject): (String, dynamic) -> dynamic =
    { cwd, options ->
        val ops = options?.operations
        val workspace = Workspace(this, cwd, ops, remoteRead = name == "read" && ops != null)
        val execute = { _: dynamic, input: dynamic, signal: dynamic, _: dynamic, context: dynamic ->
            request {
                checkAbort(signal)
                // Snapshot mutable JS arguments before a queued call can suspend.
                val args: dynamic = when (name) {
                    "edit" -> {
                        val raw = Json.parseToJsonElement(JSON.stringify(input)).jsonObject
                        JSON.parse<dynamic>(prepareEditArguments(raw).toString())
                    }
                    "write" -> json("path" to input.path, "content" to input.content)
                    else -> input
                }
                val path = requireNotNull(args?.path as? String) { "Expected string 'path'" }
                val files = workspace.candidates(path, context, write = name == "write")
                if (name == "read") workspace.read(files, args, signal)
                else queue.withPaths(files.map { key(it.bound) }) {
                    checkAbort(signal)
                    if (name == "edit") workspace.edit(files, args, signal) else workspace.write(files, args, signal)
                }
            }
        }
        val tool: dynamic = json(
            "name" to name, "label" to name, "description" to description,
            "parameters" to JSON.parse<dynamic>(schema.toString()),
            "constrainedSampling" to json("type" to "json_schema", "strict" to "prefer"),
            "execute" to execute
        )
        if (name == "edit") tool.prepareArguments = { input: dynamic -> jsPrepareEditArguments(input) }
        if (name == "read") tool.outputSchema = json("type" to "string")
        tool
    }

@JsExport
fun jsNodeFileTools(host: dynamic): dynamic {
    val node = NodeFiles(host)
    val editList = buildJsonObject {
        put("type", "array")
        put("minItems", 1)
        put("items", parameters("oldText" to stringField, "newText" to stringField, required = listOf("oldText", "newText")))
    }
    val edit = node.factory("edit", "Replace unique, non-overlapping text regions of the original file.",
        parameters("path" to stringField, "edits" to editList, required = listOf("path", "edits")))
    val write = node.factory("write", "Create or overwrite a text file, creating parent directories as needed.",
        parameters("path" to stringField, "content" to stringField, required = listOf("path", "content")))
    val read = node.factory("read", "Read text from a 1-based line offset, with an optional line limit.",
        parameters("path" to stringField, "offset" to field("number"), "limit" to field("number"), required = listOf("path")))
    val single = { file: String, action: dynamic -> node.queued(arrayOf(file), action) }
    val many = { files: Array<String>, action: dynamic -> node.queued(files, action) }
    return json(
        "createEditTool" to edit, "createWriteTool" to write, "createReadTool" to read,
        "withFileMutationQueue" to single, "withFileMutationQueues" to many
    )
}
