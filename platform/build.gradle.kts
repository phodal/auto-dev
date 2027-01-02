plugins {
    application
    kotlin("jvm")
    kotlin("plugin.serialization")
}

dependencies {
    api(project(":gateway"))
    implementation(project(":host"))
    implementation(project(":durable"))
    implementation(project(":storage-sqlite"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content)
    implementation(libs.ktor.serialization.json)
    implementation(libs.ktor.server.sse)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content)
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    implementation(libs.sqlite.jdbc)
    implementation("org.yaml:snakeyaml:2.3")
    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.coroutines.test)
    testRuntimeOnly(libs.slf4j.nop)
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

application {
    applicationName = "autodev4-platform"
    mainClass.set("cc.unitmesh.autodev.platform.PlatformMainKt")
}
