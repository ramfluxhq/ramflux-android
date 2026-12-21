// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.ramflux.sdk.*

class AccountSecurityDataTest {
    private fun result(outcome: String) = Json.parseToJsonElement("""{"schema":"ramflux.pairing.LocalResult.v2","version":2,"outcome":$outcome}""").jsonObject
    private fun update(phase: String, extra: String = "") =
        """{"tag":"update","value":{"schema":"ramflux.pairing.Update.v2","version":2,"operation_id":"op","generation":3,"phase":"$phase","expires_at":2000000000,"transcript_hash":"th","emoji_indices":[1,2,3,4,5,6,63],"peer_ref":{"account_anchor":"anchor","device_id":"laptop","device_epoch":1},"peer_name":"Laptop","capabilities":["call","message"],"lease_not_before":1,"lease_expires_at":1700000000,"proposal_hash":$extra,"record_hash":null,"result":null,"cleanup":"none"}}"""

    @Test fun beginSendsTheSdkBeginShapeAndKeepsTheInvitationAsErasableBytes() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            completionBody = result("""{"tag":"begin","value":{"schema":"ramflux.pairing.BeginResult.v2","version":2,"operation_id":"op","generation":1,"expires_at":2000000000,"invite_token":{"schema":"ramflux.pairing.InviteToken.v2","recipient_token":"secret-token"}}}""")
        }
        val client = (CoreClient.open(abi, "/test/pair-begin", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultAccountSecurityRepository(SdkRepositoryTransport { client }) { 1_000L }
            val invitation = (repo.beginPairing("account", "Pixel") as ClientResult.Ready).value
            assertEquals("op", invitation.operationId)
            assertEquals(1uL, invitation.generation)
            assertFalse(invitation.toString().contains("secret-token"))
            val shown = invitation.token.useOnce { String(it, Charsets.UTF_8) }
            assertTrue(shown.contains("secret-token"))
            invitation.close()
            val sent = abi.submitted.single()
            assertEquals("device.pair.begin", sent["method"]?.jsonPrimitive?.content)
            val body = sent["body"]!!.jsonObject
            assertEquals("ramflux.pairing.Begin.v2", body["schema"]?.jsonPrimitive?.content)
            assertEquals(listOf("call", "group", "message", "register", "sync"), body["capabilities"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(1_000L, body["lease_not_before"]?.jsonPrimitive?.long)
            assertEquals(1_000L + AccountSecurityRepository.DEFAULT_LEASE_SECONDS, body["lease_expires_at"]?.jsonPrimitive?.long)
            assertEquals("Pixel", body["display_name"]?.jsonPrimitive?.content)
            assertEquals("Pixel", body["device_label"]?.jsonPrimitive?.content)
            assertEquals("android", body["platform"]?.jsonPrimitive?.content)
            assertFalse("rendezvous_qr must be omitted when null", "rendezvous_qr" in body)
            assertTrue(repo.beginPairing("account", "") is ClientResult.Failed)
            assertEquals(1, abi.submitted.size)
        } finally { client.close() }
    }

    @Test fun beginWithRendezvousQrSerializesFieldAndMapsNodeMismatchAndReplay() = runTest(timeout = 5.seconds) {
        val keyA = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 1 })
        val keyB = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 2 })
        val keyC = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 3 })
        val payloadJson = """{"exp":1765872000,"jpk":"$keyC","nk":"$keyA","o":"https://vd2-rf.sylvode.org:8443","rid":"$keyB","v":2}"""
        val qr = PairingRendezvousQr.PREFIX +
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(payloadJson.toByteArray(Charsets.UTF_8))

        val abi = FakeAbi().apply {
            completionBody = result("""{"tag":"begin","value":{"schema":"ramflux.pairing.BeginResult.v2","version":2,"operation_id":"op-qr","generation":1,"expires_at":2000000000,"invite_token":{"schema":"ramflux.pairing.InviteToken.v2","recipient_token":"secret-token"}}}""")
        }
        val client = (CoreClient.open(abi, "/test/pair-begin-qr", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultAccountSecurityRepository(SdkRepositoryTransport { client }) { 1_000L }
            // Invalid QR fails locally before reaching the SDK.
            assertTrue(repo.beginPairing("account", "Pixel", rendezvousQr = "ramflux://contact/v3/abc") is ClientResult.Failed)
            assertEquals(0, abi.submitted.size)

            val invitation = (repo.beginPairing("account", "Pixel", rendezvousQr = "  $qr\n") as ClientResult.Ready).value
            assertEquals("op-qr", invitation.operationId)
            invitation.close()
            val body = abi.submitted.single()["body"]!!.jsonObject
            assertEquals(qr, body["rendezvous_qr"]?.jsonPrimitive?.content)

            abi.completionBody = result("""{"tag":"error","error":{"schema":"ramflux.pairing.Failure.v2","version":2,"code":"NodeMismatch","retry_after_ms":null}}""")
            val mismatch = repo.beginPairing("account", "Pixel", rendezvousQr = qr) as ClientResult.Failed
            assertEquals(PairingWireResult.NODE_MISMATCH, mismatch.problem.statusName)
            assertEquals(ClientOutcome.REFUSED, mismatch.problem.outcome)

            abi.completionBody = result("""{"tag":"error","error":{"schema":"ramflux.pairing.Failure.v2","version":2,"code":"Replay","retry_after_ms":null}}""")
            val replay = repo.beginPairing("account", "Pixel", rendezvousQr = qr) as ClientResult.Failed
            assertEquals(PairingWireResult.REPLAY, replay.problem.statusName)
            assertEquals(ClientOutcome.REFUSED, replay.problem.outcome)
        } finally { client.close() }
    }

    @Test fun statusConfirmApproveAndRefusalFollowTheSdkPhases() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply { completionBody = result(update("sas_pending", "null")) }
        val client = (CoreClient.open(abi, "/test/pair-status", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultAccountSecurityRepository(SdkRepositoryTransport { client })
            val state = (repo.pairingStatus("account", "op", 3u) as ClientResult.Ready).value
            assertEquals(PairingPhase.SAS_PENDING, state.phase)
            assertEquals("laptop", state.peerDevice)
            assertEquals("Laptop", state.peerName)
            assertEquals(listOf(1, 2, 3, 4, 5, 6, 63), state.emojiIndices)
            assertTrue("approval needs the proposal phase", repo.approvePairing("account", state, true) is ClientResult.Failed)
            abi.completionBody = result(update("proposal_pending", "\"ph\"").replace("\"emoji_indices\":[1,2,3,4,5,6,63]", "\"emoji_indices\":null"))
            val proposed = (repo.confirmPairing("account", state, true) as ClientResult.Ready).value
            val confirm = abi.submitted.last()
            assertEquals("device.pair.confirm", confirm["method"]?.jsonPrimitive?.content)
            assertEquals("th", confirm["body"]!!.jsonObject["transcript_hash"]?.jsonPrimitive?.content)
            assertEquals(true, confirm["body"]!!.jsonObject["match"]?.jsonPrimitive?.boolean)
            assertEquals(PairingPhase.PROPOSAL_PENDING, proposed.phase)
            abi.completionBody = result("""{"tag":"error","error":{"schema":"ramflux.pairing.Failure.v2","version":2,"code":"Expired","retry_after_ms":null}}""")
            val refused = repo.approvePairing("account", proposed, true) as ClientResult.Failed
            assertEquals("Expired", refused.problem.statusName)
            assertEquals(ClientOutcome.REFUSED, refused.problem.outcome)
            assertEquals("ph", abi.submitted.last()["body"]!!.jsonObject["proposal_hash"]?.jsonPrimitive?.content)
            abi.completionBody = result(update("cancelled", "null").replace("\"result\":null", "\"result\":\"Cancelled\""))
            assertEquals(PairingPhase.CANCELLED, (repo.cancelPairing("account", "op", 3u) as ClientResult.Ready).value.phase)
            abi.completionBody = result(update("unknown_phase", "null"))
            assertTrue(repo.pairingStatus("account", "op", 3u) is ClientResult.Failed)
        } finally { client.close() }
    }

    @Test fun requestPolicyAndAccountCodeChangeUseTheSdkFieldsAndWipeCodes() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply { completionBody = Json.parseToJsonElement("""{"contact_requests":"manual","authority_floors":{}}""").jsonObject }
        val client = (CoreClient.open(abi, "/test/security", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultAccountSecurityRepository(SdkRepositoryTransport { client })
            assertEquals(ContactRequestPolicy.MANUAL, (repo.requestPolicy("account") as ClientResult.Ready).value)
            abi.completionBody = Json.parseToJsonElement("""{"contact_requests":"auto_accept","cleared_authority_floors":0}""").jsonObject
            assertEquals(ContactRequestPolicy.AUTO_ACCEPT, (repo.setRequestPolicy("account", ContactRequestPolicy.AUTO_ACCEPT) as ClientResult.Ready).value)
            assertEquals("auto_accept", abi.submitted.last()["body"]!!.jsonObject["contact_requests"]?.jsonPrimitive?.content)
            abi.completionBody = Json.parseToJsonElement("""{"contact_requests":"everyone"}""").jsonObject
            assertTrue(repo.requestPolicy("account") is ClientResult.Failed)

            val count = abi.submitted.size
            val trivial = "123456".toCharArray()
            val current = "258036".toCharArray()
            assertEquals("trivial_code", (repo.changeAccountCode("account", current, trivial) as ClientResult.Failed).problem.statusName)
            assertTrue(trivial.all { it == '\u0000' } && current.all { it == '\u0000' })
            assertEquals(SAME_CODE, (repo.changeAccountCode("account", "258036".toCharArray(), "258036".toCharArray()) as ClientResult.Failed).problem.statusName)
            assertEquals(count, abi.submitted.size)
            abi.completionBody = Json.parseToJsonElement("""{"local_account_id":"account","rotated":true}""").jsonObject
            val next = "740395".toCharArray()
            assertTrue(repo.changeAccountCode("account", "258036".toCharArray(), next) is ClientResult.Ready)
            assertTrue(next.all { it == '\u0000' })
            val rotate = abi.submitted.last()
            assertEquals("account.passphrase.rotate", rotate["method"]?.jsonPrimitive?.content)
            assertEquals("258036", rotate["body"]!!.jsonObject["old_passphrase"]?.jsonPrimitive?.content)
            assertEquals("740395", rotate["body"]!!.jsonObject["new_passphrase"]?.jsonPrimitive?.content)
        } finally { client.close() }
    }

    @Test fun joinPairingSendsCanonicalJoinBodyAndWipesSecrets() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply { completionBody = result(update("sas_pending", "null")) }
        val client = (CoreClient.open(abi, "/test/pair-join", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultAccountSecurityRepository(SdkRepositoryTransport { client })
            val badToken = "not-json".toCharArray()
            val badCode = "258036".toCharArray()
            assertTrue(repo.joinPairing(badToken, badCode, "Pixel 9") is ClientResult.Failed)
            assertTrue(badToken.all { it == '\u0000' } && badCode.all { it == '\u0000' })
            assertEquals(0, abi.submitted.size)

            val token = """  {"schema":"ramflux.pairing.InviteToken.v2","version":2}  """.toCharArray()
            val code = "258036".toCharArray()
            val joined = (repo.joinPairing(token, code, "Pixel 9") as ClientResult.Ready).value
            assertTrue(token.all { it == '\u0000' } && code.all { it == '\u0000' })
            assertTrue(joined.accountId.startsWith("account-"))
            assertEquals(PairingPhase.SAS_PENDING, joined.state.phase)
            val sent = abi.submitted.single()
            assertEquals("device.pair.join", sent["method"]?.jsonPrimitive?.content)
            assertEquals(joined.accountId, sent["account_id"]?.jsonPrimitive?.content)
            val body = sent["body"]!!.jsonObject
            assertEquals(
                setOf("schema", "version", "token", "display_name", "device_label", "platform"),
                body.keys,
            )
            assertEquals("ramflux.pairing.Join.v2", body["schema"]?.jsonPrimitive?.content)
            assertEquals(2, body["version"]?.jsonPrimitive?.int)
            assertEquals("Pixel 9", body["display_name"]?.jsonPrimitive?.content)
            assertEquals("Pixel 9", body["device_label"]?.jsonPrimitive?.content)
            assertEquals("android", body["platform"]?.jsonPrimitive?.content)
            assertEquals("ramflux.pairing.InviteToken.v2", body["token"]?.jsonObject?.get("schema")?.jsonPrimitive?.content)

            val linkJson = """{"schema":"ramflux.pairing.InviteToken.v2","version":2}"""
            val linkEncoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(linkJson.toByteArray())
            val linkToken = "  ramflux-pair-v2:$linkEncoded  ".toCharArray()
            val linkCode = "258036".toCharArray()
            val linkJoined = (repo.joinPairing(linkToken, linkCode, "  OPPO CPH2701  ") as ClientResult.Ready).value
            assertTrue(linkToken.all { it == '\u0000' } && linkCode.all { it == '\u0000' })
            assertEquals(PairingPhase.SAS_PENDING, linkJoined.state.phase)
            val linkBody = abi.submitted.last()["body"]!!.jsonObject
            assertEquals(
                setOf("schema", "version", "token", "display_name", "device_label", "platform"),
                linkBody.keys,
            )
            assertEquals("OPPO CPH2701", linkBody["display_name"]?.jsonPrimitive?.content)
            assertEquals("OPPO CPH2701", linkBody["device_label"]?.jsonPrimitive?.content)
            assertEquals("android", linkBody["platform"]?.jsonPrimitive?.content)
            assertEquals("ramflux.pairing.InviteToken.v2", linkBody["token"]?.jsonObject?.get("schema")?.jsonPrimitive?.content)

            // Multi-byte UTF-8 name within display_name's 128-byte cap still bounds device_label to Core's 64-byte UTF-8 cap.
            val longCjkName = "设".repeat(25) // 75 UTF-8 bytes
            val cjkToken = """{"schema":"ramflux.pairing.InviteToken.v2","version":2}""".toCharArray()
            val cjkCode = "258036".toCharArray()
            assertTrue(repo.joinPairing(cjkToken, cjkCode, longCjkName) is ClientResult.Ready)
            val cjkBody = abi.submitted.last()["body"]!!.jsonObject
            assertEquals(longCjkName, cjkBody["display_name"]?.jsonPrimitive?.content)
            val boundedLabel = cjkBody["device_label"]?.jsonPrimitive?.content!!
            assertTrue(boundedLabel.toByteArray(Charsets.UTF_8).size <= PAIRING_DEVICE_LABEL_BYTES)
            assertEquals("设".repeat(21), boundedLabel)
            assertEquals("android", cjkBody["platform"]?.jsonPrimitive?.content)

            // Negative controls: oversized UTF-8 display name fails locally; control-only name omits both device_label and platform.
            val countBeforeInvalid = abi.submitted.size
            assertTrue(repo.joinPairing("""{"schema":"ramflux.pairing.InviteToken.v2","version":2}""".toCharArray(), "258036".toCharArray(), "设".repeat(43)) is ClientResult.Failed)
            assertEquals(countBeforeInvalid, abi.submitted.size)

            assertTrue(repo.joinPairing("""{"schema":"ramflux.pairing.InviteToken.v2","version":2}""".toCharArray(), "258036".toCharArray(), "\u0007\u202E") is ClientResult.Ready)
            val strippedBody = abi.submitted.last()["body"]!!.jsonObject
            assertFalse("device_label must be omitted when empty after normalization", "device_label" in strippedBody)
            assertFalse("platform must be omitted together with device_label", "platform" in strippedBody)
        } finally { client.close() }
    }

    @Test fun defaultPairingDeviceNameProducesReadableUtf8BoundedLabels() {
        assertEquals("OPPO CPH2701", defaultPairingDeviceName("OPPO", "CPH2701"))
        assertEquals("Google Pixel 9", defaultPairingDeviceName("Google", "Pixel 9"))
        assertEquals("Samsung Galaxy S25", defaultPairingDeviceName("Samsung", "Samsung Galaxy S25"))
        assertEquals("Android", defaultPairingDeviceName(null, "   "))
        assertEquals("Android", defaultPairingDeviceName("\u0001\u202E", ""))
        val truncated = defaultPairingDeviceName("厂商", "手机".repeat(20))
        assertTrue(truncated.toByteArray(Charsets.UTF_8).size <= PAIRING_DEVICE_LABEL_BYTES)
        assertTrue(truncated.startsWith("厂商 "))
    }

    @Test fun joinPairingRecoversOutcomeUnknownByPollingPairStatus() = runTest(timeout = 5.seconds) {
        val delegate = FakeAbi()
        val abi = object : NativeCore by delegate {
            override fun operationPoll(core: Long, operation: Long): NativeReply {
                val method = delegate.submitted.last()["method"]?.jsonPrimitive?.content
                return if (method == "device.pair.join") {
                    NativeReply(0, """{"state":"completed","code":10,"effect":"unknown","response":null}""".toByteArray(), 0)
                } else {
                    delegate.completionBody = result(update("sas_pending", "null"))
                    delegate.operationPoll(core, operation)
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/pair-join-recover", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultAccountSecurityRepository(SdkRepositoryTransport { client }, joinRecoveryDelayMs = 0L)
            val invite = """{"schema":"ramflux.pairing.InviteToken.v2","version":2,"invitation":{"body":{"request_id":"op"}}}"""
            val token = invite.toCharArray()
            val code = "258036".toCharArray()
            val recovered = (repo.joinPairing(token, code, "Pixel 9") as ClientResult.Ready).value
            assertTrue(token.all { it == '\u0000' } && code.all { it == '\u0000' })
            assertEquals(PairingPhase.SAS_PENDING, recovered.state.phase)
            assertEquals("device.pair.join", delegate.submitted[0]["method"]?.jsonPrimitive?.content)
            assertEquals("device.pair.status", delegate.submitted[1]["method"]?.jsonPrimitive?.content)
            assertEquals("op", delegate.submitted[1]["body"]!!.jsonObject["operation_id"]?.jsonPrimitive?.content)
            assertEquals(1, delegate.submitted[1]["body"]!!.jsonObject["generation"]?.jsonPrimitive?.int)
        } finally { client.close() }
    }
}
