// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

import com.android.build.gradle.LibraryExtension

plugins { id("ramflux.android.feature") }
extensions.configure<LibraryExtension> {
    testOptions.unitTests.isIncludeAndroidResources = true
}
offlineRobolectric()
dependencies {
    api(project(":feature:mlsgroups:api"))
    implementation(project(":core:data"))
    implementation(project(":core:designsystem"))
    implementation(libs.collections.immutable)
    testImplementation(libs.compose.test)
    testImplementation(libs.compose.test.manifest)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
