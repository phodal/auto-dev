pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "autodev3"
include("schema", "ai", "agent", "coding-agent", "codemode", "durable", "storage-sqlite", "storage-postgres", "host", "gateway", "worker", "cli")
