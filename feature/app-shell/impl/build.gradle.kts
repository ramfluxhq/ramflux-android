// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

plugins { id("ramflux.android.feature") }
dependencies {
    api(project(":feature:app-shell:api"))
    implementation(project(":core:data"))
    implementation(project(":core:designsystem"))
    implementation(libs.lifecycle.navigation)
}
