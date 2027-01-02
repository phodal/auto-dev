plugins {
    kotlin("jvm")
    application
}

dependencies {
    implementation(project(":host"))
    implementation(project(":gateway"))
    implementation(libs.acp.sdk)
    implementation(libs.acp.model)
    // ACP's logging facade requires an SLF4J binding. Keep protocol stdout free of SDK diagnostics.
    runtimeOnly(libs.slf4j.nop)
    testImplementation(kotlin("test"))
    testImplementation(libs.coroutines.test)
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.processResources {
    val release = project.version.toString()
    inputs.property("version", release)
    filteringCharset = "UTF-8"
    filesMatching("autodev3-cli.properties") {
        filter { line: String -> line.replace("@AUTODEV_VERSION@", release) }
    }
}

application {
    applicationName = "autodev3"
    mainClass.set("cc.unitmesh.autodev.cli.CliKt")
}
// JDK 17 decodes argv before main(). Minimal Linux environments may omit all locale settings.
tasks.named<org.gradle.jvm.application.tasks.CreateStartScripts>("startScripts") {
    doLast {
        val script = unixScript.readText()
        val shebang = script.substringBefore('\n')
        val fallback = """
            if [ -z "${'$'}LC_ALL${'$'}LC_CTYPE${'$'}LANG" ] && [ "${'$'}(uname -s)" = Linux ]; then
                export LC_CTYPE=C.UTF-8
            fi
        """.trimIndent()
        unixScript.writeText("$shebang\n$fallback\n" + script.substringAfter('\n'))
    }
}

distributions.main {
    contents {
        from(rootProject.file("NOTICE.md"))
        from(project(":codemode").layout.projectDirectory.dir("sidecar")) {
            into("codemode")
        }
    }
}
tasks.named<JavaExec>("run") {
    standardInput = System.`in`
    dependsOn(":codemode:installCodemodeSidecar")
    environment("AUTODEV3_CODEMODE_HOME", project(":codemode").layout.projectDirectory.dir("sidecar").asFile.absolutePath)
}
listOf("installDist", "distZip", "distTar").forEach { taskName ->
    tasks.named(taskName) { dependsOn(":codemode:installCodemodeSidecar") }
}
