plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
}

kotlin.sourceSets.commonMain.get().dependencies {
    api(project(":coding-agent"))
    api(project(":durable"))
    api(project(":codemode"))
    api(project(":context-engine"))
}
kotlin.sourceSets.jvmMain.get().dependencies {
    api(project(":storage-sqlite"))
}

// Retain the original installation command while the executable lives in its own JVM module.
tasks.register<Sync>("installCli") {
    group = "application"
    dependsOn(":cli:installDist")
    from(project(":cli").layout.buildDirectory.dir("install/autodev3"))
    into(layout.buildDirectory.dir("install/autodev3"))
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(":codemode:installCodemodeSidecar")
    systemProperty(
        "autodev3.codemode.home",
        project(":codemode").layout.projectDirectory.dir("sidecar").asFile.absolutePath
    )
}
