package cc.unitmesh.autodev.coding

internal const val INVALID_USER_BASH_RESULT =
    "Invalid user_bash handler result: return undefined for local execution or exactly one valid { operations } or { result } object"

internal fun requireUserBashEvent(event: dynamic) {
    val objectEvent = event != null && jsTypeOf(event) == "object" && js("Array").isArray(event) != true
    val valid = objectEvent &&
        event.type == "user_bash" &&
        jsTypeOf(event.command) == "string" &&
        jsTypeOf(event.excludeFromContext) == "boolean" &&
        jsTypeOf(event.cwd) == "string"
    if (!valid) error("Invalid user_bash event")
}

internal fun isUnhandledUserBash(result: dynamic): Boolean =
    result === undefined || jsTypeOf(result) == "undefined"

private fun isObject(value: dynamic): Boolean = value != null && jsTypeOf(value) == "object"

private fun hasField(value: dynamic, name: String): Boolean =
    js("(function (object, key) { return key in object; })")(value, name) as Boolean

internal fun isUserBashEventResult(value: dynamic): Boolean {
    if (!isObject(value)) return false
    val hasOperations = value.operations !== undefined
    val hasResult = value.result !== undefined
    if (hasOperations == hasResult) return false
    if (hasOperations) {
        val operations = value.operations
        return isObject(operations) && jsTypeOf(operations.exec) == "function"
    }
    val result = value.result
    if (!isObject(result)) return false
    val exitCode = result.exitCode
    return jsTypeOf(result.output) == "string" &&
        hasField(result, "exitCode") &&
        (exitCode === undefined || jsTypeOf(exitCode) == "number") &&
        jsTypeOf(result.cancelled) == "boolean" &&
        jsTypeOf(result.truncated) == "boolean" &&
        (result.fullOutputPath === undefined || jsTypeOf(result.fullOutputPath) == "string") &&
        (result.fullOutputError === undefined || jsTypeOf(result.fullOutputError) == "string")
}
