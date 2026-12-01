// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.data

import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.ramflux.sdk.*

class BackupDataTest {
    private class Files : BackupFileStore {
        val deleted = mutableListOf<String>()
        var next = 0
        override fun newArchivePath() = "/private/backups/${next++}.rfbackup"
        override suspend fun copyOut(path: String, destination: Uri) = true
        override suspend fun copyIn(source: Uri, limit: Long): ImportCopy = ImportCopy.Failed
        override fun delete(path: String) { deleted += path }
        override fun owns(path: String) = path.startsWith("/private/backups/")
        override fun holds(path: String) = owns(path) && path !in deleted
        var unknown: String? = null
        override fun unknownInstall() = unknown
        override fun rememberUnknownInstall(job: String?) { unknown = job }
    }
    private fun job(id: String, state: String, kind: String = "backup", path: String = "/private/backups/0.rfbackup", extra: String = "") = Json.parseToJsonElement(
        """{"job":{"job_id":"$id","kind":"$kind","state":"$state","seq":3,"path":"$path","created_at":1700000000,"progress":{"category":"messages","items_done":4,"items_total":10,"bytes_done":400,"bytes_total":null}$extra}}"""
    ).jsonObject

    @Test fun createWritesToPrivateStorageWithTheArchivePassphraseAndFailuresLeaveNothing() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply { completionBody = job("j1", "preparing") }
        val client = (CoreClient.open(abi, "/test/backup-create", "a".repeat(64)) as CoreResult.Success).value
        try {
            val files = Files()
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            val short = "too short".toCharArray()
            assertEquals(PASSPHRASE_TOO_SHORT, (repo.create("account", short) as ClientResult.Failed).problem.statusName)
            assertTrue(short.all { it == '\u0000' })
            // Fourteen scalars in 28 UTF-16 units: still too short, as the SDK counts.
            val emoji = "\uD83D\uDE00".repeat(14).toCharArray()
            assertEquals(PASSPHRASE_TOO_SHORT, (repo.create("account", emoji) as ClientResult.Failed).problem.statusName)
            assertTrue(abi.submitted.isEmpty())
            val secret = "a long archive passphrase".toCharArray()
            val created = (repo.create("account", secret) as ClientResult.Ready).value
            assertTrue(secret.all { it == '\u0000' })
            assertEquals(BackupJobState.PREPARING, created.state)
            assertEquals(4L, created.itemsDone)
            val sent = abi.submitted.single()
            assertEquals("account.backup.create", sent["method"]?.jsonPrimitive?.content)
            assertEquals("/private/backups/0.rfbackup", sent["body"]!!.jsonObject["output_path"]?.jsonPrimitive?.content)
            assertEquals("a long archive passphrase", sent["body"]!!.jsonObject["passphrase"]?.jsonPrimitive?.content)
            abi.completionBody = buildJsonObject { put("unexpected", true) }
            assertTrue(repo.create("account", "another long passphrase".toCharArray()) is ClientResult.Failed)
            assertEquals(listOf("/private/backups/1.rfbackup"), files.deleted)
        } finally { client.close() }
    }

    @Test fun jobsVerifyInstallAndCancelFollowTheSdkWithAndWithoutAnAccount() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            completionBody = Json.parseToJsonElement("""{"jobs":[${job("old", "done")["job"]},${job("new", "writing").let { it["job"]!!.jsonObject + ("created_at" to JsonPrimitive(1800000000)) }.let(::JsonObject)}]}""").jsonObject
        }
        val client = (CoreClient.open(abi, "/test/backup-jobs", "a".repeat(64)) as CoreResult.Success).value
        try {
            val files = Files()
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            assertEquals(listOf("new", "old"), (repo.jobs(null) as ClientResult.Ready).value.map { it.id })
            assertNull("a fresh install has no account", abi.submitted.last()["account_id"]?.takeIf { it !is JsonNull })

            // The verify reply is the job still verifying, without a preview; the list later carries the verified row.
            abi.completionBody = job("r1", "verifying", kind = "restore", path = "/private/backups/9.rfbackup")
            val checking = (repo.verify(null, "/private/backups/9.rfbackup", "a long archive passphrase".toCharArray()) as ClientResult.Ready).value
            assertEquals(BackupJobState.VERIFYING, checking.state)
            assertNull(checking.archive)
            assertEquals("/private/backups/9.rfbackup", abi.submitted.last()["body"]!!.jsonObject["input_path"]?.jsonPrimitive?.content)
            val preview = ""","counts":{"contacts":3,"conversations":2,"messages":40,"groups":1,"surfaces":0,"tasks":0,""" +
                """"attachments":5,"attachment_bytes":9000},"archive":{"local_account_id":"acct","account_label":"Lin",""" +
                """"created_at":1700000000,"merge":false}"""
            val row = job("r1", "verified", kind = "restore", path = "/private/backups/9.rfbackup", extra = preview)["job"]!!
            abi.completionBody = buildJsonObject { put("jobs", JsonArray(listOf(row))) }
            val verified = (repo.jobs(null) as ClientResult.Ready).value.single()
            assertEquals(BackupJobState.VERIFIED, verified.state)
            assertEquals(BackupArchive("acct", "Lin", 1700000000, false), verified.archive)
            assertEquals(BackupCounts(3, 2, 40, 1, 5, 9000), verified.counts)

            val trivial = "123456".toCharArray()
            assertEquals("trivial_code", (repo.install(null, "r1", trivial) as ClientResult.Failed).problem.statusName)
            assertTrue(trivial.all { it == '\u0000' })
            abi.completionBody = job("r1", "installing", kind = "restore", path = "/private/backups/9.rfbackup")
            assertEquals(BackupJobState.INSTALLING, (repo.install(null, "r1", "258036".toCharArray()) as ClientResult.Ready).value.state)
            assertEquals("258036", abi.submitted.last()["body"]!!.jsonObject["passphrase"]?.jsonPrimitive?.content)
            assertTrue((repo.install("acct", "r1", null) as ClientResult.Ready).value.state == BackupJobState.INSTALLING)
            assertFalse("a merge sends no code", abi.submitted.last()["body"]!!.jsonObject.containsKey("passphrase"))
            assertNull("a merge install carries no account header", abi.submitted.last()["account_id"]?.takeIf { it !is JsonNull })

            abi.completionBody = job("r2", "verified", kind = "restore", path = "/private/backups/10.rfbackup",
                extra = ""","archive":{"local_account_id":"acct","account_label":"Lin","created_at":1700000000,"merge":true}""")
            assertTrue(repo.verify("acct", "/private/backups/10.rfbackup", "a long archive passphrase".toCharArray()) is ClientResult.Ready)
            assertNull("restore verify never carries the active account header", abi.submitted.last()["account_id"]?.takeIf { it !is JsonNull })

            abi.completionBody = job("r1", "done", kind = "restore", path = "/private/backups/9.rfbackup",
                extra = ""","installed_account":{"local_account_id":"acct","networking":"networking_pending"}""")
            val done = (repo.install(null, "r1", "258036".toCharArray()) as ClientResult.Ready).value
            assertEquals("acct", done.installedAccount)
            assertTrue("networking_pending is reported as such", done.networkingPending)

            abi.completionBody = job("r1", "cancelled", kind = "restore", path = "/private/backups/9.rfbackup")
            assertEquals(BackupJobState.CANCELLED, (repo.cancel(null, "r1") as ClientResult.Ready).value.state)
            repo.discard("r1")
            assertEquals(listOf("/private/backups/9.rfbackup"), files.deleted)
            repo.discard("/etc/hosts")
            assertEquals("never deletes outside the private store", 1, files.deleted.size)
        } finally { client.close() }
    }

    @Test fun aFinishedBackupOffersItsFileOnlyWhileThePrivateCopyIsStillThere() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply { completionBody = buildJsonObject { put("jobs", JsonArray(listOf(job("b1", "done")["job"]!!))) } }
        val client = (CoreClient.open(abi, "/test/backup-held", "a".repeat(64)) as CoreResult.Success).value
        try {
            val files = Files()
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            assertTrue("a done backup with its private file is held", (repo.jobs("account") as ClientResult.Ready).value.single().archiveHeld)
            repo.discard("b1")
            assertEquals(listOf("/private/backups/0.rfbackup"), files.deleted)
            assertFalse("once discarded it is no longer offered", (repo.jobs("account") as ClientResult.Ready).value.single().archiveHeld)
            abi.completionBody = buildJsonObject { put("jobs", JsonArray(listOf(job("b2", "writing", path = "/private/backups/7.rfbackup")["job"]!!))) }
            assertFalse("only a finished backup is held", (repo.jobs("account") as ClientResult.Ready).value.single().archiveHeld)
        } finally { client.close() }
    }

    // Glossary rule 7: an unknown install outcome is recorded on disk and that job is never installed again; the record is
    // settled by a list read that shows the job moved on, or by a successful cancel.
    @Test fun anUnknownInstallOutcomeIsRecordedAndRefusesEveryFurtherInstallOfThatJob() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi()
        val client = (CoreClient.open(abi, "/test/backup-unknown", "a".repeat(64)) as CoreResult.Success).value
        try {
            val files = Files()
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            abi.completionCode = 16
            val lost = repo.install(null, "r1", "258036".toCharArray())
            assertEquals(ClientOutcome.UNKNOWN, (lost as ClientResult.Failed).problem.outcome)
            assertEquals("r1", files.unknown)
            assertEquals("r1", repo.unknownInstall())
            abi.completionCode = 0
            val sent = abi.submitted.size
            val code = "481937".toCharArray()
            assertEquals(INSTALL_OUTCOME_UNKNOWN, (repo.install(null, "r1", code) as ClientResult.Failed).problem.statusName)
            assertEquals(INSTALL_OUTCOME_UNKNOWN, (repo.install("acct", "r1", null) as ClientResult.Failed).problem.statusName)
            assertEquals("nothing is sent for that job", sent, abi.submitted.size)
            assertTrue(code.all { it == '\u0000' })
            // A relaunch reads the record from disk and still refuses.
            val relaunched = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            assertEquals(INSTALL_OUTCOME_UNKNOWN, (relaunched.install(null, "r1", "258036".toCharArray()) as ClientResult.Failed).problem.statusName)
            assertEquals(sent, abi.submitted.size)

            // A list that still reads it verified (or leaves it out) settles nothing.
            val verified = job("r1", "verified", kind = "restore", path = "/private/backups/9.rfbackup")["job"]!!
            abi.completionBody = buildJsonObject { put("jobs", JsonArray(listOf(verified))) }
            relaunched.jobs(null)
            abi.completionBody = buildJsonObject { put("jobs", JsonArray(emptyList())) }
            relaunched.jobs(null)
            assertEquals("r1", files.unknown)
            // A successful cancel (discard, then verify again) removes it.
            abi.completionBody = job("r1", "cancelled", kind = "restore", path = "/private/backups/9.rfbackup")
            assertTrue(relaunched.cancel(null, "r1") is ClientResult.Ready)
            assertNull(files.unknown)
            assertNull(relaunched.unknownInstall())

            // A list read that shows the job installing settles it too.
            abi.completionCode = 16
            repo.install(null, "r2", "258036".toCharArray())
            assertEquals("r2", files.unknown)
            abi.completionCode = 0
            val installing = job("r2", "installing", kind = "restore", path = "/private/backups/9.rfbackup")["job"]!!
            abi.completionBody = buildJsonObject { put("jobs", JsonArray(listOf(installing))) }
            repo.jobs(null)
            assertNull(files.unknown)
        } finally { client.close() }
    }

    @Test fun boundedCopyRefusesMoreThanTheLimitWithoutWritingPastIt() {
        val out = ByteArrayOutputStream()
        assertEquals(10L, copyBounded(ByteArrayInputStream(ByteArray(10)), out, 10))
        val over = ByteArrayOutputStream()
        assertNull(copyBounded(ByteArrayInputStream(ByteArray(200_000)), over, 100_000))
        assertTrue(over.size() <= 100_000)
        assertEquals(256L * 1024 * 1024, BackupRepository.MAX_IMPORT_BYTES)
    }
}
