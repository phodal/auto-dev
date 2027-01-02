plugins {
    application
    kotlin("jvm")
    kotlin("plugin.serialization")
}

dependencies {
    api(project(":host"))
    implementation(project(":storage-sqlite"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content)
    implementation(libs.ktor.serialization.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content)
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    testImplementation(project(":storage-sqlite"))
    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.coroutines.test)
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

application {
    applicationName = "autodev4-worker"
    mainClass.set("cc.unitmesh.autodev.worker.WorkerMainKt")
}

tasks.register<JavaExec>("runDaemon") {
    group = "application"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("cc.unitmesh.autodev.worker.DaemonMainKt")
}
