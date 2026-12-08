// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

plugins { id("ramflux.android.testing") }
dependencies {
    testImplementation(project(":feature:app-shell:impl"))
    testImplementation(project(":core:designsystem"))
    testImplementation(project(":core:navigation"))
}
