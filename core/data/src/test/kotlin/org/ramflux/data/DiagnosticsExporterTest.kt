// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi

class DiagnosticsExporterTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun exportIncludesValidatedNdjsonAndAllowlistedSummaryWhileRejectingTraversalAndSecrets() =
        runTest(timeout = 5.seconds) {
            val dataRoot = temp.newFolder("ramflux-root")
            val diagDir = File(dataRoot, "diag").apply { mkdirs() }
            File(diagDir, "client-01.ndjson").writeText("{\"ev\":\"open\",\"ok\":true}\n{\"ev\":\"dial\",\"ok\":true}\n")
            File(diagDir, "client-02.ndjson").writeText("{\"ev\":\"live\",\"ok\":true}\n")

            // Decoy files outside or disallowed inside diag/ that must NEVER be read.
            val accountDb = File(dataRoot, "account.db").apply { writeText("TOP_SECRET_ACCOUNT_DB_CONTENT") }
            File(dataRoot.parentFile, "secret").writeText("OUTSIDE_PARENT_SECRET_CONTENT")
            File(diagDir, "sub").apply { mkdirs() }
            File(diagDir, "sub/x.ndjson").writeText("SUBDIR_SECRET_CONTENT")
            File(diagDir, "x.txt").writeText("PLAIN_TXT_SECRET_CONTENT")
            val symlinkTarget = File(diagDir, "symlink.ndjson").toPath()
            runCatching { Files.createSymbolicLink(symlinkTarget, accountDb.toPath()) }

            val abi = FakeAbi().apply {
                frameFor = { frame ->
                    val method = frame["method"]?.jsonPrimitive?.content.orEmpty()
                    when (method) {
                        "diag.snapshot" -> CoreMock.ok(
                            method,
                            buildJsonObject {
                                put("process", "android")
                                put("level", "debug")
                                put("sink_dropped", 0)
                                put("rejected", 0)
                                put("errors_recorded", 1)
                                put("files", 2)
                                put("manifest", buildJsonObject { put("schema", "ramflux.diag.bundle.v1") })
                            }
                        )
                        "diag.export" -> CoreMock.ok(
                            method,
                            buildJsonObject {
                                put(
                                    "files",
                                    buildJsonArray {
                                        add(JsonPrimitive("diag/client-01.ndjson"))
                                        add(JsonPrimitive("diag/client-02.ndjson"))
                                        add(JsonPrimitive("../account.db"))
                                        add(JsonPrimitive("diag/../../secret"))
                                        add(JsonPrimitive("diag/sub/x.ndjson"))
                                        add(JsonPrimitive("diag/x.txt"))
                                        add(JsonPrimitive("diag/symlink.ndjson"))
                                        add(JsonPrimitive("diag/.ndjson"))
                                    }
                                )
                                put("errors", buildJsonArray {})
                                put("manifest", buildJsonObject { put("schema", "ramflux.diag.bundle.v1") })
                            }
                        )
                        "account.status" -> CoreMock.ok(
                            method,
                            buildJsonObject {
                                put("account_id", "SENSITIVE_ACCT_ID")
                                put("principal_id", "SENSITIVE_PRINCIPAL_ID")
                                put("display_name", "SENSITIVE_DISPLAY_NAME")
                                put("username", "SENSITIVE_USERNAME")
                                put("target_delivery_id", "SENSITIVE_TARGET_DELIVERY")
                                put("session_id", "SENSITIVE_SESSION_ID")
                                put("device_id", "SENSITIVE_DEVICE_ID")
                                put("networking", "live")
                                put("active_transport_kind", "tcp_tls")
                                put("session_delivery_mode", "push")
                                put(
                                    "networking_snapshot",
                                    buildJsonObject {
                                        put("state", "live")
                                        put("phase", "live")
                                        put("generation", 4)
                                        put("attempt", 1)
                                        put("last_reason", JsonNull)
                                        put("cause", JsonNull)
                                        put("retry_after_ms", JsonNull)
                                        put("gateway_writer_busy", false)
                                        put("session_id", "SENSITIVE_SNAPSHOT_SESSION")
                                        put(
                                            "receive",
                                            buildJsonObject {
                                                put("mode", "push")
                                                put("committed_cursor", 10)
                                                put("live_sessions", 1)
                                                put("catch_up_passes", 1)
                                                put("catch_ups_total", 1)
                                                put("resume_requests", 1)
                                                put("deliver_frames", 5)
                                                put("inbox_gaps_total", 0)
                                                put("inbox_resets_total", 0)
                                                put("held_entries", 0)
                                                put("held_evicted_total", 0)
                                                put("ack_intents_pending", 0)
                                                put("legacy_unverified_total", 0)
                                                put("paused_reason", JsonNull)
                                                put("incarnation", "SENSITIVE_INCARNATION")
                                                put("incarnation_unverified", 0)
                                                put("fallback_clock_unverified", false)
                                            }
                                        )
                                    }
                                )
                            }
                        )
                        else -> CoreMock.refused(method, "unexpected")
                    }
                }
            }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = (CoreClient.open(abi, dataRoot.absolutePath, "a".repeat(64), dispatcher) as CoreResult.Success).value
            try {
                val repo = DefaultAccountStatusRepository(
                    transport = SdkRepositoryTransport { client },
                    dataRootProvider = { dataRoot },
                    appVersion = "0.9.1",
                    appBuild = 42L,
                    io = dispatcher,
                    clock = { 1_766_219_200_000L }
                )
                val exported = repo.exportSanitizedDiagnostics("acct-1")
                assertTrue(exported is ClientResult.Ready)
                val bytes = (exported as ClientResult.Ready).value
                assertTrue(bytes.size <= DiagnosticsExporter.MAX_EXPORT_BYTES)
                val jsonText = bytes.decodeToString()
                val root = Json.parseToJsonElement(jsonText).jsonObject

                assertEquals(DiagnosticsExporter.SCHEMA, root["schema"]?.jsonPrimitive?.content)
                assertEquals("android", root["platform"]?.jsonPrimitive?.content)
                assertEquals("0.9.1", root["app_version"]?.jsonPrimitive?.content)
                assertEquals(42L, root["app_build"]?.jsonPrimitive?.long)
                assertEquals("2025-12-20T08:26:40Z", root["exported_at_utc"]?.jsonPrimitive?.content)
                assertFalse(root["truncated"]!!.jsonPrimitive.boolean)
                assertEquals("android", root["diag_snapshot"]!!.jsonObject["process"]?.jsonPrimitive?.content)

                // Traversal and non-ndjson paths are strictly rejected and never read or emitted.
                val ndjsonFiles = root["ndjson_files"]!!.jsonArray
                assertEquals(2, ndjsonFiles.size)
                assertEquals("diag/client-01.ndjson", ndjsonFiles[0].jsonObject["path"]?.jsonPrimitive?.content)
                assertEquals(2, ndjsonFiles[0].jsonObject["lines"]!!.jsonArray.size)
                assertEquals("diag/client-02.ndjson", ndjsonFiles[1].jsonObject["path"]?.jsonPrimitive?.content)
                assertEquals(1, ndjsonFiles[1].jsonObject["lines"]!!.jsonArray.size)

                for (forbidden in listOf(
                    "TOP_SECRET_ACCOUNT_DB_CONTENT",
                    "OUTSIDE_PARENT_SECRET_CONTENT",
                    "SUBDIR_SECRET_CONTENT",
                    "PLAIN_TXT_SECRET_CONTENT",
                    "../account.db",
                    "diag/../../secret",
                    "diag/sub/x.ndjson",
                    "diag/x.txt",
                    "SENSITIVE_"
                )) {
                    assertFalse("forbidden content leaked: $forbidden", jsonText.contains(forbidden))
                }

                // Allowlisted networking/receive telemetry is preserved.
                val summary = root["account_networking_summary"]!!.jsonObject
                assertEquals("live", summary["networking"]?.jsonPrimitive?.content)
                assertEquals("tcp_tls", summary["active_transport_kind"]?.jsonPrimitive?.content)
                assertEquals("push", summary["session_delivery_mode"]?.jsonPrimitive?.content)
                val receive = summary["networking_snapshot"]!!.jsonObject["receive"]!!.jsonObject
                assertEquals(10L, receive["committed_cursor"]?.jsonPrimitive?.long)
                assertEquals(5L, receive["deliver_frames"]?.jsonPrimitive?.long)
                assertFalse(receive.containsKey("incarnation"))
                assertFalse(summary.containsKey("account_id"))
                assertFalse(summary.containsKey("session_id"))
            } finally {
                client.close()
            }
        }

    @Test fun exportSucceedsWithoutAccountAndTruncatesOldestLinesAtSizeCap() = runTest(timeout = 5.seconds) {
        val dataRoot = temp.newFolder("ramflux-cap")
        val diagDir = File(dataRoot, "diag").apply { mkdirs() }
        File(diagDir, "01-oldest.ndjson").writeText(
            (1..20).joinToString("\n") { idx -> "{\"seq\":$idx,\"pad\":\"${"a".repeat(120)}\"}" } + "\n"
        )
        File(diagDir, "02-newest.ndjson").writeText(
            "{\"seq\":101,\"tag\":\"KEEP_NEWEST_1\"}\n{\"seq\":102,\"tag\":\"KEEP_NEWEST_2\"}\n"
        )

        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame["method"]?.jsonPrimitive?.content.orEmpty()
                when (method) {
                    "diag.snapshot" -> CoreMock.ok(method, buildJsonObject { put("process", "android") })
                    "diag.export" -> CoreMock.ok(
                        method,
                        buildJsonObject {
                            put(
                                "files",
                                buildJsonArray {
                                    add(JsonPrimitive("diag/01-oldest.ndjson"))
                                    add(JsonPrimitive("diag/02-newest.ndjson"))
                                }
                            )
                            put("errors", buildJsonArray {})
                        }
                    )
                    else -> CoreMock.refused(method, "unexpected_$method")
                }
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = (CoreClient.open(abi, dataRoot.absolutePath, "a".repeat(64), dispatcher) as CoreResult.Success).value
        try {
            val cap = 1_200
            val exporter = DiagnosticsExporter(
                transport = SdkRepositoryTransport { client },
                dataRootProvider = { dataRoot },
                appVersion = "0.9.1",
                appBuild = 42L,
                io = dispatcher,
                clock = { 1_766_219_200_000L },
                maxExportBytes = cap
            )
            val exported = exporter.export(account = null)
            assertTrue(exported is ClientResult.Ready)
            val bytes = (exported as ClientResult.Ready).value
            assertTrue("payload ${bytes.size} exceeded cap $cap", bytes.size <= cap)
            val root = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            assertEquals(JsonNull, root["account_networking_summary"])
            assertTrue("truncated flag must be true when oldest lines were dropped", root["truncated"]!!.jsonPrimitive.boolean)
            val serialized = bytes.decodeToString()
            assertTrue("newest log lines must be preserved", serialized.contains("KEEP_NEWEST_2"))
            assertFalse("oldest lines should have been truncated", serialized.contains("\"seq\":1,"))
            assertTrue(
                "account.status must not be called when account is null",
                abi.submitted.none { it["method"]?.jsonPrimitive?.content == "account.status" }
            )
        } finally {
            client.close()
        }
    }

    @Test fun exportFailsClosedWhenDiagSnapshotOrDiagExportFails() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame["method"]?.jsonPrimitive?.content.orEmpty()
                CoreMock.refused(method, "diag_unavailable", status = 12)
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = (CoreClient.open(abi, "/test/diag-fail", "a".repeat(64), dispatcher) as CoreResult.Success).value
        try {
            val repo = DefaultAccountStatusRepository(SdkRepositoryTransport { client }, io = dispatcher)
            val exported = repo.exportSanitizedDiagnostics("acct-1")
            assertTrue("must fail closed rather than emit empty diagnostics", exported is ClientResult.Failed)
        } finally {
            client.close()
        }
    }

    @Test fun pathValidatorRejectsTraversalAndSubdirectoriesAndNonNdjson() {
        assertTrue(DiagnosticsExporter.isValidDiagRelativePath("diag/client-2026.ndjson"))
        assertFalse(DiagnosticsExporter.isValidDiagRelativePath("../account.db"))
        assertFalse(DiagnosticsExporter.isValidDiagRelativePath("diag/../../secret"))
        assertFalse(DiagnosticsExporter.isValidDiagRelativePath("diag/sub/x.ndjson"))
        assertFalse(DiagnosticsExporter.isValidDiagRelativePath("diag/x.txt"))
        assertFalse(DiagnosticsExporter.isValidDiagRelativePath("diag/..ndjson"))
        assertFalse(DiagnosticsExporter.isValidDiagRelativePath("diag/a\\b.ndjson"))
        assertFalse(DiagnosticsExporter.isValidDiagRelativePath("diag/.ndjson"))
        assertFalse(DiagnosticsExporter.isValidDiagRelativePath("other/client.ndjson"))
    }
}
