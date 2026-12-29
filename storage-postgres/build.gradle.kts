plugins {
    kotlin("jvm")
}

dependencies {
    api(project(":durable"))
    implementation(libs.postgres.jdbc)
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    testImplementation(kotlin("test"))
    testImplementation(libs.coroutines.test)
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// A live database must be exercised on each invocation. Never cache or log the JDBC URL.
tasks.test {
    val live = providers.environmentVariable("AUTODEV_POSTGRES_URL").map { it.isNotBlank() }.orElse(false)
    inputs.property("livePostgres", live)
    outputs.upToDateWhen { !live.get() }
    outputs.doNotCacheIf("Live PostgreSQL is external state") { live.get() }
}
