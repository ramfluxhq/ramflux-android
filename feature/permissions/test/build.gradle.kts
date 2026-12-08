// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

plugins { id("ramflux.android.testing") }
dependencies {
    testImplementation(project(":feature:permissions:impl"))
    testImplementation(project(":core:data"))
    testImplementation(project(":core:designsystem"))
    testImplementation(libs.collections.immutable)
}
