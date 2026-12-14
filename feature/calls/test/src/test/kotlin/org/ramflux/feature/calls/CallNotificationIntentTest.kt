// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallNotificationIntentTest {
    @Test fun incomingNotificationTargetsIncomingCallActivityAndStaysSilentToPreventDoubleRingtone() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val notification = CallForegroundService.buildNotification(
            context = context,
            accountId = "acct-1",
            callId = "call-1",
            incoming = true,
            videoOffered = true,
            routeTag = "tag-1"
        )
        assertNotNull("incoming notification must carry a fullScreenIntent", notification.fullScreenIntent)
        val fullScreenIntent = Shadows.shadowOf(notification.fullScreenIntent).savedIntent
        assertEquals(IncomingCallActivity::class.java.name, fullScreenIntent.component?.className)
        assertEquals("acct-1", fullScreenIntent.getStringExtra(CallForegroundService.EXTRA_ACCOUNT))
        assertEquals("call-1", fullScreenIntent.getStringExtra(CallForegroundService.EXTRA_CALL_ID))
        assertTrue(fullScreenIntent.getBooleanExtra(CallForegroundService.EXTRA_VIDEO_OFFERED, false))
        assertEquals("FLAG_INSISTENT must not be set on silent notification", 0, notification.flags and Notification.FLAG_INSISTENT)
    }
}
