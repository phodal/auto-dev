import org.gradle.jvm.application.tasks.CreateStartScripts

plugins { kotlin("multiplatform") }

kotlin.sourceSets.commonMain.get().dependencies {
    api(project(":coding-agent"))
}

val mainJvm = kotlin.targets.getByName("jvm").compilations.getByName("main")
val cliMainClass = "cc.unitmesh.autodev.host.jvm.CliKt"
tasks.register<JavaExec>("run") {
    group = "application"
    description = "Run the local AutoDev 3 coding agent"
    mainClass.set(cliMainClass)
    classpath(mainJvm.output.allOutputs, mainJvm.runtimeDependencyFiles)
    workingDir = gradle.startParameter.currentDir
    standardInput = System.`in`
}

val cliClasspath = files(tasks.named("jvmJar"), mainJvm.runtimeDependencyFiles)
val cliScripts = tasks.register<CreateStartScripts>("cliScripts") {
    mainClass.set(cliMainClass)
    applicationName = "autodev3"
    classpath = cliClasspath
    outputDir = layout.buildDirectory.dir("cli-scripts").get().asFile
}
tasks.register<Sync>("installCli") {
    group = "application"
    description = "Assemble a standalone JVM CLI under build/install/autodev3"
    into(layout.buildDirectory.dir("install/autodev3"))
    from(rootProject.file("NOTICE.md"))
    from(cliClasspath) { into("lib") }
    from(cliScripts) {
        into("bin")
        filePermissions { unix("rwxr-xr-x") }
    }
}
