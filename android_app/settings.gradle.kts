pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("androidx.*")
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("androidx.*")
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
            }
        }
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "ADAS"
include(":app")

// ADAS-Guard (optional): the RA6E2 trust monitor's Android modules, built from a
// local checkout of the ADAS-Guard repo. Point adasguard.dir in local.properties
// at its android/ folder, e.g.
//   adasguard.dir=/path/to/ADAS-Guard/android
// Without it the app builds as before, with no guard (app/src/noguard).
val adasGuardDir: File? = run {
    val props = java.util.Properties()
    val local = file("local.properties")
    if (local.exists()) local.inputStream().use(props::load)
    (props.getProperty("adasguard.dir") ?: providers.gradleProperty("adasguard.dir").orNull)
        ?.let(::file)
        ?.takeIf { it.resolve("guard/build.gradle.kts").exists() }
}
if (adasGuardDir != null) {
    include(":guard", ":guard-protocol")
    project(":guard").projectDir = adasGuardDir.resolve("guard")
    project(":guard-protocol").projectDir = adasGuardDir.resolve("guard-protocol")
    // Build outputs under this project's build/, not in the ADAS-Guard checkout,
    // so the two builds never share (and lock) each other's caches.
    gradle.lifecycle.beforeProject {
        if (path == ":guard" || path == ":guard-protocol") {
            layout.buildDirectory.set(rootDir.resolve("build/adas-guard/$name"))
        }
    }
}
