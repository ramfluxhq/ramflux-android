// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

plugins { id("ramflux.android.library"); alias(libs.plugins.kotlin.serialization) }
dependencies {
    api(project(":core:navigation"))
    api(project(":core:data"))
}
