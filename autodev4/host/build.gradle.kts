plugins { kotlin("multiplatform") }

kotlin.sourceSets.commonMain.get().dependencies {
    api(project(":coding-agent"))
    api(project(":durable"))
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
