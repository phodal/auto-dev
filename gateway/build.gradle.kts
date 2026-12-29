plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

dependencies {
    api(project(":durable"))
    implementation(project(":host"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content)
    implementation(libs.ktor.serialization.json)
    implementation(libs.ktor.server.sse)
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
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

// The example uses the gateway's JVM test classpath. It is not shipped with the server.
kotlin.sourceSets.named("test") {
    kotlin.srcDir(rootProject.file("examples/recoverable-checks/src"))
}

tasks.register<JavaExec>("recoverableChecks") {
    group = "verification"
    description = "Run the recoverable coding example against real Git, SQLite, Node and the local gateway"
    dependsOn(tasks.testClasses, ":cli:installDist")
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("cc.unitmesh.autodev.example.RecoverableChecksKt")
    workingDir = rootProject.projectDir
}
