// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class DeviceLockReceiverTest {
    @Test fun theScreenGoingOffReportsTheDeviceLockAndNothingElseDoes() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        var locked = 0
        val receiver = DeviceLockReceiver.register(context) { locked++ }
        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, locked)
        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, locked)
        context.unregisterReceiver(receiver)
    }
}
