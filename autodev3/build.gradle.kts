import com.android.build.gradle.LibraryExtension
import org.jetbrains.kotlin.gradle.dsl.JsModuleKind
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    kotlin("multiplatform") version "2.4.21" apply false
    kotlin("jvm") version "2.4.21" apply false
    id("com.android.library") version "8.13.2" apply false
}

// Clients communicate over the wire. No IDE runtime or SDK belongs on an AutoDev 3 classpath.
val idePackages = listOf(
    "com.intellij", "com.jetbrains.intellij", "org.jetbrains.intellij",
    "org.jetbrains.idea", "org.jetbrains.jewel", "org.jetbrains.platform"
)

subprojects {
    group = "cc.unitmesh.autodev"
    version = "3.0.0-SNAPSHOT"
    configurations.configureEach {
        resolutionStrategy.eachDependency {
            check(idePackages.none { requested.group == it || requested.group.startsWith("$it.") }) {
                "AutoDev 3 must be usable without a JetBrains IDE: $requested"
            }
        }
    }
    if (name == "cli") return@subprojects
    apply(plugin = "org.jetbrains.kotlin.multiplatform")
    apply(plugin = "com.android.library")

    extensions.configure<LibraryExtension> {
        namespace = "cc.unitmesh.autodev." + project.name.replace("-", "")
        compileSdk = 35
        buildToolsVersion = "36.0.0"
        defaultConfig.minSdk = 24
        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
    }
    extensions.configure<KotlinMultiplatformExtension> {
        jvm { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
        androidTarget { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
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
        @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
        wasmJs {
            nodejs()
            browser()
        }
        sourceSets {
            commonMain.dependencies {
                api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
                if (project.name != "schema") api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            }
            commonTest.dependencies {
                implementation(kotlin("test"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
            }
        }
    }
    // KGP stages both modes in the same package. Copy development output before staging production.
    tasks.matching { it.name == "jsProductionLibraryCompileSync" }.configureEach {
        mustRunAfter("jsNodeDevelopmentLibraryDistribution", "jsBrowserDevelopmentLibraryDistribution")
    }
}
