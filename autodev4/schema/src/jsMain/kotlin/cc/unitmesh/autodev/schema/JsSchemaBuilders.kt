@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.schema

// Builders emit ordinary JS objects so bigint bounds and nested schemas stay intact.

private fun emptyObject(): dynamic = js("({})")

private fun copyObject(value: dynamic): dynamic = js("Object.assign")(emptyObject(), value)

private fun optionsOrEmpty(options: dynamic): dynamic =
    if (js("options === undefined") as Boolean) emptyObject() else options

private fun assignOptions(target: dynamic, options: dynamic): dynamic {
    val extra = optionsOrEmpty(options)
    if (extra != null) js("Object.assign")(target, extra)
    return target
}

private fun typed(type: String, options: dynamic): dynamic {
    val result = emptyObject()
    result["type"] = type
    return assignOptions(result, options)
}

private fun marked(value: dynamic): Boolean =
    value is Optional

@JsExport
class Optional(val schema: dynamic)

@JsExport
fun jsOpt(schema: dynamic): Optional = Optional(schema)

@JsExport
fun jsStr(options: dynamic = undefined): dynamic = typed("string", options)

@JsExport
fun jsNum(options: dynamic = undefined): dynamic = typed("number", options)

@JsExport
fun jsInt(options: dynamic = undefined): dynamic = typed("integer", options)

@JsExport
fun jsBigint(options: dynamic = undefined): dynamic = typed("bigint", options)

@JsExport
fun jsBool(options: dynamic = undefined): dynamic = typed("boolean", options)

@JsExport
fun jsNul(options: dynamic = undefined): dynamic = typed("null", options)

@JsExport
fun jsBytes(options: dynamic = undefined): dynamic = typed("bytes", options)

@JsExport
fun jsUnknown(options: dynamic = undefined): dynamic = assignOptions(emptyObject(), options)

@JsExport
fun jsLit(value: dynamic, options: dynamic = undefined): dynamic {
    val result = emptyObject()
    result["const"] = value
    return assignOptions(result, options)
}

@JsExport
fun jsOneOf(values: dynamic, options: dynamic = undefined): dynamic {
    val result = emptyObject()
    result["enum"] = values
    return assignOptions(result, options)
}

@JsExport
fun jsUnion(schemas: dynamic, options: dynamic = undefined): dynamic {
    val result = emptyObject()
    result["anyOf"] = schemas
    return assignOptions(result, options)
}

@JsExport
fun jsNullable(schema: dynamic, options: dynamic = undefined): dynamic {
    val branches = js("[]")
    branches.push(schema)
    val nul = emptyObject()
    nul["type"] = "null"
    branches.push(nul)
    val result = emptyObject()
    result["anyOf"] = branches
    return assignOptions(result, options)
}

@JsExport
fun jsArr(items: dynamic, options: dynamic = undefined): dynamic {
    val result = emptyObject()
    result["type"] = "array"
    result["items"] = items
    return assignOptions(result, options)
}

@JsExport
fun jsTuple(items: dynamic, options: dynamic = undefined): dynamic {
    val result = emptyObject()
    result["type"] = "array"
    result["prefixItems"] = items
    result["items"] = false
    result["minItems"] = items.length
    return assignOptions(result, options)
}

@JsExport
fun jsMap(value: dynamic, options: dynamic = undefined): dynamic {
    val result = emptyObject()
    result["type"] = "object"
    result["additionalProperties"] = value
    return assignOptions(result, options)
}

@JsExport
fun jsUnsafe(schema: dynamic = undefined): dynamic =
    if (js("schema === undefined") as Boolean) emptyObject() else schema

@JsExport
fun jsRecursive(id: String, build: dynamic): dynamic {
    val self = emptyObject()
    self["\$ref"] = id
    val result = copyObject(build(self))
    result["\$id"] = id
    return result
}

@JsExport
fun jsObj(properties: dynamic, options: dynamic = undefined): dynamic {
    val opts = optionsOrEmpty(options)
    val props = emptyObject()
    val required = js("[]")
    val names = js("Object.keys")(properties)
    val count = names.length as Int
    for (index in 0 until count) {
        val name = names[index] as String
        val property = properties[name]
        if (marked(property)) {
            defineValue(props, name, property.schema)
        } else {
            defineValue(props, name, property)
            required.push(name)
        }
    }
    val result = emptyObject()
    result["type"] = "object"
    result["properties"] = props
    if ((required.length as Int) > 0) result["required"] = required
    if (!(js("opts.open === true") as Boolean)) result["additionalProperties"] = false
    val annotations = copyObject(opts)
    js("delete annotations.open")
    return assignOptions(result, annotations)
}
