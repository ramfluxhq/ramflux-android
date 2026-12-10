// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

plugins {
    id("ramflux.android.designsystem")
    id("ramflux.android.testing")
}

dependencies {
    api(libs.collections.immutable)
    // The erasable QR encoder (InvitationQr) builds the symbol from a char array that is wiped after use.
    implementation(libs.zxing.core)
    implementation(libs.compose.icons)
}
