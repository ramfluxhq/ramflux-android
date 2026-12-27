// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.NativeCore
import org.ramflux.sdk.NativeReply

@OptIn(ExperimentalCoroutinesApi::class)
class AgentVoiceCapabilityDataTest {
    private class CapabilityOracle : NativeCore {
        val abi = FakeAbi()
        var contactVoiceCapable = false
        var agentVoiceCapable = false
        var identityVoiceCapable = false
        var conversationVoiceCapable = false
        var agentSnakeCaseOnly = false
        var includeSelfIdentityAndParticipantsFirst = false
        var disjointPrincipalAndRootAnchor = false
        val subscribed = CompletableDeferred<Long>()

        init {
            abi.onSubscription = { core, _ ->
                if (!subscribed.isCompleted) subscribed.complete(core)
            }
        }

        override fun negotiate() = abi.negotiate()
        override fun open(config: ByteArray) = abi.open(config)
        override fun close(core: Long) = abi.close(core)
        override fun releaseClosed(core: Long) = abi.releaseClosed(core)
        override fun operationCancel(core: Long, operation: Long) = abi.operationCancel(core, operation)
        override fun operationRelease(core: Long, operation: Long) = abi.operationRelease(core, operation)
        override fun operationPoll(core: Long, operation: Long) = abi.operationPoll(core, operation)
        override fun eventReset(core: Long, generation: Long) = abi.eventReset(core, generation)
        override fun eventPoll(core: Long) = abi.eventPoll(core)

        private fun agentRecord(anchor: String): JsonObject = buildJsonObject {
            put("agentAnchor", anchor)
            put("custodianAnchor", "owner")
            put(
                "persona",
                buildJsonObject {
                    put("name", "QA-Bot-R4")
                    put("avatar", "orbit")
                    put("responsibility", "Voice assistant")
                }
            )
            put("lifecycle", "U")
            put("role", "named")
            put("cleanup", "")
            put(
                "access",
                buildJsonObject {
                    put("dm", "owner")
                    put("groupInviters", "owner")
                    put("allowedHumans", buildJsonArray {})
                }
            )
            if (agentSnakeCaseOnly) {
                put("voice_call_capable", agentVoiceCapable)
            } else {
                put("voiceCallCapable", agentVoiceCapable)
            }
        }

        override fun submit(core: Long, request: ByteArray, ownership: LongArray): NativeReply {
            val frame = Json.parseToJsonElement(request.decodeToString()).jsonObject
            val method = frame["method"]?.jsonPrimitive?.content
            if (method != "bus.subscribe" && method != "subscription.open") {
                abi.completionBody = when (method) {
                    "contact.list" -> buildJsonObject {
                        val principalId = if (disjointPrincipalAndRootAnchor) {
                            "principal-g_nnUTvSsM3bjVwrKvIjC_DiAa3Ue2vycKoZB86boyY"
                        } else {
                            "principal-anchor-bot"
                        }
                        put(
                            "contacts",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("link_id", "link-bot")
                                        put("principal_id", principalId)
                                        put("display_name", "QA-Bot-R4")
                                        put("state", "accepted")
                                        put("blocked", false)
                                        put("verified", true)
                                        if (!disjointPrincipalAndRootAnchor) {
                                            put("root_commitment", "root-bot")
                                        }
                                        put("ai_flag", true)
                                        put("voice_call_capable", contactVoiceCapable)
                                    }
                                )
                            }
                        )
                    }
                    "agent.list" -> buildJsonObject {
                        val anchor = if (disjointPrincipalAndRootAnchor) {
                            "8RhfVrE9rW-zBDb9h6619zbtl9N0CGQNLY32D-Ay1vY"
                        } else {
                            "anchor-bot"
                        }
                        put(
                            "page",
                            buildJsonObject {
                                put("records", buildJsonArray { add(agentRecord(anchor)) })
                                put("journalCursor", "1")
                            }
                        )
                    }
                    "agent.get" -> buildJsonObject {
                        val anchor = if (disjointPrincipalAndRootAnchor) {
                            "8RhfVrE9rW-zBDb9h6619zbtl9N0CGQNLY32D-Ay1vY"
                        } else {
                            "anchor-bot"
                        }
                        put("record", agentRecord(anchor))
                    }
                    "identity.directory" -> buildJsonObject {
                        val principalId = if (disjointPrincipalAndRootAnchor) {
                            "principal-g_nnUTvSsM3bjVwrKvIjC_DiAa3Ue2vycKoZB86boyY"
                        } else {
                            "principal-anchor-bot"
                        }
                        val commitmentKey = if (disjointPrincipalAndRootAnchor) {
                            "contact_identity_commitment"
                        } else {
                            "root_commitment"
                        }
                        val commitmentVal = if (disjointPrincipalAndRootAnchor) {
                            "8RhfVrE9rW-zBDb9h6619zbtl9N0CGQNLY32D-Ay1vY"
                        } else {
                            "root-bot"
                        }
                        put(
                            "identities",
                            buildJsonArray {
                                if (includeSelfIdentityAndParticipantsFirst) {
                                    add(
                                        buildJsonObject {
                                            put("id", "principal-self-owner")
                                            put("principal_id", "principal-self-owner")
                                            put("display_name", "QA-iOS-H1")
                                            put("root_commitment", "root-self")
                                            put("is_self", true)
                                            put("ai_flag", false)
                                            put("voice_call_capable", true)
                                        }
                                    )
                                }
                                add(
                                    buildJsonObject {
                                        put("id", principalId)
                                        put("principal_id", principalId)
                                        put("display_name", "QA-Bot-R4")
                                        put(commitmentKey, commitmentVal)
                                        put("is_self", false)
                                        put("verified_classification", "ai_agent")
                                        put("voice_call_capable", identityVoiceCapable)
                                    }
                                )
                            }
                        )
                    }
                    "conversation.directory" -> buildJsonObject {
                        val principalId = if (disjointPrincipalAndRootAnchor) {
                            "principal-g_nnUTvSsM3bjVwrKvIjC_DiAa3Ue2vycKoZB86boyY"
                        } else {
                            "principal-anchor-bot"
                        }
                        put(
                            "conversations",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("id", "dm:bot")
                                        if (!includeSelfIdentityAndParticipantsFirst) {
                                            put("title", "QA-Bot-R4")
                                            put("peer_principal_id", principalId)
                                            if (!disjointPrincipalAndRootAnchor) {
                                                put(
                                                    "direct_route",
                                                    buildJsonObject {
                                                        put("recipient_principal_commitment", "root-bot")
                                                    }
                                                )
                                            }
                                        } else {
                                            put("self_principal_id", "principal-self-owner")
                                            put(
                                                "participants",
                                                buildJsonArray {
                                                    add(kotlinx.serialization.json.JsonPrimitive("principal-self-owner"))
                                                    add(kotlinx.serialization.json.JsonPrimitive(principalId))
                                                }
                                            )
                                        }
                                        put("voice_call_capable", conversationVoiceCapable)
                                        put("kind", "direct")
                                        put("unread_count", 0)
                                        put("is_unread", false)
                                        put("archived", false)
                                        put("hidden", false)
                                    }
                                )
                            }
                        )
                    }
                    "group.list" -> buildJsonObject {
                        put("groups", buildJsonArray {})
                    }
                    else -> buildJsonObject {}
                }
            }
            return abi.submit(core, request, ownership)
        }
    }

    @Test fun voiceCallCapableUnionsAcrossContactAgentAndIdentityDirectoriesAndInvalidatesLive() = runTest(timeout = 5.seconds) {
        val oracle = CapabilityOracle()
        val client = (
            CoreClient.open(
                oracle,
                "/test/voice-capable-union",
                "a".repeat(64),
                UnconfinedTestDispatcher(testScheduler)
            ) as CoreResult.Success
            ).value
        try {
            val transport = SdkRepositoryTransport { client }
            val agents = DefaultAgentDirectoryRepository(transport)
            val identities = DefaultIdentityDirectoryRepository(transport)
            val contacts = DefaultContactDirectoryRepository(transport, agents = agents, identities = identities)
            val sharedPeerDirectory = PeerDirectory(contacts, agents = agents, identities = identities)
            val conversations = DefaultConversationDirectoryRepository(
                transport,
                contacts = contacts,
                agents = agents,
                identities = identities,
                directory = sharedPeerDirectory
            )
            val history = DefaultMessageHistoryRepository(
                transport = transport,
                retryScope = null,
                directory = sharedPeerDirectory,
                onReadCommitted = null,
                voicePlayedStore = LocalVoicePlayedStore(),
                hasMethod = { org.ramflux.sdk.SdkMethodPolicy.methods.containsKey(it) }
            )

            // Negative control: all 3 sources false -> contact, conversation, agent, and header report false.
            assertFalse((agents.agent("a", "anchor-bot") as ClientResult.Ready).value.voiceCallCapable)
            assertFalse((contacts.contacts("a") as ClientResult.Ready).value.single().voiceCallCapable)
            assertFalse((conversations.page("a") as ClientResult.Ready).value.rows.single().voiceCallCapable)
            val initialHeader = (history.header("a", "dm:bot") as ClientResult.Ready).value
            assertTrue(initialHeader.ai)
            assertFalse(initialHeader.voiceCallCapable)

            // Positive control 1 (secondary Android device): contact.list still false/stale, agent.list snake_case true.
            oracle.contactVoiceCapable = false
            oracle.agentVoiceCapable = true
            oracle.agentSnakeCaseOnly = true
            assertTrue((agents.agent("a", "anchor-bot") as ClientResult.Ready).value.voiceCallCapable)
            val unionedContactFromAgent = (contacts.contacts("a") as ClientResult.Ready).value.single()
            assertTrue(unionedContactFromAgent.ai)
            assertTrue(unionedContactFromAgent.voiceCallCapable)
            assertTrue((history.refreshHeader("a", "dm:bot") as ClientResult.Ready).value.voiceCallCapable)

            // Positive control 2: agent.list false (or peer-owned agent), contact.list true -> union remains true.
            oracle.agentVoiceCapable = false
            oracle.agentSnakeCaseOnly = false
            oracle.contactVoiceCapable = true
            assertTrue((contacts.contacts("a") as ClientResult.Ready).value.single().voiceCallCapable)
            assertTrue((history.refreshHeader("a", "dm:bot") as ClientResult.Ready).value.voiceCallCapable)

            // Positive control 3: contact.list & agent.list false, identity.directory true -> union produces true.
            oracle.contactVoiceCapable = false
            oracle.agentVoiceCapable = false
            oracle.identityVoiceCapable = true
            assertTrue((contacts.contacts("a") as ClientResult.Ready).value.single().voiceCallCapable)
            assertTrue((history.refreshHeader("a", "dm:bot") as ClientResult.Ready).value.voiceCallCapable)

            // Live event reactivity control: subscribe to history.updates, flip all sources back to false, emit contact.changed.
            val signals = Channel<ChatSignal>(Channel.UNLIMITED)
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                history.updates("a").collect { res ->
                    if (res is ClientResult.Ready) signals.trySend(res.value)
                }
            }
            runCurrent()
            val coreHandle = oracle.subscribed.await()
            val generation = client.subscriptionGeneration.value.toString()
            oracle.identityVoiceCapable = false
            val eventBytes = (
                """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"f-1","kind":"event","request_id":"",""" +
                    """"account_id":"a","method":"contact.changed","sdk_api":"stream","seq":1,"at":1796825096,""" +
                    """"subscription_generation":"$generation","body":{"principal_id":"principal-anchor-bot"}}"""
                ).toByteArray()
            oracle.abi.enqueue(coreHandle, eventBytes)
            assertTrue(signals.receive().refresh)
            assertFalse((history.header("a", "dm:bot") as ClientResult.Ready).value.voiceCallCapable)
            collectJob.cancel()
        } finally {
            client.close()
        }
    }

    @Test fun selfIdentityRowAndFirstSelfParticipantNeverOverwriteAgentTitleAiOrVoiceCapability() = runTest(timeout = 5.seconds) {
        val oracle = CapabilityOracle().apply {
            includeSelfIdentityAndParticipantsFirst = true
            contactVoiceCapable = false
            agentVoiceCapable = false
            identityVoiceCapable = false
        }
        val client = (
            CoreClient.open(
                oracle,
                "/test/self-row-exclusion",
                "a".repeat(64),
                UnconfinedTestDispatcher(testScheduler)
            ) as CoreResult.Success
            ).value
        try {
            val transport = SdkRepositoryTransport { client }
            val agents = DefaultAgentDirectoryRepository(transport)
            val identities = DefaultIdentityDirectoryRepository(transport)
            val contacts = DefaultContactDirectoryRepository(transport, agents = agents, identities = identities)
            val sharedPeerDirectory = PeerDirectory(contacts, agents = agents, identities = identities)
            val conversations = DefaultConversationDirectoryRepository(
                transport,
                contacts = contacts,
                agents = agents,
                identities = identities,
                directory = sharedPeerDirectory
            )
            val history = DefaultMessageHistoryRepository(
                transport = transport,
                retryScope = null,
                directory = sharedPeerDirectory,
                onReadCommitted = null,
                voicePlayedStore = LocalVoicePlayedStore(),
                hasMethod = { org.ramflux.sdk.SdkMethodPolicy.methods.containsKey(it) }
            )

            // Negative control: even though `is_self` row in `identity.directory` has display_name="QA-iOS-H1", ai=false,
            // voice_call_capable=true AND `participants[0]` is `self_principal_id`, the DM row and header MUST resolve to
            // peer `QA-Bot-R4` with `ai = true` and `voiceCallCapable = false`!
            val summaryDisabled = (conversations.page("principal-self-owner") as ClientResult.Ready).value.rows.single()
            assertEquals("QA-Bot-R4", summaryDisabled.title)
            assertTrue(summaryDisabled.ai)
            assertFalse(summaryDisabled.voiceCallCapable)

            val headerDisabled = (history.header("principal-self-owner", "dm:bot") as ClientResult.Ready).value
            assertEquals("QA-Bot-R4", headerDisabled.title)
            assertTrue(headerDisabled.ai)
            assertFalse(headerDisabled.voiceCallCapable)

            // Positive control: enabling voice on the peer agent unlocks `voiceCallCapable = true` while preserving title & AI badge.
            oracle.agentVoiceCapable = true
            val headerEnabled = (history.refreshHeader("principal-self-owner", "dm:bot") as ClientResult.Ready).value
            assertEquals("QA-Bot-R4", headerEnabled.title)
            assertTrue(headerEnabled.ai)
            assertTrue(headerEnabled.voiceCallCapable)

            val summaryEnabled = (conversations.page("principal-self-owner") as ClientResult.Ready).value.rows.single()
            assertEquals("QA-Bot-R4", summaryEnabled.title)
            assertTrue(summaryEnabled.ai)
            assertTrue(summaryEnabled.voiceCallCapable)
        } finally {
            client.close()
        }
    }

    @Test
    fun secondaryDeviceDisjointPrincipalAndRootCommitmentCrossLinkAndReactLiveToAgentChanged() = runTest(timeout = 5.seconds) {
        val oracle = CapabilityOracle().apply {
            disjointPrincipalAndRootAnchor = true
            contactVoiceCapable = false
            agentVoiceCapable = false
            identityVoiceCapable = false
            conversationVoiceCapable = false
        }
        val client = (
            CoreClient.open(
                oracle,
                "/test/disjoint-principal-root-bridge",
                "a".repeat(64),
                UnconfinedTestDispatcher(testScheduler)
            ) as CoreResult.Success
            ).value
        try {
            val transport = SdkRepositoryTransport { client }
            val agents = DefaultAgentDirectoryRepository(transport)
            val identities = DefaultIdentityDirectoryRepository(transport)
            lateinit var sharedPeers: PeerDirectory
            val contacts = DefaultContactDirectoryRepository(
                transport,
                agents = agents,
                identities = identities,
                onPeerDirectoryChanged = { sharedPeers.invalidate() }
            )
            sharedPeers = PeerDirectory(contacts, agents = agents, identities = identities)
            val conversations = DefaultConversationDirectoryRepository(
                transport,
                contacts = contacts,
                agents = agents,
                identities = identities,
                directory = sharedPeers
            )
            val history = DefaultMessageHistoryRepository(
                transport = transport,
                retryScope = null,
                directory = sharedPeers,
                onReadCommitted = null,
                voicePlayedStore = LocalVoicePlayedStore(),
                hasMethod = { org.ramflux.sdk.SdkMethodPolicy.methods.containsKey(it) }
            )

            // Negative control: bridged agent has voice_call_capable = false -> contact, conversation, and header stay false.
            assertFalse((contacts.contacts("a") as ClientResult.Ready).value.single().voiceCallCapable)
            assertFalse((conversations.page("a") as ClientResult.Ready).value.rows.single().voiceCallCapable)
            val initialHeader = (history.header("a", "dm:bot") as ClientResult.Ready).value
            assertTrue(initialHeader.ai)
            assertFalse(initialHeader.voiceCallCapable)

            // Subscribe to live history.updates (`agent.changed` / `identity.changed` / `contact.changed`).
            val signals = Channel<ChatSignal>(Channel.UNLIMITED)
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                history.updates("a").collect { res ->
                    if (res is ClientResult.Ready) signals.trySend(res.value)
                }
            }
            runCurrent()
            val coreHandle = oracle.subscribed.await()
            val generation = client.subscriptionGeneration.value.toString()

            // Positive control 1: Desktop flips `agent.list` (`8RhfVr...`) to `voiceCallCapable = true` while `contact.list`
            // (`principal-g_nnUT...`, no root) and `identity.directory` (`contact_identity_commitment = 8RhfVr...`) remain false,
            // and emits `agent.changed` -> all 3 surfaces immediately report `voiceCallCapable == true` without restart!
            oracle.agentVoiceCapable = true
            val agentChangedEvent = (
                """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"f-agent-1","kind":"event","request_id":"",""" +
                    """"account_id":"a","method":"agent.changed","sdk_api":"stream","seq":1,"at":1796825100,""" +
                    """"subscription_generation":"$generation","body":{"agent_anchor":"8RhfVrE9rW-zBDb9h6619zbtl9N0CGQNLY32D-Ay1vY"}}"""
                ).toByteArray()
            oracle.abi.enqueue(coreHandle, agentChangedEvent)
            assertTrue(signals.receive().refresh)
            assertTrue((history.header("a", "dm:bot") as ClientResult.Ready).value.voiceCallCapable)
            assertTrue((conversations.page("a") as ClientResult.Ready).value.rows.single().voiceCallCapable)
            assertTrue((contacts.contacts("a") as ClientResult.Ready).value.single().voiceCallCapable)

            // Positive control 2: `agent.list` empty/false, `conversation.directory` projects `voice_call_capable = true`,
            // and `identity.changed` arrives -> `history.header` and `conversations.page` report `voiceCallCapable == true`.
            oracle.agentVoiceCapable = false
            oracle.conversationVoiceCapable = true
            val identityChangedEvent = (
                """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"f-id-2","kind":"event","request_id":"",""" +
                    """"account_id":"a","method":"identity.changed","sdk_api":"stream","seq":2,"at":1796825101,""" +
                    """"subscription_generation":"$generation","body":{"id":"principal-g_nnUTvSsM3bjVwrKvIjC_DiAa3Ue2vycKoZB86boyY"}}"""
                ).toByteArray()
            oracle.abi.enqueue(coreHandle, identityChangedEvent)
            assertTrue(signals.receive().refresh)
            assertTrue((history.header("a", "dm:bot") as ClientResult.Ready).value.voiceCallCapable)
            assertTrue((conversations.page("a") as ClientResult.Ready).value.rows.single().voiceCallCapable)

            collectJob.cancel()
        } finally {
            client.close()
        }
    }
}
