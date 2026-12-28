pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") } // kept for potential future dependencies
        // Xposed Bridge API（de.robv.android.xposed:api:82）只在官方仓库发布，
        // Maven Central / jitpack 均无该坐标。仅 compileOnly，不进 APK。
        maven { url = uri("https://api.xposed.info/") }
    }
}

rootProject.name = "mcp"
include(":app")
include(":core")
include(":data")
include(":llm")
include(":tool-compiler")
include(":mcp-bridge")
include(":litert")
include(":mnn")
include(":embed")
