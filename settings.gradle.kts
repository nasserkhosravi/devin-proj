pluginManagement {
    includeBuild("buildConfigs")
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven {
            name = "Central Portal Snapshots"
            url = java.net.URI("https://central.sonatype.com/repository/maven-snapshots/")
            content {
                includeModule("io.github.nasserkhosravi.devin", "write")
            }
        }
        maven { url = java.net.URI("https://jitpack.io") }
    }
}

rootProject.name = "DevinProj"
include(":sample-app")
include(":present-app")
include(":devin-write")
include(":devin-write-no-op")
//include(":devin-api")
include(":devin-write-okhttp")
include(":devin-write-okhttp-no-op")
include(":devin-shake")
include(":lib-calendar")
include(":lib-har")