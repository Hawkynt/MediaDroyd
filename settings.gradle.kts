pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "MediaDroyd"

include(":app")
include(":native")
include(":core:imaging")
include(":core:nfo")
include(":core:library")
include(":core:player")
include(":core:sources")
include(":core:state")
include(":core:cast")
include(":engine:api")
include(":engine:cast")
include(":engine:android")
include(":ui")
include(":stage")
include(":engine:desktop")
include(":desktop")
