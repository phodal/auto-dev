rootProject.name = "mpp-idea"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }

    plugins {
        kotlin("jvm") version "2.4.21"
        kotlin("plugin.compose") version "2.4.21"
        id("org.jetbrains.intellij.platform") version "2.16.0"
    }
}

// Keep dependency versions in the same catalog as the main build.
dependencyResolutionManagement {
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

// Include all IDEA plugin modules
include("mpp-idea-core")

// Language support modules (parent dir doesn't need to be included separately)
include(
    "mpp-idea-lang:pycharm",
    "mpp-idea-lang:java",
    "mpp-idea-lang:kotlin",
    "mpp-idea-lang:javascript",
    "mpp-idea-lang:goland",
    "mpp-idea-lang:rust",
)

// Extension modules (parent dir doesn't need to be included separately)
include(
    "mpp-idea-exts:ext-terminal",
    "mpp-idea-exts:ext-git",
    "mpp-idea-exts:ext-database",
    "mpp-idea-exts:devins-lang",
    "mpp-idea-exts:nanodsl-lang"
)

// Include mpp-core from parent project for configuration management
// For KMP projects, we substitute the Maven coordinates with local project dependencies
// Note: The group IDs must match what's defined in the respective build.gradle.kts files:
// - mpp-core: group = "cc.unitmesh"
// - mpp-codegraph: uses root project name
// - mpp-viewer: group = "cc.unitmesh.viewer"
// - xiuper-ui: group = "cc.unitmesh"
includeBuild("..") {
    dependencySubstitution {
        // Substitute Maven coordinates with project dependencies
        substitute(module("cc.unitmesh:mpp-core")).using(project(":mpp-core")).because("Using local project")
        substitute(module("Xiiu:mpp-codegraph")).using(project(":mpp-codegraph")).because("Using local project")
        substitute(module("cc.unitmesh.viewer:mpp-viewer")).using(project(":mpp-viewer")).because("Using local project")
        // xiuper-ui for NanoDSL parsing and IR generation
        substitute(module("cc.unitmesh:xiuper-ui")).using(project(":xiuper-ui")).because("Using local project for NanoDSL parsing")
    }
}
