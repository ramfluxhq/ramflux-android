// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import android.Manifest
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = RamfluxApplication::class, sdk = [28, 35])
class PermissionsManifestTest {
    @Test fun packagedManifestRequestsOnlyTheApprovedPermissions() {
        val app = ApplicationProvider.getApplicationContext<RamfluxApplication>()
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        val privateReceiver = "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        assertEquals(
            setOf(
                Manifest.permission.INTERNET,
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.USE_FULL_SCREEN_INTENT,
                Manifest.permission.ACCESS_NETWORK_STATE,
                Manifest.permission.USE_BIOMETRIC,
                // Brought by the allowlisted media transfer service (scripts/os-service-allowlist.json).
                Manifest.permission.FOREGROUND_SERVICE,
                FOREGROUND_SERVICE_DATA_SYNC,
                // Brought by the allowlisted foreground call service (scripts/os-service-allowlist.json).
                FOREGROUND_SERVICE_PHONE_CALL,
                FOREGROUND_SERVICE_MICROPHONE,
                FOREGROUND_SERVICE_CAMERA,
                Manifest.permission.MANAGE_OWN_CALLS,
                // Brought by the allowlisted messaging service of the Firebase module.
                "com.google.android.c2dm.permission.RECEIVE",
                Manifest.permission.WAKE_LOCK
            ),
            requireNotNull(info.requestedPermissions).toSet() - privateReceiver
        )
    }

    @Test fun theAppsOwnServicesAreDeclaredAndNotExported() {
        val app = ApplicationProvider.getApplicationContext<RamfluxApplication>()
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SERVICES)
        // Libraries add services of their own (Firebase); the app's own are the allowlisted ones.
        val services = requireNotNull(info.services).filter { it.name.startsWith("org.ramflux.") }.associateBy { it.name }
        assertEquals(
            setOf(
                "org.ramflux.feature.chat.MediaTransferService",
                "org.ramflux.push.international.fcm.RamfluxMessagingService",
                "org.ramflux.feature.calls.CallForegroundService",
                "org.ramflux.feature.calls.RamfluxConnectionService"
            ),
            services.keys
        )
        assertEquals(false, services.getValue("org.ramflux.feature.chat.MediaTransferService").exported)
        assertEquals(false, services.getValue("org.ramflux.push.international.fcm.RamfluxMessagingService").exported)
        assertEquals(false, services.getValue("org.ramflux.feature.calls.CallForegroundService").exported)
        val telecom = services.getValue("org.ramflux.feature.calls.RamfluxConnectionService")
        assertEquals(true, telecom.exported)
        assertEquals(Manifest.permission.BIND_TELECOM_CONNECTION_SERVICE, telecom.permission)
    }

    private companion object {
        /** API 34 foreground-service permissions; the manifest names them on every level. */
        const val FOREGROUND_SERVICE_DATA_SYNC = "android.permission.FOREGROUND_SERVICE_DATA_SYNC"
        const val FOREGROUND_SERVICE_PHONE_CALL = "android.permission.FOREGROUND_SERVICE_PHONE_CALL"
        const val FOREGROUND_SERVICE_MICROPHONE = "android.permission.FOREGROUND_SERVICE_MICROPHONE"
        const val FOREGROUND_SERVICE_CAMERA = "android.permission.FOREGROUND_SERVICE_CAMERA"
    }
}
