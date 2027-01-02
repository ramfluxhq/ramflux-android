// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.NativeCore
import org.ramflux.sdk.NativeReply

@OptIn(ExperimentalCoroutinesApi::class)
class AvatarRepositoryTest {
    private class AvatarOracle(val abi: FakeAbi = FakeAbi()) : NativeCore by abi {
        val samplePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val sampleB64 = AvatarImageCodec.encodeCanonicalBase64(samplePng)

        override fun submit(core: Long, request: ByteArray, ownership: LongArray): NativeReply {
            val frame = Json.parseToJsonElement(request.decodeToString()).jsonObject
            val method = frame.getValue("method").jsonPrimitive.content
            abi.completionBody = when (method) {
                "profile.avatar.get" -> Json.parseToJsonElement(
                    """{"avatar":{"revision":{"writer_epoch":"1","seq":"2"},"has_avatar":true,"availability":"ready","mime":"image/png","byte_len":8,"width":64,"height":64},"publication":"published","bytes_base64":"$sampleB64"}"""
                ).jsonObject
                "profile.avatar.set" -> Json.parseToJsonElement(
                    """{"avatar":{"revision":{"writer_epoch":"1","seq":"3"},"has_avatar":true,"availability":"ready","mime":"image/png","byte_len":8,"width":64,"height":64},"publication":"pending"}"""
                ).jsonObject
                "profile.avatar.remove" -> Json.parseToJsonElement(
                    """{"avatar":{"revision":{"writer_epoch":"1","seq":"4"},"has_avatar":false,"availability":"none","mime":null,"byte_len":0,"width":0,"height":0},"publication":"pending"}"""
                ).jsonObject
                "contact.avatar.get" -> Json.parseToJsonElement(
                    """{"avatar":{"revision":{"writer_epoch":"2","seq":"5"},"has_avatar":true,"availability":"ready","mime":"image/png","byte_len":8,"width":64,"height":64},"bytes_base64":"$sampleB64"}"""
                ).jsonObject
                else -> Json.parseToJsonElement("{}").jsonObject
            }
            return abi.submit(core, request, ownership)
        }
    }

    @Test fun strictShapesCachingAndAccountPurgeWorkEndToEnd() = runTest(timeout = 5.seconds) {
        val oracle = AvatarOracle()
        val cacheDir = Files.createTempDirectory("rf-avatar-test").toFile()
        val client = (CoreClient.open(oracle, "/test/avatar", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            val repo = DefaultAvatarRepository(SdkRepositoryTransport { client }, cacheDir)

            // 1. Initial set with null expectedRevision sends {"writer_epoch":"0","seq":"0"} + canonical standard base64.
            val setRes = (repo.setOwn("acct-1", oracle.samplePng, expectedRevision = null, operationId = "op-set-1") as ClientResult.Ready).value
            assertEquals(3uL, setRes.revision.seq)
            assertNotNull(setRes.localPath)
            assertTrue(File(setRes.localPath!!).isFile)
            val setFrame = oracle.abi.submitted.last()
            assertEquals("op-set-1", setFrame["operation_id"]!!.jsonPrimitive.content)
            val setBody = setFrame["body"]!!.jsonObject
            assertEquals(setOf("bytes_base64", "expected_revision"), setBody.keys)
            assertEquals(oracle.sampleB64, setBody["bytes_base64"]!!.jsonPrimitive.content)
            val revObj = setBody["expected_revision"]!!.jsonObject
            assertEquals("0", revObj["writer_epoch"]!!.jsonPrimitive.content)
            assertEquals("0", revObj["seq"]!!.jsonPrimitive.content)

            // 2. Remove sends strict expected_revision and evicts cached file.
            val oldPath = setRes.localPath
            val rmRes = (repo.removeOwn("acct-1", setRes.revision, operationId = "op-rm-1") as ClientResult.Ready).value
            assertFalse(rmRes.hasAvatar)
            assertNull(rmRes.localPath)
            assertTrue(File(oldPath).exists().not())
            val rmBody = oracle.abi.submitted.last()["body"]!!.jsonObject
            assertEquals(setOf("expected_revision"), rmBody.keys)

            // 3. Contact avatar get caches file and evictContact removes it.
            val contactRes = (repo.getContact("acct-1", "peer-1", includeBytes = true) as ClientResult.Ready).value
            assertTrue(contactRes.hasAvatar)
            assertNotNull(contactRes.localPath)
            val contactFile = File(contactRes.localPath!!)
            assertTrue(contactFile.isFile)
            val contactBody = oracle.abi.submitted.last()["body"]!!.jsonObject
            assertEquals(setOf("contact", "include_bytes"), contactBody.keys)
            repo.evictContact("acct-1", "peer-1")
            assertFalse(contactFile.exists())

            // 4. Account purge deletes entire account cache directory.
            val ownRes = (repo.getOwn("acct-1", includeBytes = true) as ClientResult.Ready).value
            val ownFile = File(ownRes.localPath!!)
            assertTrue(ownFile.isFile)
            repo.purgeAccount("acct-1")
            assertFalse(ownFile.exists())
        } finally {
            client.close()
            cacheDir.deleteRecursively()
        }
    }

    @Test fun getOwnCachesWithinTtlAvoidsRedundantBytesAndInvalidatesOnMutationsAndEvents() = runTest(timeout = 5.seconds) {
        val samplePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val samplePngV2 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0B)
        val b64V1 = AvatarImageCodec.encodeCanonicalBase64(samplePng)
        val b64V2 = AvatarImageCodec.encodeCanonicalBase64(samplePngV2)
        var currentSeq = 2
        var currentB64 = b64V1
        val abi = FakeAbi()
        val core = object : NativeCore by abi {
            override fun submit(core: Long, request: ByteArray, ownership: LongArray): NativeReply {
                val frame = Json.parseToJsonElement(request.decodeToString()).jsonObject
                val method = frame.getValue("method").jsonPrimitive.content
                val includeBytes = frame["body"]?.jsonObject?.get("include_bytes")?.jsonPrimitive?.boolean == true
                abi.completionBody = when (method) {
                    "profile.avatar.get" -> Json.parseToJsonElement(
                        """{"avatar":{"revision":{"writer_epoch":"1","seq":"$currentSeq"},"has_avatar":true,"availability":"ready","mime":"image/png","byte_len":8,"width":64,"height":64},"publication":"published"${if (includeBytes) ""","bytes_base64":"$currentB64"""" else ""}}"""
                    ).jsonObject
                    "profile.avatar.set" -> {
                        currentSeq = 3
                        currentB64 = b64V2
                        Json.parseToJsonElement(
                            """{"avatar":{"revision":{"writer_epoch":"1","seq":"3"},"has_avatar":true,"availability":"ready","mime":"image/png","byte_len":8,"width":64,"height":64},"publication":"pending"}"""
                        ).jsonObject
                    }
                    "profile.avatar.remove" -> {
                        currentSeq = 4
                        Json.parseToJsonElement(
                            """{"avatar":{"revision":{"writer_epoch":"1","seq":"4"},"has_avatar":false,"availability":"none","mime":null,"byte_len":0,"width":0,"height":0},"publication":"pending"}"""
                        ).jsonObject
                    }
                    else -> Json.parseToJsonElement("{}").jsonObject
                }
                return abi.submit(core, request, ownership)
            }
        }
        val subscribed = kotlinx.coroutines.CompletableDeferred<Long>()
        abi.onSubscription = { handle, _ -> subscribed.complete(handle) }
        val cacheDir = Files.createTempDirectory("rf-avatar-own-cache").toFile()
        val client = (CoreClient.open(core, "/test/avatar-own-cache", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            var nowMs = 1_000_000L
            val repo = DefaultAvatarRepository(SdkRepositoryTransport { client }, cacheDir, clock = { nowMs })
            fun getOwnFrames() = abi.submitted.filter { it["method"]?.jsonPrimitive?.content == "profile.avatar.get" }

            // 1. Repeated getOwn within TTL hits memory cache: 1 RPC instead of 3!
            val first = (repo.getOwn("acct-1", includeBytes = true) as ClientResult.Ready).value
            val second = (repo.getOwn("acct-1", includeBytes = true) as ClientResult.Ready).value
            val third = (repo.getOwn("acct-1", includeBytes = true) as ClientResult.Ready).value
            assertEquals(1, getOwnFrames().size)
            assertEquals(true, getOwnFrames().single()["body"]!!.jsonObject["include_bytes"]!!.jsonPrimitive.boolean)
            assertEquals(first.localPath, second.localPath)
            assertEquals(first.localPath, third.localPath)
            assertEquals(first.localPath, repo.cachedOwn("acct-1")?.localPath)

            // 2. After TTL expires with unchanged revision and existing disk file: sends include_bytes=false only (zero byte re-transfer)!
            nowMs += 61_000L
            val refreshedSame = (repo.getOwn("acct-1", includeBytes = true) as ClientResult.Ready).value
            assertEquals(2, getOwnFrames().size)
            assertEquals(false, getOwnFrames().last()["body"]!!.jsonObject["include_bytes"]!!.jsonPrimitive.boolean)
            assertEquals(first.localPath, refreshedSame.localPath)

            // 3. After setOwn invalidates ownCache: next getOwn hits Core again (and reuses the disk file written by setOwn without bytes!).
            val setRes = (repo.setOwn("acct-1", samplePngV2, expectedRevision = first.revision, operationId = "op-set-2") as ClientResult.Ready).value
            assertNull("setOwn must invalidate ownCache", repo.cachedOwn("acct-1"))
            val afterSet = (repo.getOwn("acct-1", includeBytes = true) as ClientResult.Ready).value
            assertEquals(3, getOwnFrames().size)
            assertEquals(3uL, afterSet.revision.seq)
            assertEquals(setRes.localPath, afterSet.localPath)

            // 4. After removeOwn invalidates ownCache: next getOwn hits Core with include_bytes=true (disk file was evicted).
            assertTrue(repo.removeOwn("acct-1", afterSet.revision, operationId = "op-rm-2") is ClientResult.Ready)
            assertNull("removeOwn must invalidate ownCache", repo.cachedOwn("acct-1"))
            val afterRemove = (repo.getOwn("acct-1", includeBytes = true) as ClientResult.Ready).value
            assertEquals(4, getOwnFrames().size)
            assertEquals(true, getOwnFrames().last()["body"]!!.jsonObject["include_bytes"]!!.jsonPrimitive.boolean)
            assertEquals(4uL, afterRemove.revision.seq)

            // 5. ownUpdates event invalidates ownCache so the subsequent getOwn fetches fresh state.
            val updateReceived = kotlinx.coroutines.CompletableDeferred<OwnAvatarState>()
            val watchJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                updateReceived.complete(repo.ownUpdates("acct-1").first())
            }
            val handle = subscribed.await()
            val gen = client.subscriptionGeneration.value
            currentSeq = 5
            val eventRaw = (
                """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"av1","kind":"event","request_id":"",""" +
                    """"account_id":"acct-1","method":"profile.avatar.changed","sdk_api":"profile","seq":1,"at":1796825096,""" +
                    """"subscription_generation":"$gen",""" +
                    """"body":{"avatar":{"revision":{"writer_epoch":"1","seq":"5"},"has_avatar":true,"availability":"ready","mime":"image/png","byte_len":8,"width":64,"height":64},"publication":"published"}}"""
                ).toByteArray()
            abi.enqueue(handle, eventRaw)
            testScheduler.runCurrent()
            val evt = updateReceived.await()
            watchJob.cancel()
            assertEquals(5uL, evt.revision.seq)
            assertNull("ownUpdates must invalidate ownCache", repo.cachedOwn("acct-1"))
            val afterEvent = (repo.getOwn("acct-1", includeBytes = true) as ClientResult.Ready).value
            assertEquals(5uL, afterEvent.revision.seq)
            assertEquals(true, getOwnFrames().last()["body"]!!.jsonObject["include_bytes"]!!.jsonPrimitive.boolean)
        } finally {
            client.close()
            testScheduler.runCurrent()
            cacheDir.deleteRecursively()
        }
    }

    @Test fun getContactCachesWithinTtlSkipsBytesWhenDiskFileMatchesAndRefetchesOnRevisionChange() = runTest(timeout = 5.seconds) {
        val pngV1 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x01)
        val pngV2 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x02)
        val b64V1 = AvatarImageCodec.encodeCanonicalBase64(pngV1)
        val b64V2 = AvatarImageCodec.encodeCanonicalBase64(pngV2)
        var contactSeq = 10
        var contactB64 = b64V1
        val abi = FakeAbi()
        val core = object : NativeCore by abi {
            override fun submit(core: Long, request: ByteArray, ownership: LongArray): NativeReply {
                val frame = Json.parseToJsonElement(request.decodeToString()).jsonObject
                val method = frame.getValue("method").jsonPrimitive.content
                val includeBytes = frame["body"]?.jsonObject?.get("include_bytes")?.jsonPrimitive?.boolean == true
                abi.completionBody = when (method) {
                    "contact.avatar.get" -> Json.parseToJsonElement(
                        """{"avatar":{"revision":{"writer_epoch":"2","seq":"$contactSeq"},"has_avatar":true,"availability":"ready","mime":"image/png","byte_len":8,"width":64,"height":64}${if (includeBytes) ""","bytes_base64":"$contactB64"""" else ""}}"""
                    ).jsonObject
                    else -> Json.parseToJsonElement("{}").jsonObject
                }
                return abi.submit(core, request, ownership)
            }
        }
        val cacheDir = Files.createTempDirectory("rf-avatar-contact-cache").toFile()
        val client = (
            CoreClient.open(
                core,
                "/test/avatar-contact-cache",
                "a".repeat(64),
                StandardTestDispatcher(testScheduler),
            ) as CoreResult.Success
            ).value
        try {
            var nowMs = 2_000_000L
            val repo = DefaultAvatarRepository(SdkRepositoryTransport { client }, cacheDir, clock = { nowMs })
            fun contactFrames() = abi.submitted.filter { it["method"]?.jsonPrimitive?.content == "contact.avatar.get" }

            // 1. Repeated getContact within TTL hits memory cache: 1 RPC instead of 3.
            val first = (repo.getContact("acct-1", "peer-1", includeBytes = true) as ClientResult.Ready).value
            val second = (repo.getContact("acct-1", "peer-1", includeBytes = true) as ClientResult.Ready).value
            assertEquals(1, contactFrames().size)
            assertEquals(true, contactFrames().single()["body"]!!.jsonObject["include_bytes"]!!.jsonPrimitive.boolean)
            assertEquals(first.localPath, second.localPath)
            assertEquals(first.localPath, repo.cachedContactPath("acct-1", "peer-1"))

            // 2. After TTL expires with unchanged revision and existing disk file: sends include_bytes=false only.
            nowMs += 61_000L
            val sameRev = (repo.getContact("acct-1", "peer-1", includeBytes = true) as ClientResult.Ready).value
            assertEquals(2, contactFrames().size)
            assertEquals(false, contactFrames().last()["body"]!!.jsonObject["include_bytes"]!!.jsonPrimitive.boolean)
            assertEquals(first.localPath, sameRev.localPath)

            // 3. Negative control: revision bump after TTL triggers metadata check (false) -> byte fetch (true) and replaces file.
            contactSeq = 11
            contactB64 = b64V2
            nowMs += 61_000L
            val bumped = (repo.getContact("acct-1", "peer-1", includeBytes = true) as ClientResult.Ready).value
            assertEquals(4, contactFrames().size)
            assertEquals(false, contactFrames()[2]["body"]!!.jsonObject["include_bytes"]!!.jsonPrimitive.boolean)
            assertEquals(true, contactFrames()[3]["body"]!!.jsonObject["include_bytes"]!!.jsonPrimitive.boolean)
            assertEquals(11uL, bumped.revision.seq)
            assertTrue(File(bumped.localPath!!).readBytes().contentEquals(pngV2))
            assertFalse(File(first.localPath!!).exists())
        } finally {
            client.close()
            testScheduler.runCurrent()
            cacheDir.deleteRecursively()
        }
    }
}
