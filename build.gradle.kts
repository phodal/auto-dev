import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.jetbrains.kotlin.gradle.dsl.JsModuleKind
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsRootPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsRootPlugin

plugins {
    alias(libs.plugins.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.android.multiplatform) apply false
}

// Clients communicate over the wire. No IDE runtime or SDK belongs on an AutoDev 4 classpath.
val idePackages = listOf(
    "com.intellij", "com.jetbrains.intellij", "org.jetbrains.intellij",
    "org.jetbrains.idea", "org.jetbrains.jewel", "org.jetbrains.platform"
)

val nodeRelease = providers.fileContents(layout.projectDirectory.file(".node-version")).asText.map { it.trim() }
plugins.withType<NodeJsRootPlugin> {
    rootProject.extensions.configure<NodeJsEnvSpec> { version.set(nodeRelease) }
}
plugins.withType<WasmNodeJsRootPlugin> {
    rootProject.extensions.configure<WasmNodeJsEnvSpec> { version.set(nodeRelease) }
}

val catalog = libs
subprojects {
    group = "cc.unitmesh.autodev"
    version = "4.0.0-SNAPSHOT"
    configurations.configureEach {
        resolutionStrategy.eachDependency {
            check(idePackages.none { requested.group == it || requested.group.startsWith("$it.") }) {
                "AutoDev 4 must be usable without a JetBrains IDE: $requested"
            }
        }
    }
    if (name in listOf("schema", "ai", "agent", "coding-agent", "host")) {
        // Handwritten facades share one linked runtime, including when built through a legacy task.
        tasks.matching {
            it.name == "jsNodeDevelopmentLibraryDistribution" || it.name == "jsBrowserDevelopmentLibraryDistribution"
        }.configureEach {
            dependsOn(":js-sdk:jsNodeDevelopmentLibraryDistribution")
        }
    }
    if (name == "js-sdk") return@subprojects
    if (name == "cli" || name == "storage-sqlite" || name == "storage-postgres" || name == "gateway" || name == "worker" || name == "platform") return@subprojects
    apply(plugin = "org.jetbrains.kotlin.multiplatform")
    apply(plugin = "com.android.kotlin.multiplatform.library")
    extensions.configure<KotlinMultiplatformExtension> {
        jvm { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
        targets.withType<KotlinMultiplatformAndroidLibraryTarget>().configureEach {
            namespace = "cc.unitmesh.autodev." + project.name.replace("-", "")
            compileSdk = 37
            minSdk = 24
            compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
            withHostTest {}
        }
        iosArm64()
        iosSimulatorArm64()
        js {
            outputModuleName = "autodev3-" + project.name
            nodejs()
            browser()
            binaries.library()
            compilerOptions.moduleKind.set(JsModuleKind.MODULE_ES)
            generateTypeScriptDefinitions()
        }
        wasmJs {
            nodejs()
            browser()
        }
        sourceSets {
            commonMain.dependencies {
                api(catalog.serialization.json)
                if (project.name != "schema") api(catalog.coroutines.core)
            }
            commonTest.dependencies {
                implementation(kotlin("test"))
                implementation(catalog.coroutines.test)
            }
        }
    }
    // KGP stages both modes in the same package. Copy development output before staging production.
    tasks.matching { it.name == "jsProductionLibraryCompileSync" }.configureEach {
        mustRunAfter("jsNodeDevelopmentLibraryDistribution", "jsBrowserDevelopmentLibraryDistribution")
    }
}
