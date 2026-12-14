// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.push.international.fcm

import com.google.firebase.messaging.RemoteMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.push.api.PushToken
import org.ramflux.push.api.WakeClass
import org.ramflux.push.api.WakeSignal
import org.ramflux.push.api.WakeSink

class RamfluxMessagingServiceTest {
    @Test fun parserDecodesAllZeroContentWakeClasses() {
        val msg = FcmWakeParser.parse(
            mapOf("rf" to """{"v":1,"c":"m","t":"route-tag-1","w":"wake-1"}"""),
            highPriority = true,
            downgraded = false
        )
        assertNotNull(msg)
        assertEquals(WakeClass.MESSAGE, msg!!.wakeClass)
        assertEquals("route-tag-1", msg.routeTag)
        assertEquals("wake-1", msg.wakeId)
        assertTrue(msg.highPriority)
        assertFalse(msg.downgraded)

        val call = FcmWakeParser.parse(
            mapOf("rf" to """{"v":1,"c":"call","t":"route-tag-2","w":"wake-2"}"""),
            highPriority = false,
            downgraded = true
        )
        assertEquals(WakeClass.CALL, call!!.wakeClass)
        assertFalse(call.highPriority)
        assertTrue(call.downgraded)

        val clear = FcmWakeParser.parse(
            mapOf("rf" to """{"v":1,"c":"x","t":"route-tag-3","w":"wake-3"}"""),
            highPriority = false,
            downgraded = false
        )
        assertEquals(WakeClass.CLEAR, clear!!.wakeClass)

        val test = FcmWakeParser.parse(
            mapOf("rf" to """{"v":1,"c":"t","t":"route-tag-4","w":"wake-4"}"""),
            highPriority = true,
            downgraded = false
        )
        assertEquals(WakeClass.TEST, test!!.wakeClass)

        val unknown = FcmWakeParser.parse(
            mapOf("rf" to """{"v":1,"c":"other","t":"route-tag-5","w":"wake-5"}"""),
            highPriority = false,
            downgraded = false
        )
        assertEquals(WakeClass.UNKNOWN, unknown!!.wakeClass)
    }

    @Test fun parserRejectsInvalidVersionMissingTagAndMalformedJson() {
        assertNull(FcmWakeParser.parse(emptyMap(), highPriority = false, downgraded = false))
        assertNull(FcmWakeParser.parse(mapOf("rf" to """{"v":2,"c":"m","t":"tag","w":"w"}"""), false, false))
        assertNull(FcmWakeParser.parse(mapOf("rf" to """{"v":1,"c":"m","t":"","w":"w"}"""), false, false))
        assertNull(FcmWakeParser.parse(mapOf("rf" to """{"v":1,"c":"m"}"""), false, false))
        assertNull(FcmWakeParser.parse(mapOf("rf" to """not-json"""), false, false))
    }

    @Test fun messagingServiceDelegatesOnNewTokenAndMessageDataToWakeSink() {
        val signals = mutableListOf<Pair<WakeSignal, Long>>()
        val tokens = mutableListOf<PushToken>()
        val sink = object : WakeSink {
            override fun onWake(signal: WakeSignal, deadlineMs: Long) {
                signals += signal to deadlineMs
            }

            override fun onNewToken(token: PushToken) {
                tokens += token
            }
        }
        val service = RamfluxMessagingService().apply {
            wakeSinkResolver = { sink }
            clock = { 10_000L }
        }
        service.onNewToken("fcm-rotated-token")
        assertEquals(1, tokens.size)
        assertEquals("fcm-rotated-token", tokens.single().value)
        assertEquals("PushToken(<redacted>)", tokens.single().toString())

        service.handleMessageData(
            data = mapOf("rf" to """{"v":1,"c":"call","t":"rt-abc","w":"wk-9"}"""),
            originalPriority = RemoteMessage.PRIORITY_HIGH,
            priority = RemoteMessage.PRIORITY_NORMAL
        )
        assertEquals(1, signals.size)
        val (sig, deadline) = signals.single()
        assertEquals(WakeClass.CALL, sig.wakeClass)
        assertEquals("rt-abc", sig.routeTag)
        assertEquals("wk-9", sig.wakeId)
        assertFalse(sig.highPriority)
        assertTrue(sig.downgraded)
        assertEquals(24_000L, deadline)
    }
}
