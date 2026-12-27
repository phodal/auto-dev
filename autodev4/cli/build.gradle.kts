plugins {
    kotlin("jvm")
    application
}

dependencies {
    implementation(project(":host"))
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

application {
    applicationName = "autodev3"
    mainClass.set("cc.unitmesh.autodev.cli.CliKt")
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
