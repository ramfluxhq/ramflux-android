// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk
import org.junit.Assert.*
import org.junit.Test
class TaskMetadataTest {
    @Test fun exactRevisionStepsAndApprovedDisplayFieldsConsumeAndWipeReply() {
        val raw = """{"tasks":[{"task_id":"t","conversation_id":"c","version":18446744073709551615,"title":"Actual","state":"needs_me","requester":"human","assignee":"agent","steps":[{"id":"s","title":"Review","state":"needs_me","needs_me":{"kind":"approval","credential":"never-copy"}}],"result_summary":null,"pending_resolution":null,"stalled_by_assignee":true,"private_key":"never-copy"}],"next_cursor":"opaque"}""".toByteArray()
        val page = (TaskMetadataReader.page(SecretReply(SecretBytes.take(raw))) as CoreResult.Success).value
        assertEquals(ULong.MAX_VALUE, page.rows.single().version)
        assertEquals("approval", page.rows.single().steps.single().intervention)
        assertEquals("opaque", page.cursor); assertTrue(page.rows.single().stalled)
        assertFalse(page.rows.single().toString().contains("never-copy")); assertTrue(raw.all { it == 0.toByte() })
    }
    @Test fun permissionsKeepGrantApprovalAndCompactReceiptAsDifferentShapes() {
        val raw = permissionFixture().toByteArray()
        val rows = (PermissionMetadataReader.read(SecretReply(SecretBytes.take(raw))) as CoreResult.Success).value
        assertEquals(listOf(PermissionDisplayKind.GRANT, PermissionDisplayKind.APPROVAL, PermissionDisplayKind.RECEIPT), rows.map { it.kind })
        assertEquals(ULong.MAX_VALUE, rows.last().openingRevision); assertNull(rows.last().tool)
        assertEquals("task", rows.last().task); assertEquals("executor", rows.last().executor)
        assertEquals(listOf("read"), rows.first().capabilities)
        assertFalse(rows.toString().contains("never-copy")); assertTrue(raw.all { it == 0.toByte() })
    }
    @Test fun malformedMetadataIsNotAnEmptySuccess() {
        val raw = """{"tasks":[{"version":-1}],"next_cursor":null}""".toByteArray()
        assertTrue(TaskMetadataReader.page(SecretReply(SecretBytes.take(raw))) is CoreResult.Failure)
        assertTrue(raw.all { it == 0.toByte() })
        val invalid = permissionFixture().replace("2000000000", "-1").toByteArray()
        assertTrue(PermissionMetadataReader.read(SecretReply(SecretBytes.take(invalid))) is CoreResult.Failure)
    }
    @Test fun prxBridgeApprovalUnwrapsPendingToolWhileOrdinaryServersAndMalformedPayloadsStaySafe() {
        val livePrx = (
            """{"grants":[""" +
                """{"grant_id":"g-prx","state":{"server_id":"ramflux-prx-bridge","tool_name":"prx_pending_approval","tool_scope":"prx_pending_approval","registry_hash":"r","tool_manifest_set_hash":"m","full_delegation":false,"allowed_capabilities":["external_tool_invoke"],"revoked":false,"expires_at":2000000000},"signing_body":{"arguments_hash":"h-g","arguments":{"pending_tool":"shell"}}}""" +
                """],"approvals":[""" +
                """{"approval_id":"a-prx-direct","server_id":"ramflux-prx-bridge","tool_name":"prx_pending_approval","tool_scope":"prx_pending_approval","capability":"external_tool_invoke","confirmation_mode":"remote_app","status":"pending","expires_at":2000000000,"details":{"arguments_hash":"h-1","arguments":{"decision_id":"d1","pending_tool":"shell","arguments_summary":{"pending_tool":"shell","risk":"high"}}}},""" +
                """{"approval_id":"a-prx-summary","server_id":"ramflux-prx-bridge","tool_name":"prx_pending_approval","tool_scope":"prx_pending_approval","capability":"external_tool_invoke","confirmation_mode":"remote_app","status":"pending","expires_at":2000000000,"details":{"arguments_hash":"h-2","arguments":{"pending_tool":42,"arguments_summary":{"pending_tool":"  \u202efilesystem.write\n "}}}},""" +
                """{"approval_id":"a-prx-malformed","server_id":"ramflux-prx-bridge","tool_name":"prx_pending_approval","tool_scope":"prx_pending_approval","capability":"external_tool_invoke","confirmation_mode":"remote_app","status":"pending","expires_at":2000000000,"details":{"arguments_hash":"h-3","arguments":"not-an-object"}},""" +
                """{"approval_id":"a-ordinary","server_id":"qa-local-audit","tool_name":"conversation.list","tool_scope":"read:conversations","capability":"conversation.read","confirmation_mode":"attended_local","status":"pending","expires_at":2000000000,"details":{"arguments_hash":"h-4","arguments":{"pending_tool":"ignored-for-non-bridge"}}}""" +
                """]}"""
            ).toByteArray()
        val rows = (PermissionMetadataReader.read(SecretReply(SecretBytes.take(livePrx))) as CoreResult.Success).value
        assertTrue(livePrx.all { it == 0.toByte() })

        val prxGrant = rows.single { it.reference == "g-prx" }
        assertEquals("shell", prxGrant.tool)
        assertNull(prxGrant.server)
        assertNull(prxGrant.scope)

        // Positive control 1: direct details.arguments.pending_tool unwraps cleanly without leaking bridge identifiers.
        val direct = rows.single { it.reference == "a-prx-direct" }
        assertEquals("shell", direct.tool)
        assertNull(direct.server)
        assertNull(direct.scope)
        assertEquals("remote_app", direct.confirmation)

        // Positive control 2: malformed primary pending_tool falls back to arguments_summary.pending_tool and strips bidi/controls.
        val summary = rows.single { it.reference == "a-prx-summary" }
        assertEquals("filesystem.write", summary.tool)
        assertNull(summary.server)
        assertNull(summary.scope)

        // Negative control 1: missing/malformed details.arguments falls back safely with no crash and no sentinel leak.
        val malformed = rows.single { it.reference == "a-prx-malformed" }
        assertNull(malformed.tool)
        assertNull(malformed.server)
        assertNull(malformed.scope)

        // Negative control 2: ordinary non-bridge MCP server is preserved verbatim.
        val ordinary = rows.single { it.reference == "a-ordinary" }
        assertEquals("qa-local-audit", ordinary.server)
        assertEquals("conversation.list", ordinary.tool)
        assertEquals("read:conversations", ordinary.scope)
    }
    private fun permissionFixture() = """{"grants":[{"grant_id":"g","state":{"server_id":"server","tool_name":"tool","tool_scope":"scope","registry_hash":"registry","tool_manifest_set_hash":"manifest","full_delegation":false,"allowed_capabilities":["read"],"revoked":false,"expires_at":2000000000},"signing_body":{"arguments_hash":"hash","credential":"never-copy"}}],"approvals":[{"approval_id":"a","server_id":"server","tool_name":"tool","capability":"send","status":"pending","expires_at":2000000000,"details":{"arguments_hash":"hash"}},{"approval_id":"r","decision_id":"d","grant_id":"g","status":"approved","delivery_state":"submitted","reason_code":null,"expires_at":2000000000,"task_binding":{"conversation_id":"c","task_id":"task","step_id":"step","opening_revision":18446744073709551615,"requester":"human","assignee":"agent","executor_device_id":"executor"}}]}"""
}
