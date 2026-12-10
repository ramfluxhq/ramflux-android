// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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
}
