plugins {
    kotlin("jvm")
    application
}

dependencies {
    implementation(project(":host"))
    implementation("com.agentclientprotocol:acp:0.37.0")
    implementation("com.agentclientprotocol:acp-model:0.37.0")
    // ACP's logging facade requires an SLF4J binding. Keep protocol stdout free of SDK diagnostics.
    runtimeOnly("org.slf4j:slf4j-nop:2.0.17")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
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
distributions.main { contents { from(rootProject.file("NOTICE.md")) } }
tasks.named<JavaExec>("run") { standardInput = System.`in` }
