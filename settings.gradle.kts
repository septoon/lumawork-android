pluginManagement {
    repositories {
        // Official Google Maven endpoint used when dl.google.com does not serve an artifact.
        maven("https://redirector.gvt1.com/edgedl/android/maven2")
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        val releaseCache = settingsDir.resolve(".gradle/lumawork-maven")
        if (providers.gradleProperty("lumaworkUseMavenCache").orNull == "true" && releaseCache.isDirectory) {
            maven(releaseCache) {
                name = "LumaWorkReleaseLintCache"
                content { onlyForConfigurations("androidLintTool") }
            }
            maven(releaseCache) {
                name = "LumaWorkAndroidDependencyCache"
                content {
                    includeGroupByRegex("""androidx\..*""")
                    includeModule("org.jetbrains.kotlin", "compose-group-mapping")
                    includeModule("org.jetbrains.kotlin", "kotlin-stdlib")
                    includeModule("org.jetbrains", "annotations")
                    includeGroup("org.ow2")
                    includeGroup("org.ow2.asm")
                }
            }
        }
        maven("https://redirector.gvt1.com/edgedl/android/maven2")
        google()
        mavenCentral()
    }
}

rootProject.name = "LumaWork-android"
include(":app")

