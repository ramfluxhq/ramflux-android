// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountDeleteContractTest {
    @Test
    fun accountListParsesDeleteCapabilityFields() {
        val json = """
            {
              "active_account_id": "acc-1",
              "account_details": [
                {
                  "id": "acc-1",
                  "display_name": "Alice",
                  "state": "unlocked",
                  "local_device_is_primary": true,
                  "can_delete_account": true,
                  "account_delete_mode": "primary_reauth",
                  "account_delete_unavailable_reason": null
                },
                {
                  "id": "acc-2",
                  "display_name": "Bob",
                  "state": "unlocked",
                  "local_device_is_primary": false,
                  "can_delete_account": true,
                  "account_delete_mode": "recovery_phrase_only",
                  "account_delete_unavailable_reason": "secondary_device"
                }
              ]
            }
        """.trimIndent()
        val result = AccountListMetadataReader.read(SecretReply(SecretBytes.take(json.toByteArray())))
        val meta = (result as CoreResult.Success).value
        assertEquals(2, meta.accounts.size)
        val first = meta.accounts[0]
        assertTrue(first.localDeviceIsPrimary)
        assertTrue(first.canDeleteAccount)
        assertEquals("primary_reauth", first.accountDeleteMode)
        assertNull(first.accountDeleteUnavailableReason)

        val second = meta.accounts[1]
        assertFalse(second.localDeviceIsPrimary)
        assertTrue(second.canDeleteAccount)
        assertEquals("recovery_phrase_only", second.accountDeleteMode)
        assertEquals("secondary_device", second.accountDeleteUnavailableReason)
    }

    @Test
    fun accountStatusParsesDeleteCapabilityFields() {
        val json = """
            {
              "local_account_id": "acc-1",
              "local_device_is_primary": false,
              "can_delete_account": true,
              "account_delete_mode": "recovery_phrase_only",
              "account_delete_unavailable_reason": null
            }
        """.trimIndent()
        val cap = (AccountListMetadataReader.deleteCapability(SecretReply(SecretBytes.take(json.toByteArray()))) as CoreResult.Success).value
        assertFalse(cap.localDeviceIsPrimary)
        assertTrue(cap.canDeleteAccount)
        assertEquals("recovery_phrase_only", cap.accountDeleteMode)
        assertNull(cap.accountDeleteUnavailableReason)
    }

    @Test
    fun deviceListParsesIsPrimary() {
        val json = """
            {
              "devices": [
                {"device_id": "d1", "is_local": true, "device_epoch": 1, "label": "Phone", "is_primary": true},
                {"device_id": "d2", "is_local": false, "device_epoch": 2, "label": "Tablet", "is_primary": false}
              ]
            }
        """.trimIndent()
        val rows = (SettingsMetadataReader.devices(SecretReply(SecretBytes.take(json.toByteArray()))) as CoreResult.Success).value
        assertEquals(2, rows.size)
        assertTrue(rows[0].isPrimary)
        assertFalse(rows[1].isPrimary)
    }

    @Test
    fun eventHubPublishesAccountSessionChanged() = runTest {
        val upstream = MutableSharedFlow<CoreUpdate>(extraBufferCapacity = 4)
        val hub = EventHub(
            upstream = { upstream },
            reset = { CoreResult.Success(JsonObject(emptyMap())) },
            scope = backgroundScope,
        )
        val collector = backgroundScope.launch {
            hub.subscribe(SubscriptionFilter("acc-1", buildJsonObject { put("topics", JsonArray(listOf(JsonPrimitive("*")))) })).collect {}
        }
        val frame = """
            {"method":"account.session.changed","account_id":"acc-1","body":{"local_account_id":"acc-1","state":"remote_deleted","reason":"account_deleted","generation":7}}
        """.trimIndent()
        val emitted = backgroundScope.launch {
            val event = hub.sessionChanges.first()
            assertEquals("acc-1", event.accountId)
            assertEquals("remote_deleted", event.state)
            assertEquals("account_deleted", event.reason)
        }
        testScheduler.runCurrent()
        upstream.emit(CoreUpdate.Events(SecretReply(SecretBytes.take(frame.toByteArray())), 1uL))
        emitted.join()
        collector.cancel()
    }
}
