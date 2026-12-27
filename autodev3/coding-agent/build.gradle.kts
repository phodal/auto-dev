plugins { kotlin("multiplatform") }

kotlin.sourceSets.commonMain.get().dependencies {
    api(project(":agent"))
}
