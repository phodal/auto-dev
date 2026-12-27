plugins { kotlin("multiplatform") }

kotlin.sourceSets.commonMain.get().dependencies {
    api(project(":ai"))
    api(project(":schema"))
}
