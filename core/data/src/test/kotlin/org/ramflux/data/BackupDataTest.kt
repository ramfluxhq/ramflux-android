// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
        /** The private record as it is on disk (job id to set-time); a relaunched repository reads it back. */
        @Volatile var unknown: Map<String, Long> = emptyMap()
        @Volatile var writes = 0
        val ids: Set<String> get() = unknown.keys
        override fun unknownInstalls() = unknown
        override fun rememberUnknownInstalls(marks: Map<String, Long>) {
            writes++
            unknown = marks.toMap()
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
            assertEquals(setOf("r1"), files.ids)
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
            assertEquals(setOf("r1"), files.ids)
            // A successful cancel (discard, then verify again) removes it.
            abi.completionBody = job("r1", "cancelled", kind = "restore", path = "/private/backups/9.rfbackup")
            assertTrue(relaunched.cancel(null, "r1") is ClientResult.Ready)
            assertTrue(files.unknown.isEmpty())
            assertTrue(relaunched.unknownInstalls().isEmpty())

            // A list read that shows the job installing settles it too.
            abi.completionCode = 16
            relaunched.install(null, "r2", "258036".toCharArray())
            assertEquals(setOf("r2"), files.ids)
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
            assertEquals("both persisted", setOf("r1", "r2"), files.ids)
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
            assertEquals(setOf("r1", "r2"), files.ids)

            // r1 reads installing: only r1 settles.
            abi.lists(restoreRow("r1", "installing"), restoreRow("r2", "verified"))
            relaunched.jobs(null)
            assertEquals(setOf("r2"), files.ids)
            assertEquals(setOf("r2"), relaunched.unknownInstalls())
            assertTrue("r2 is still refused", relaunched.refusedAsUnknown("r2"))
            assertEquals(sent, abi.installs())

            // A cancel of another job leaves r2; a failed cancel of r2 leaves it; a successful one settles it.
            abi.completionBody = job("other", "cancelled", kind = "restore", path = "/private/backups/9.rfbackup")
            assertTrue(relaunched.cancel(null, "other") is ClientResult.Ready)
            assertEquals(setOf("r2"), files.ids)
            abi.completionCode = 16
            assertTrue(relaunched.cancel(null, "r2") is ClientResult.Failed)
            abi.completionCode = 0
            assertEquals(setOf("r2"), files.ids)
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
            assertEquals(ids.toSet(), files.ids)
            val sent = abi.submitted.size
            val code = "481937".toCharArray()
            val full = repo.install(null, "new", code) as ClientResult.Failed
            assertEquals(UNKNOWN_INSTALLS_FULL, full.problem.statusName)
            assertTrue(code.all { it == '\u0000' })
            assertEquals(UNKNOWN_INSTALLS_FULL, (repo.install("acct", "new", null) as ClientResult.Failed).problem.statusName)
            assertEquals("nothing is sent", sent, abi.submitted.size)
            assertEquals("every recorded id is kept", ids.toSet(), files.ids)
            assertTrue("the oldest is still refused", repo.refusedAsUnknown("j0"))

            // One settles: a new job may be installed again.
            abi.lists(restoreRow("j0", "failed"))
            repo.jobs(null)
            abi.completionBody = job("new", "installing", kind = "restore", path = "/private/backups/9.rfbackup")
            assertTrue(repo.install(null, "new", "258036".toCharArray()) is ClientResult.Ready)
            assertEquals(sent + 2, abi.submitted.size)
            assertEquals(ids.drop(1).toSet(), files.ids)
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

    // The record on disk: one mark per line (id, tab, set-time), written whole and renamed into place, read back bounded and
    // validated.
    @Test fun theUnknownInstallRecordKeepsOneValidMarkPerLine() {
        val dir = java.nio.file.Files.createTempDirectory("unknown-install").toFile()
        try {
            val file = java.io.File(dir, "restore-install-unknown")
            val record = UnknownInstallRecord(file)
            assertTrue(record.read().isEmpty())
            val marks = mapOf("r1" to 1_700_000_000L, "r2" to 1_700_000_060L)
            record.write(marks)
            assertEquals("r1\t1700000000\nr2\t1700000060\n", file.readText())
            assertFalse("no temporary file is left", java.io.File(dir, "restore-install-unknown.tmp").exists())
            assertEquals("the set-times survive a reload", marks, UnknownInstallRecord(file).read())

            // The new record is only ever renamed into place: when its temporary file cannot be written, the old one stays whole.
            val blocked = java.io.File(dir, "restore-install-unknown.tmp").apply { mkdir() }
            record.write(mapOf("r9" to 1L))
            assertEquals(marks, record.read())
            blocked.delete()

            // A set outside the bounds is never written in part: the record stays as it was.
            record.write(mapOf("r1" to 1L, "bad id" to 1L))
            record.write(mapOf("r1" to 1L, "r\u00e9" to 1L))
            record.write(mapOf("r1" to -1L))
            record.write((0..BackupRepository.MAX_UNKNOWN_INSTALLS).associate { "j$it" to 1L })
            assertEquals(marks, record.read())

            // Invalid or duplicate lines are ignored on read (the first mark of an id wins); an oversized file is not read.
            file.writeText(
                "r1\t5\n\nr2\n" + "a".repeat(129) + "\t5\nr1\t6\n r3\t7 \nr4\t-1\nr5\tx\nr6\t" + "9".repeat(20) +
                    "\nr7\t9223372036854775808\nr8\t1\t2\nr\u00e9\t5\nr 9\t5\n"
            )
            assertEquals(mapOf("r1" to 5L, "r3" to 7L), record.read())
            file.writeText("x".repeat(BackupRepository.MAX_UNKNOWN_INSTALLS * (128 + 1 + 19 + 1) + 1))
            assertTrue(record.read().isEmpty())

            record.write(emptyMap())
            assertFalse("an empty set removes the record", file.exists())
        } finally { dir.deleteRecursively() }
    }

    // Audit round 4 (S2): job ids are printable ASCII, so characters are bytes and the record's byte bound is exact.
    @Test fun jobIdsArePrintableAsciiSoTheLargestRecordFitsItsByteBound() = runTest(timeout = 5.seconds) {
        for (bad in listOf("r\u00e91", "\u4e2d\u6587", "r\u00a01", "r\t1", "\uD83D\uDE00")) {
            assertFalse(bad, BackupRepository.validJobId(bad))
        }
        assertTrue(BackupRepository.validJobId("!" + "~".repeat(127)))
        val abi = FakeAbi().apply { completionCode = 16 }
        val client = (CoreClient.open(abi, "/test/backup-ascii-ids", "a".repeat(64)) as CoreResult.Success).value
        try {
            val files = Files()
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            val code = "258036".toCharArray()
            val refused = repo.install(null, "r\u00e91", code) as ClientResult.Failed
            assertEquals(ClientOutcome.NONE, refused.problem.outcome)
            assertNull("an invalid id is refused as invalid", refused.problem.statusName)
            assertTrue(code.all { it == '\u0000' })
            assertTrue("nothing is sent", abi.submitted.isEmpty())
            assertTrue(files.unknown.isEmpty())
        } finally { client.close() }

        val dir = java.nio.file.Files.createTempDirectory("unknown-install-ascii").toFile()
        try {
            val file = java.io.File(dir, "restore-install-unknown")
            val longest = (0 until BackupRepository.MAX_UNKNOWN_INSTALLS)
                .associate { i -> ('!' + i).toString() + "~".repeat(BackupRepository.MAX_JOB_ID - 1) to Long.MAX_VALUE }
            UnknownInstallRecord(file).write(longest)
            assertEquals(BackupRepository.MAX_UNKNOWN_INSTALLS * (128 + 1 + 19 + 1L), file.length())
            assertEquals("all sixteen read back", longest, UnknownInstallRecord(file).read())
        } finally { dir.deleteRecursively() }
    }

    // Audit round 4 (S1): two concurrent installs of one job, the first reply lost, send exactly one request.
    @Test fun concurrentInstallsOfOneJobSendOnce() = runTest(timeout = 10.seconds) {
        val abi = FakeAbi().apply { completionCode = 16; onSubmitted = { Thread.sleep(300) } }
        val client = (CoreClient.open(abi, "/test/backup-install-lock", "a".repeat(64)) as CoreResult.Success).value
        try {
            val files = Files()
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            val results = withContext(Dispatchers.Default) {
                val a = async { repo.install(null, "r1", "258036".toCharArray()) }
                val b = async { repo.install(null, "r1", "481937".toCharArray()) }
                awaitAll(a, b)
            }
            assertEquals("one install is sent", 1, abi.installs())
            assertEquals(1, results.count { (it as? ClientResult.Failed)?.problem?.outcome == ClientOutcome.UNKNOWN })
            assertEquals(1, results.count { (it as? ClientResult.Failed)?.problem?.statusName == INSTALL_OUTCOME_UNKNOWN })
            assertEquals(setOf("r1"), files.ids)
        } finally { client.close() }
    }

    // Audit round 4 (must-fix): the install's waiter is cancelled after the send (the view model cleared mid-install). An
    // admitted call is neither stopped nor rolled back by cancellation, so the outcome is unknown and the job is recorded.
    @Test fun aCancelledInstallWaiterAfterTheSendIsRecordedAndRefusedAfterARelaunch() = runTest(timeout = 10.seconds) {
        val abi = FakeAbi().apply { pendingRequests = true }
        val sent = CompletableDeferred<Unit>()
        abi.onSubmitted = { if (it["method"]?.jsonPrimitive?.content == "account.restore.install") sent.complete(Unit) }
        val client = (CoreClient.open(abi, "/test/backup-install-cancel", "a".repeat(64)) as CoreResult.Success).value
        try {
            val files = Files()
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            val code = "258036".toCharArray()
            withContext(Dispatchers.Default) {
                val waiter = launch { repo.install(null, "r1", code) }
                sent.await()
                waiter.cancelAndJoin()
            }
            assertEquals("recorded after a cancelled waiter", setOf("r1"), repo.unknownInstalls())
            assertEquals("and on disk", setOf("r1"), files.ids)
            assertTrue("the code is wiped", code.all { it == '\u0000' })
            val installs = abi.installs()
            val relaunched = DefaultBackupRepository(SdkRepositoryTransport { client }, files)
            assertTrue(relaunched.refusedAsUnknown("r1"))
            assertEquals("nothing more is sent", installs, abi.installs())
        } finally { client.close() }
    }

    /** Sends through [inner], then fails on the install reply as a decoder would, after the request went out. */
    private class FailsAfterInstallSend(private val inner: RepositoryTransport) : RepositoryTransport by inner {
        override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
            val reply = inner.executeSecret(request)
            if (request.method != "account.restore.install") return reply
            (reply as? CoreResult.Success)?.value?.close()
            throw IllegalStateException("reply could not be read")
        }
    }

    // Any exception after the send (not only cancellation) leaves the outcome unknown: the job is recorded and the exception
    // propagates.
    @Test fun anExceptionAfterTheInstallSendIsRecordedAndPropagates() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply { completionBody = job("r1", "installing", kind = "restore", path = "/private/backups/9.rfbackup") }
        val client = (CoreClient.open(abi, "/test/backup-install-throws", "a".repeat(64)) as CoreResult.Success).value
        try {
            val files = Files()
            val repo = DefaultBackupRepository(FailsAfterInstallSend(SdkRepositoryTransport { client }), files)
            val code = "258036".toCharArray()
            val thrown = runCatching { repo.install(null, "r1", code) }.exceptionOrNull()
            assertTrue("the exception propagates: $thrown", thrown is IllegalStateException)
            assertEquals(1, abi.installs())
            assertEquals(setOf("r1"), files.ids)
            assertTrue(code.all { it == '\u0000' })
            assertTrue(repo.refusedAsUnknown("r1"))
            assertEquals(1, abi.installs())
        } finally { client.close() }
    }

    // Shared rule 7 expiry: a mark clears once the core's staging window has ended (35 minutes after it was set); a younger
    // mark still refuses, and the set-time survives a relaunch.
    @Test fun anUnknownInstallMarkClearsWhenItsLifetimeEnds() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi()
        val client = (CoreClient.open(abi, "/test/backup-unknown-expiry", "a".repeat(64)) as CoreResult.Success).value
        try {
            val start = 1_700_000_000L
            var now = start
            val files = Files()
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files) { now }
            repo.lose(abi, "r1")
            assertEquals(mapOf("r1" to start), files.unknown)

            // A relaunch keeps the original set-time, not the time of the reload.
            now = start + 600
            repo.lose(abi, "r2")
            val relaunched = DefaultBackupRepository(SdkRepositoryTransport { client }, files) { now }
            assertEquals(setOf("r1", "r2"), relaunched.unknownInstalls())
            assertEquals(mapOf("r1" to start, "r2" to start + 600), files.unknown)

            // One second before the end of r1's lifetime both still refuse, and a list read that shows r1 verified keeps it.
            now = start + BackupRepository.UNKNOWN_INSTALL_LIFETIME_SECONDS - 1
            val sent = abi.installs()
            assertTrue(relaunched.refusedAsUnknown("r1"))
            assertTrue(relaunched.refusedAsUnknown("r2"))
            abi.lists(restoreRow("r1", "verified"))
            relaunched.jobs(null)
            assertEquals(setOf("r1", "r2"), files.ids)
            assertEquals(sent, abi.installs())

            // At the end of its lifetime r1 clears on a list read (its row missing); r2, younger, stays and still refuses.
            now += 1
            abi.lists()
            relaunched.jobs(null)
            assertEquals(mapOf("r2" to start + 600), files.unknown)
            assertTrue(relaunched.refusedAsUnknown("r2"))
            assertEquals(sent, abi.installs())

            // A relaunch at the end of r2's lifetime drops it on the first read of the record.
            now = start + 600 + BackupRepository.UNKNOWN_INSTALL_LIFETIME_SECONDS
            val later = DefaultBackupRepository(SdkRepositoryTransport { client }, files) { now }
            assertTrue(later.unknownInstalls().isEmpty())
            assertTrue(files.unknown.isEmpty())
            abi.completionBody = job("r2", "failed", kind = "restore", path = "/private/backups/9.rfbackup")
            assertTrue("an expired job is no longer refused by the client", later.install(null, "r2", "258036".toCharArray()) is ClientResult.Ready)
            assertEquals(sent + 1, abi.installs())
        } finally { client.close() }
    }

    // A set-time in the future (a clock that moved back) counts as now, and is stored as now, so it cannot keep a mark longer.
    @Test fun aFutureSetTimeCountsAsNow() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi()
        val client = (CoreClient.open(abi, "/test/backup-unknown-future", "a".repeat(64)) as CoreResult.Success).value
        try {
            val start = 1_700_000_000L
            var now = start
            val files = Files().apply { unknown = mapOf("r1" to start + 365L * 86_400, "r2" to start - 60) }
            val repo = DefaultBackupRepository(SdkRepositoryTransport { client }, files) { now }
            assertEquals(setOf("r1", "r2"), repo.unknownInstalls())
            assertEquals(mapOf("r1" to start, "r2" to start - 60), files.unknown)
            assertTrue(repo.refusedAsUnknown("r1"))
            assertTrue(abi.submitted.isEmpty())

            now = start + BackupRepository.UNKNOWN_INSTALL_LIFETIME_SECONDS - 60
            assertEquals(setOf("r1"), repo.unknownInstalls())
            now += 59
            assertEquals(setOf("r1"), repo.unknownInstalls())
            now += 1
            assertTrue(repo.unknownInstalls().isEmpty())
            assertTrue(files.unknown.isEmpty())

            // The clock moves back after a mark was set: the mark counts from the earlier time from then on.
            now = start + 10_000
            repo.lose(abi, "r3")
            now = start
            assertEquals(setOf("r3"), repo.unknownInstalls())
            assertEquals(mapOf("r3" to start), files.unknown)
            now = start + BackupRepository.UNKNOWN_INSTALL_LIFETIME_SECONDS
            assertTrue(repo.unknownInstalls().isEmpty())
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
