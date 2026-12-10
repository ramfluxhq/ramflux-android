// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.data.AccountScopedStores
import org.ramflux.data.ChatOutboxRepository
import org.ramflux.data.MediaRepository
import org.ramflux.data.MediaTransfers
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ChatAccountStoresTest {
    @Test
    fun drafts_and_media_are_erased_before_an_account_leaves() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val drafts = FakeChatDrafts().apply {
            stored["a/c1"] = "draft"
            stored["b/c2"] = "kept"
        }
        val order = mutableListOf<String>()
        val media = object : MediaRepository by FakeChatMedia() {
            override suspend fun purgeAccount(account: String, prepares: Map<String, Long>) {
                order += "media:$account"
            }
        }
        val outbox = object : ChatOutboxRepository by FakeChatOutbox() {
            override suspend fun clearAccount(account: String) {
                order += "outbox:$account"
            }
        }
        val transfers = MediaTransfers(media, FakeChatSession(), backgroundScope, outbox)
        val handover = File(context.cacheDir, "media-handover/report.pdf").apply {
            parentFile?.mkdirs()
            writeText("decrypted copy")
        }
        val capture = File(context.cacheDir, "media-capture/capture.jpg").apply {
            parentFile?.mkdirs()
            writeText("camera copy")
        }
        val stores = AccountScopedStores()
        stores.register(ChatDataModule.draftStore(drafts))
        stores.register(ChatDataModule.mediaStore(context, transfers, outbox))

        assertTrue(stores.purgeBeforeClose("a"))

        assertEquals(setOf("b/c2"), drafts.stored.keys)
        // The media purge reads the outbox (the queued sends' prepares) before the outbox is erased.
        assertEquals(listOf("media:a", "outbox:a"), order)
        // The transient hand-over and camera copies go too: nothing decrypted stays behind for the account.
        assertFalse(handover.exists())
        assertFalse(capture.exists())
    }
}
