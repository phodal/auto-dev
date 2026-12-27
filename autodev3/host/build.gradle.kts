plugins { kotlin("multiplatform") }

kotlin.sourceSets.commonMain.get().dependencies {
    api(project(":coding-agent"))
    api(project(":codemode"))
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(":codemode:installCodemodeSidecar")
    systemProperty(
        "autodev3.codemode.home",
        project(":codemode").layout.projectDirectory.dir("sidecar").asFile.absolutePath
    )
}

// Retain the original installation command while the executable lives in its own JVM module.
tasks.register<Sync>("installCli") {
    group = "application"
    dependsOn(":cli:installDist")
    from(project(":cli").layout.buildDirectory.dir("install/autodev3"))
    into(layout.buildDirectory.dir("install/autodev3"))
}
