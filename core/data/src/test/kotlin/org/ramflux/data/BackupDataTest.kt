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
        /** The private record as it is on disk; a relaunched repository reads it back. */
        var unknown: Set<String> = emptySet()
        var writes = 0
        override fun unknownInstalls() = unknown
        override fun rememberUnknownInstalls(jobs: Set<String>) {
            writes++
            unknown = jobs.toSet()
        }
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
            assertEquals(setOf("r1"), files.unknown)
            assertEquals(setOf("r1"), repo.unknownInstalls())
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
            assertEquals(setOf("r1"), files.unknown)
            // A successful cancel (discard, then verify again) removes it.
            abi.completionBody = job("r1", "cancelled", kind = "restore", path = "/private/backups/9.rfbackup")
            assertTrue(relaunched.cancel(null, "r1") is ClientResult.Ready)
            assertTrue(files.unknown.isEmpty())
            assertTrue(relaunched.unknownInstalls().isEmpty())

            // A list read that shows the job installing settles it too.
            abi.completionCode = 16
            relaunched.install(null, "r2", "258036".toCharArray())
            assertEquals(setOf("r2"), files.unknown)
            abi.completionCode = 0
            val installing = job("r2", "installing", kind = "restore", path = "/private/backups/9.rfbackup")["job"]!!
            abi.completionBody = buildJsonObject { put("jobs", JsonArray(listOf(installing))) }
            relaunched.jobs(null)
            assertTrue(files.unknown.isEmpty())
        } finally { client.close() }
    }

    private fun restoreRow(id: String, state: String) = job(id, state, kind = "restore", path = "/private/backups/9.rfbackup")["job"]!!
    private fun FakeAbi.lists(vararg rows: JsonElement) {
        completionBody = buildJsonObject { put("jobs", JsonArray(rows.toList())) }
    }
    private fun FakeAbi.installs() = submitted.count { it["method"]?.jsonPrimitive?.content == "account.restore.install" }
    private suspend fun DefaultBackupRepository.lose(abi: FakeAbi, job: String) {
        abi.completionCode = 16
        assertEquals(ClientOutcome.UNKNOWN, (install(null, job, "258036".toCharArray()) as ClientResult.Failed).problem.outcome)
        abi.completionCode = 0
    }
    private suspend fun DefaultBackupRepository.refusedAsUnknown(job: String) =
        (install(null, job, "481937".toCharArray()) as? ClientResult.Failed)?.problem?.statusName == INSTALL_OUTCOME_UNKNOWN

    // Audit round 3: two unknown outcomes are both kept and refused, survive a relaunch, and settle independently.
    @Test fun twoUnknownInstallsAreBothRefusedAndSettleIndependently() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi()
        val client = (CoreClient.open(abi, "/test/backup-unknown-two", "a".repeat(64)) as CoreResult.Success).value
        try {
            val files = Files()
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            repo.lose(abi, "r1")
            repo.lose(abi, "r2")
            assertEquals("both persisted", setOf("r1", "r2"), files.unknown)
            assertEquals(setOf("r1", "r2"), repo.unknownInstalls())
            val sent = abi.installs()
            assertTrue(repo.refusedAsUnknown("r1"))
            assertTrue(repo.refusedAsUnknown("r2"))
            assertEquals("nothing is sent for either job", sent, abi.installs())

            // A relaunch reads both back and refuses both.
            val relaunched = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            assertEquals(setOf("r1", "r2"), relaunched.unknownInstalls())
            assertTrue(relaunched.refusedAsUnknown("r1"))
            assertTrue(relaunched.refusedAsUnknown("r2"))
            assertEquals(sent, abi.installs())

            // A failed read, an empty read, a read without either row and a read showing both verified settle nothing.
            abi.completionCode = 16
            assertTrue(relaunched.jobs(null) is ClientResult.Failed)
            abi.completionCode = 0
            abi.lists()
            relaunched.jobs(null)
            abi.lists(restoreRow("other", "installing"))
            relaunched.jobs(null)
            abi.lists(restoreRow("r1", "verified"), restoreRow("r2", "verified"))
            relaunched.jobs(null)
            assertEquals(setOf("r1", "r2"), files.unknown)

            // r1 reads installing: only r1 settles.
            abi.lists(restoreRow("r1", "installing"), restoreRow("r2", "verified"))
            relaunched.jobs(null)
            assertEquals(setOf("r2"), files.unknown)
            assertEquals(setOf("r2"), relaunched.unknownInstalls())
            assertTrue("r2 is still refused", relaunched.refusedAsUnknown("r2"))
            assertEquals(sent, abi.installs())

            // A cancel of another job leaves r2; a failed cancel of r2 leaves it; a successful one settles it.
            abi.completionBody = job("other", "cancelled", kind = "restore", path = "/private/backups/9.rfbackup")
            assertTrue(relaunched.cancel(null, "other") is ClientResult.Ready)
            assertEquals(setOf("r2"), files.unknown)
            abi.completionCode = 16
            assertTrue(relaunched.cancel(null, "r2") is ClientResult.Failed)
            abi.completionCode = 0
            assertEquals(setOf("r2"), files.unknown)
            abi.completionBody = job("r2", "cancelled", kind = "restore", path = "/private/backups/9.rfbackup")
            assertTrue(relaunched.cancel(null, "r2") is ClientResult.Ready)
            assertTrue(files.unknown.isEmpty())

            // Done, failed and cancelled reads settle as well.
            for (state in listOf("done", "failed", "cancelled")) {
                relaunched.lose(abi, "s-$state")
                abi.lists(restoreRow("s-$state", state))
                relaunched.jobs(null)
                assertTrue("$state settles", files.unknown.isEmpty())
            }
        } finally { client.close() }
    }

    // Audit round 3: with the record full, a new job is refused before anything is sent and no recorded id is dropped.
    @Test fun aFullUnknownInstallRecordRefusesNewInstallsAndKeepsEveryId() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi()
        val client = (CoreClient.open(abi, "/test/backup-unknown-cap", "a".repeat(64)) as CoreResult.Success).value
        try {
            val files = Files()
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            val ids = (0 until BackupRepository.MAX_UNKNOWN_INSTALLS).map { "j$it" }
            ids.forEach { repo.lose(abi, it) }
            assertEquals(ids.toSet(), files.unknown)
            val sent = abi.submitted.size
            val code = "481937".toCharArray()
            val full = repo.install(null, "new", code) as ClientResult.Failed
            assertEquals(UNKNOWN_INSTALLS_FULL, full.problem.statusName)
            assertTrue(code.all { it == '\u0000' })
            assertEquals(UNKNOWN_INSTALLS_FULL, (repo.install("acct", "new", null) as ClientResult.Failed).problem.statusName)
            assertEquals("nothing is sent", sent, abi.submitted.size)
            assertEquals("every recorded id is kept", ids.toSet(), files.unknown)
            assertTrue("the oldest is still refused", repo.refusedAsUnknown("j0"))

            // One settles: a new job may be installed again.
            abi.lists(restoreRow("j0", "failed"))
            repo.jobs(null)
            abi.completionBody = job("new", "installing", kind = "restore", path = "/private/backups/9.rfbackup")
            assertTrue(repo.install(null, "new", "258036".toCharArray()) is ClientResult.Ready)
            assertEquals(sent + 2, abi.submitted.size)
            assertEquals(ids.drop(1).toSet(), files.unknown)
        } finally { client.close() }
    }

    // The job id is validated before it is sent or recorded: at most 128 characters, no whitespace or control characters.
    @Test fun anInvalidJobIdIsNeitherSentNorRecorded() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply { completionCode = 16 }
        val client = (CoreClient.open(abi, "/test/backup-unknown-ids", "a".repeat(64)) as CoreResult.Success).value
        try {
            val files = Files()
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            for (bad in listOf("", " ", "r1\nr2", "r\u00001", "a".repeat(129))) {
                assertTrue(repo.install(null, bad, "258036".toCharArray()) is ClientResult.Failed)
            }
            assertTrue(abi.submitted.isEmpty())
            assertTrue(files.unknown.isEmpty())
            assertEquals(0, files.writes)
            assertTrue(BackupRepository.validJobId("a".repeat(128)))
        } finally { client.close() }
    }

    // The record on disk: one id per line, written whole and renamed into place, read back bounded and validated.
    @Test fun theUnknownInstallRecordKeepsOneValidIdPerLine() {
        val dir = java.nio.file.Files.createTempDirectory("unknown-install").toFile()
        try {
            val file = java.io.File(dir, "restore-install-unknown")
            val record = UnknownInstallRecord(file)
            assertTrue(record.read().isEmpty())
            record.write(setOf("r1", "r2"))
            assertEquals("r1\nr2\n", file.readText())
            assertFalse("no temporary file is left", java.io.File(dir, "restore-install-unknown.tmp").exists())
            assertEquals(setOf("r1", "r2"), UnknownInstallRecord(file).read())

            // The new record is only ever renamed into place: when its temporary file cannot be written, the old one stays whole.
            val blocked = java.io.File(dir, "restore-install-unknown.tmp").apply { mkdir() }
            record.write(setOf("r9"))
            assertEquals(setOf("r1", "r2"), record.read())
            blocked.delete()

            // A set outside the bounds is never written in part: the record stays as it was.
            record.write(setOf("r1", "bad id"))
            record.write((0..BackupRepository.MAX_UNKNOWN_INSTALLS).map { "j$it" }.toSet())
            assertEquals(setOf("r1", "r2"), record.read())

            // Invalid or duplicate lines are ignored on read; an oversized file is not read.
            file.writeText("r1\n\n" + "a".repeat(129) + "\nr1\n r3 \n")
            assertEquals(setOf("r1", "r3"), record.read())
            file.writeText("x".repeat(BackupRepository.MAX_UNKNOWN_INSTALLS * 129 + 1))
            assertTrue(record.read().isEmpty())

            record.write(emptySet())
            assertFalse("an empty set removes the record", file.exists())
        } finally { dir.deleteRecursively() }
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
