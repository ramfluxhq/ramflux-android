// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

plugins { id("ramflux.android.feature") }
dependencies {
    api(project(":feature:settings:api"))
    implementation(project(":core:data"))
    implementation(project(":core:designsystem"))
    implementation(libs.collections.immutable)
    implementation(libs.zxing.core)
}
