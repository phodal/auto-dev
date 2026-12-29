import org.jetbrains.kotlin.gradle.dsl.JsModuleKind

plugins { kotlin("multiplatform") }

// This is a JavaScript distribution root. Platform implementations remain in the KMP libraries.
kotlin {
    js {
        outputModuleName = "autodev3-js-sdk"
        nodejs()
        browser()
        binaries.library()
        compilerOptions.moduleKind.set(JsModuleKind.MODULE_ES)
        generateTypeScriptDefinitions()
    }
    sourceSets.commonMain.dependencies {
        api(project(":host"))
    }
}

tasks.matching { it.name == "jsProductionLibraryCompileSync" }.configureEach {
    mustRunAfter("jsNodeDevelopmentLibraryDistribution", "jsBrowserDevelopmentLibraryDistribution")
}

val facadeModules = listOf("schema", "ai", "agent", "coding-agent", "host")
val distributionTasks = listOf("development", "production").map { mode ->
    val variant = mode.replaceFirstChar { it.uppercase() }
    tasks.register<Sync>("assemble${variant}Sdk") {
        group = "distribution"
        description = "Assembles a self-contained $mode JavaScript SDK with one Kotlin runtime."
        dependsOn("jsNode${variant}LibraryDistribution", "jsBrowser${variant}LibraryDistribution")
        into(layout.buildDirectory.dir("distributions/$mode"))
        for (module in facadeModules) {
            from(rootProject.layout.projectDirectory.dir("$module/js")) {
                include("**/*.mjs", "**/*.cjs", "**/*.d.mts", "**/*.d.ts")
                into("$module/js")
            }
        }
        from(layout.projectDirectory.dir("runtime")) {
            include("*.mjs", "*.d.mts")
            into("js-sdk/runtime")
            filter { it.replace("../build/dist/js/developmentLibrary/", "../../runtime/") }
        }
        from(layout.buildDirectory.dir("dist/js/${mode}Library")) {
            include("*.mjs", "*.mjs.map", "*.d.mts")
            into("runtime")
        }
        from(layout.projectDirectory.file("package.json"))
        from(rootProject.layout.projectDirectory.file("LICENSE"))
        from(rootProject.layout.projectDirectory.file("NOTICE.md"))
    }
}

tasks.register("assembleSdk") {
    group = "distribution"
    description = "Assembles development and production JavaScript SDK distributions."
    dependsOn(distributionTasks)
}

tasks.named("assemble") { dependsOn(distributionTasks) }
