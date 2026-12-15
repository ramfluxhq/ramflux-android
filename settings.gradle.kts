// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
    }
}
rootProject.name = "ramflux-android"
include(":feature:permissions:api", ":feature:permissions:impl", ":feature:permissions:test")
include(":core:sdk", ":core:data")
include(":fixtures:packaging")

include(":app", ":core:designsystem", ":core:navigation")
include(":feature:app-shell:api", ":feature:app-shell:impl", ":feature:app-shell:test")

include(":feature:onboarding:api", ":feature:onboarding:impl", ":feature:onboarding:test")

include(":feature:conversations:api", ":feature:conversations:impl", ":feature:conversations:test")

include(":feature:chat:api", ":feature:chat:impl", ":feature:chat:test")

include(":feature:settings:api", ":feature:settings:impl", ":feature:settings:test")
include(":feature:contacts:api", ":feature:contacts:impl", ":feature:contacts:test")

include(":feature:mlsgroups:api", ":feature:mlsgroups:impl")

include(":feature:calls:api", ":feature:calls:impl", ":feature:calls:test")

include(":feature:agents:api", ":feature:agents:impl", ":feature:agents:test")

include(":feature:cards:api", ":feature:cards:impl", ":feature:cards:test", ":feature:cards:renderer")

include(":core:media")

include(":push:api", ":push:impl", ":push:international:compat", ":push:international:fcm")
