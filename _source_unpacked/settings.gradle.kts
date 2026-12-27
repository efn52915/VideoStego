pluginManagement {
    repositories {
        maven { url = uri("/data/local/tmp/aether-scratch/.gradle/caches/modules-2/files-2.1/com.android.tools.build/gradle/9.3.1") }
        // Mirrors first: some Android-hosted JVMs cannot complete Google's TLS handshake.
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://repo.huaweicloud.com/repository/maven") }
        google()
        maven { url = uri("https://maven.aliyun.com/repository/central") }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Try AndroidX artifacts through mirrors before Google's canonical endpoint.
        maven {
            url = uri("https://maven.aliyun.com/repository/google")
            content {
                includeGroupByRegex("androidx\\..*")
                includeGroupByRegex("com\\.android\\..*")
                includeGroupByRegex("com\\.google\\.android\\..*")
            }
        }
        maven { url = uri("https://repo.huaweicloud.com/repository/maven") }
        google()

        // Maven Central artifacts: mirror first, canonical fallback second.
        maven { url = uri("https://maven.aliyun.com/repository/central") }
        mavenCentral()
    }
}

rootProject.name = "隐匿文件管家"
include(":app")
