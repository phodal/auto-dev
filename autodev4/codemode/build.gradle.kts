plugins { kotlin("multiplatform") }

kotlin.sourceSets.commonMain.get().dependencies {
    api(project(":coding-agent"))
}

val sidecarDir = layout.projectDirectory.dir("sidecar")
val npm = if (System.getProperty("os.name").startsWith("Windows")) "npm.cmd" else "npm"

val installCodemodeSidecar = tasks.register<Exec>("installCodemodeSidecar") {
    group = "codemode"
    description = "Install the QuickJS WASM sidecar used by the JVM Code Mode engine."
    workingDir = sidecarDir.asFile
    commandLine(npm, "install", "--omit=dev", "--no-fund", "--no-audit")
    inputs.file(sidecarDir.file("package.json"))
    inputs.file(sidecarDir.file("package-lock.json"))
    outputs.dir(sidecarDir.dir("node_modules/quickjs-wasi"))
}

tasks.matching { it.name == "jvmTest" || it.name == "compileTestKotlinJvm" }.configureEach {
    dependsOn(installCodemodeSidecar)
}

tasks.withType<Test>().configureEach {
    systemProperty("autodev3.codemode.home", sidecarDir.asFile.absolutePath)
    environment("AUTODEV3_CODEMODE_HOME", sidecarDir.asFile.absolutePath)
}
