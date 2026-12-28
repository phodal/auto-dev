package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.asJs
import cc.unitmesh.autodev.agent.asJson
import cc.unitmesh.autodev.coding.resources.PackagePlan
import cc.unitmesh.autodev.coding.resources.PackageScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

internal fun jsPackagePlan(
    cwd: String,
    agentDir: String,
    projectBaseDir: String,
    resolvePath: (input: String, baseDir: String) -> String,
    relativePath: (from: String, to: String) -> String,
    comparisonKey: (absolutePath: String) -> String,
): PackagePlan = PackagePlan(cwd, agentDir, projectBaseDir, resolvePath, relativePath, comparisonKey)

internal fun settingsScope(local: Boolean): PackageScope =
    if (local) PackageScope.Project else PackageScope.User

internal fun settingsPackages(layer: dynamic): List<JsonElement> {
    val packages = layer?.packages ?: return emptyList()
    if (jsTypeOf(packages) == "undefined") return emptyList()
    return (asJson(packages) as? JsonArray)?.toList().orEmpty()
}

internal fun exportPackages(packages: List<JsonElement>): List<dynamic> =
    packages.map { asJs(it) }
