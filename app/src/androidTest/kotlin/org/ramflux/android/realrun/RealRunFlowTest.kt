// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.realrun

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assume.assumeTrue
import org.junit.AssumptionViolatedException
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import org.ramflux.android.RealRunProbe

/**
 * The opt-in real run of the beta flows against the local node (scripts/realrun.sh). Skipped unless the
 * instrumentation argument `rf_realrun=1` is given, and in no CI task's class list. Each flow records RUNNING when it
 * starts and then PASS, FAIL, BLOCKED or NOT RUN with the control server, which writes the flow table. The JUnit
 * result agrees with the table: a FAIL fails the test, BLOCKED and NOT RUN mark it skipped, PASS passes; later flows
 * of the invocation still run. A flow left RUNNING (the process died) is turned into FAIL by the script.
 *
 * The script runs the flows in several invocations (each under ten minutes); every invocation starts the app
 * process afresh, so the first flow of a later invocation also proves a cold start. The account code is generated
 * by flow 01 and kept encrypted on the phone ([RunCode]); the recovery words are read from the realrun-only probe.
 * Neither is sent to the control server or logged, and no screenshot is taken while recovery words are shown.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class RealRunFlowTest {
    private val args = RealRunArgs.current()
    private lateinit var control: PeerControl
    private lateinit var ui: Ui

    @Before fun setUp() {
        assumeTrue("real run not requested (rf_realrun=1)", args.enabled)
        control = PeerControl(args.control)
        ui = Ui(control)
        // Marks each flow under the app's debug trace tag, so app-logcat.txt lines can be placed. Logged directly: the
        // suite's classes may not share the app's installed trace sink.
        android.util.Log.w("ramflux.abi", "realrun.flow.start")
    }

    private fun flow(id: String, needsAccount: Boolean = true, block: () -> String) {
        if (needsAccount && !accountReady) {
            control.result(id, "BLOCKED", NO_ACCOUNT)
            throw AssumptionViolatedException("flow $id: BLOCKED: $NO_ACCOUNT")
        }
        val first = flowsInProcess++ == 0
        coldProcess = first
        control.result(id, "RUNNING", "started")
        val (status, detail) = try {
            "PASS" to block()
        } catch (stop: FlowStop) {
            evidence("$id-stop")
            stop.status to stop.message.orEmpty()
        } catch (error: Throwable) {
            evidence("$id-error")
            "FAIL" to "${error.javaClass.simpleName}: ${error.message.orEmpty().take(600)}; ${runCatching { ui.screen() }.getOrDefault("")}"
        }
        control.result(id, status, detail)
        when (status) {
            "PASS" -> Unit
            "FAIL" -> throw AssertionError("flow $id: FAIL: ${detail.take(1500)}")
            else -> throw AssumptionViolatedException("flow $id: $status: ${detail.take(1500)}")
        }
    }

    /** A screenshot and a UI dump of the moment a flow stopped (neither while recovery words are shown). */
    private fun evidence(name: String) {
        if (secretScreen) return
        ui.shot(name)
        ui.dump(name)
    }

    private fun fail(message: String): Nothing = throw FlowStop("FAIL", message)

    private fun blocked(message: String): Nothing = throw FlowStop("BLOCKED", message)

    /** Whether this build can add members to a group and post in it (batch GROUP-MLS-UI); flow 09 stops before them otherwise. */
    private val mlsGroupMembers = false

    // Flow 1: custom node, account, recovery phrase, word check, account code, completion networking.

    /**
     * The onboarding path shared by f01 and f22 on a fresh install: launch, node review and confirm, to the display-name
     * form. [existing] is called when the app already holds an account.
     */
    private fun onboardToDisplayName(existing: () -> Nothing) {
        if (!control.health()) blocked("peer control at ${args.control} is not reachable from the phone (adb reverse)")
        ui.launch()
        ui.shot("01-start")
        when (ui.first("startup-gateway", "startup-welcome", "startup-unlock", "shell-tabs", timeout = Ui.LONG)) {
            "startup-gateway" -> ui.tap("startup-change-node")
            "startup-welcome" -> ui.tap("startup-link")
            null -> fail("the app showed no startup screen: ${ui.screen()}")
            else -> existing()
        }
        ui.tap("connect")
        ui.tap("add-node")
        ui.type("node-address", args.nodeOrigin)
        // The node is plain http on the LAN: it is accepted only with an operator key, entered under Details.
        ui.tap("address-details-toggle")
        ui.need("operator-key", Ui.SHORT, "operator key field under Details")
        // The field sits below the address inside the scrolling body, under the footer and the keyboard until scrolled to.
        // The tag is in the tree while the field is still clipped, so scroll first, then check the field's bounds are on screen.
        repeat(3) {
            ui.device.findObject(androidx.test.uiautomator.By.res("onboarding-body"))
                ?.let { runCatching { it.scroll(androidx.test.uiautomator.Direction.DOWN, 0.8f) } }
            ui.device.waitForIdle()
        }
        ui.type("operator-key", args.operatorKey)
        ui.need("operator-key", Ui.SHORT, "operator key field after typing")
        ui.shot("01-address")
        ui.tap("review-address")
        ui.tap("verify-origin")
        // The first node step: discovery over HTTP from the phone. A node this install pinned already (an account was removed
        // from it earlier) is offered with "use" instead of "trust".
        val reached = ui.first("confirm-node", "use-trusted-node", "review-address", timeout = Ui.LONG)
        if (reached != "confirm-node" && reached != "use-trusted-node") {
            ui.shot("01-node-unreachable")
            blocked("node discovery at ${args.nodeOrigin} failed from the phone: ${ui.screen()}")
        }
        // The trust page shows the address and a status line; the full fingerprint is under its Details disclosure.
        // The key came from the operator key typed on the address page, so the line is the operator-key one
        val trustLine = ui.need("node-trust-status", Ui.SHORT, "node trust status line").text.orEmpty()
        val alreadyTrusted = trustLine == ui.str("ui_node_already_trusted")
        if (trustLine != ui.str("ui_node_trust_confirmed") && !alreadyTrusted) {
            fail("the trust page says '$trustLine' instead of the operator-key line")
        }
        ui.shot("01-trust")
        ui.tap("node-details-toggle")
        ui.need("node-details", Ui.SHORT, "node details")
        val compact = ui.texts().filterNot { it.isWhitespace() || it == '|' }
        if (args.fingerprint.isEmpty() || !compact.contains(args.fingerprint, ignoreCase = true)) {
            fail("the reviewed node fingerprint does not show the full fingerprint of node-facts.json ${args.fingerprint}")
        }
        ui.shot("01-identity")
        // A node already pinned with this key offers "use" instead of "trust".
        ui.tap(if (alreadyTrusted) "use-trusted-node" else "confirm-node")
        // A saved node is offered for choosing; a node this install already saved goes straight to its "use" page.
        when (ui.first("choose-saved", "use-node", "CREATE", "display-name", timeout = Ui.LONG)) {
            "choose-saved" -> {
                ui.tap("choose-saved")
                ui.tap(args.nodeId)
                ui.tap("use-node")
            }
            "use-node" -> ui.tap("use-node")
        }
        when (ui.first("display-name", "CREATE", "startup-create", timeout = Ui.LONG)) {
            "CREATE" -> ui.tap("CREATE")
            "startup-create" -> ui.tap("startup-create")
            null -> fail("no create entry after saving the node: ${ui.screen()}")
        }
    }

    @Test fun f01_connectAndCreateAccount() = flow("01-connect-create", needsAccount = false) {
        onboardToDisplayName { fail("the app already holds an account; the run needs a fresh install") }
        val name = "Phone RealRun " + UUID.randomUUID().toString().take(4)
        // A new account: facts kept from an earlier run (its conversation id, device id) would point at the old one.
        RunState.clear()
        RunState["name"] = name
        ui.type("display-name", name)
        ui.tap("begin-create")
        ui.need("phrase-saved", Ui.LONG, "recovery phrase")
        ui.need("phrase-word-23")
        // No screenshot here or on the word check: both show recovery words.
        secretScreen = true
        ui.tap("phrase-saved")
        ui.need("challenge-0", Ui.LONG, "word challenge")
        answerWordCheck()
        val code = RunCode.create()
        try {
            enterCodeAndCreate(code)
        } finally {
            code.fill('\u0000')
        }
        ui.need("continue-created", Ui.LONG, "account created")
        secretScreen = false
        RealRunProbe.erase()
        // The completion step follows account.status until the SDK reports networking live.
        val connected = ui.str("ui_created_network_connected")
        val firstShown = ui.find("created-networking")?.text ?: "nothing"
        val live = ui.eventually(90_000) { ui.find("created-networking", 1_000)?.text == connected }
        ui.shot("01-created")
        val networking = if (live) {
            "completion showed '$firstShown', then '$connected'"
        } else {
            "completion showed '$firstShown' and never '$connected' within 90 s (now '${ui.find("created-networking")?.text}')"
        }
        ui.tap("continue-created")
        leavePermissionFlow()
        ui.need("shell-tabs", Ui.LONG, "shell after creation")
        val header = ui.hasText(name)
        ui.shot("01-shell")
        if (!live) fail("account created, but $networking")
        "node ${args.nodeOrigin} accepted as typed; full fingerprint matched node-facts.json; 24 words shown, three checked; " +
            "code set; $networking; shell reached" +
            (if (header) "; Messages names the account '$name'" else "; the display name is not shown on Messages")
    }

    // Flow 1 (continued): lock from settings, the locked state offers the account by name, unlock with the code.

    @Test fun f02_lockAndUnlock() = flow("02-lock-unlock") {
        ensureShell()
        val switchedOn = lockNowFromSettings()
        val locked = ui.first(
            "app-lock-code",
            "startup-unlock-header",
            "startup-details-header",
            "startup-info-header",
            "unlock-account-name",
            "shell-locked",
            "onboarding-header",
            timeout = Ui.LONG
        )
            ?: fail("no locked state after lock: ${ui.screen()}")
        ui.shot("02-locked")
        val named = ui.hasText(RunState["name"].orEmpty())
        unlock()
        val reopened = ui.find("account-security", 3_000) != null || ui.find("lock-account", 1_000) != null
        ui.shot("02-unlocked")
        ensureShell()
        val restored = restoreAppLockOff(switchedOn)
        "Lock now (account.app_lock.lock) from the App lock page showed '$locked'" + (if (named) " naming the account" else "") +
            "; unlocked with the six-digit code" + (if (reopened) "; the settings screen open before the lock came back" else "") +
            restored
    }

    // Flow 1 (continued): every invocation starts a new app process (the script stops the previous one first), so this
    // first flow of an invocation is a terminate-and-relaunch: the account opens through the device-bound key, no code.

    @Test fun f03_coldStartUnlock() = flow("03-cold-start") {
        if (!coldProcess) {
            throw FlowStop(
                "NOT RUN",
                "not the first flow of its invocation, so not a cold start; run it first (scripts/realrun.sh --tests \"f03 ...\")"
            )
        }
        ui.launch()
        val first = ui.first(
            "startup-unlock-header",
            "startup-details-header",
            "startup-info-header",
            "unlock-account-name",
            "shell-tabs",
            "startup-welcome",
            timeout = Ui.LONG
        )
            ?: fail("no screen after a cold start: ${ui.screen()}")
        if (first == "startup-welcome") fail("after a cold start the app offers account creation instead of the existing account")
        ui.shot("03-cold-start")
        if (first != "shell-tabs") fail("the relaunched app asked for the account code ('$first'): ${ui.screen()}")
        "terminate and relaunch (new app process) opened the shell with no prompt"
    }

    // Flow 6: add alice by principal id, alice accepts, alice is listed and her profile opens.

    @Test fun f04_contactsWithAlice() = flow("04-contacts-alice") {
        ensureShell()
        addContact("alice")
        ui.shot("04-contact-listed")
        openContactRow("alice")
        ui.shot("04-contact-profile")
        "request by principal id reached alice; alice accepted with rf; alice listed; her profile opened"
    }

    // Flow 3: the conversation list shows the direct conversation with alice under the derived id.

    @Test fun f05_conversationList() = flow("05-conversations") {
        val conversation = aliceConversation()
        ensureShell()
        ui.tap("shell-tabs-0")
        if (ui.find("conversation-$conversation", 10_000) == null) {
            val sent = control.rf("alice", "conversation", "send", "--conversation", conversation, "--text", "realrun hello from alice")
            control.log("alice conversation send exit ${sent.optInt("exit")} ${sent.optString("stderr").takeLast(300)}")
        }
        ui.need("conversation-$conversation", 60_000, "conversation row")
        ui.shot("05-conversation-row")
        val alice = peerName("alice")
        if (!ui.eventually(30_000) { ui.find("conversation-$conversation", 1_000)?.let { row -> rowText(row).contains(alice) } == true }) {
            fail("the direct conversation row is not titled with alice's name $alice: ${ui.screen()}")
        }
        "Messages lists the direct conversation with alice under the client-derived id $conversation, titled with her contact name"
    }

    // Flow 4: direct chat with alice both ways.

    @Test fun f06_directChat() = flow("06-direct-chat") {
        val conversation = aliceConversation()
        ensureShell()
        openConversation(conversation)
        val notes = mutableListOf<String>()
        if (!ui.hasText(peerName("alice"))) fail("the chat header does not show alice's name: ${ui.screen()}")
        // Send from the phone; alice reads it in the same conversation id.
        val first = "rr-phone-" + token()
        send(first)
        ui.text(first, 30_000) ?: fail("own message bubble did not appear")
        if (!ui.eventually(90_000, 3_000) {
                aliceMessage(conversation, first) != null
            }
        ) {
            fail("alice did not receive the phone's message in $conversation")
        }
        ui.shot("06-sent")
        // Live receive from alice without a manual refresh.
        val incoming = "rr-alice-" + token()
        val sent = control.rf("alice", "conversation", "send", "--conversation", conversation, "--text", incoming)
        if (sent.optInt("exit") != 0) {
            blocked(
                "alice: rf conversation send failed (exit ${sent.optInt("exit")}): ${sent.optString("stderr").takeLast(300)}"
            )
        }
        var liveFailure: String? = null
        if (ui.text(incoming, 60_000) == null) {
            ui.device.pressBack()
            openConversation(conversation)
            liveFailure = if (ui.text(incoming, 20_000) != null) {
                "alice's message was not shown live in the open chat within 60 s; it is there after reopening"
            } else {
                "alice's message never appeared on the phone, even after reopening"
            }
            if (!ui.hasText(incoming)) fail(liveFailure)
        }
        ui.shot("06-received")
        // Receipts as alice sees them on her message once the phone showed it.
        var aliceReceipts = "none"
        ui.eventually(45_000, 4_000) {
            val states = receipts(aliceMessage(conversation, incoming))
            aliceReceipts = states.ifEmpty { listOf("none") }.joinToString(",")
            "read" in states
        }
        notes += "receipts alice sees on her message after the phone displayed it: $aliceReceipts"
        // Typing from alice.
        val typing = control.rf("alice", "conversation", "typing", "start", "--conversation", conversation)
        notes += if (typing.optInt("exit") != 0) {
            "typing start refused on alice (exit ${typing.optInt("exit")})"
        } else if (ui.text(ui.str("ui_peer_typing"), 15_000) != null) "typing shown" else "typing not shown within 15 s"
        // Reply to alice's message.
        val reply = "rr-reply-" + token()
        openActions(incoming)
        ui.tapText(ui.str("ui_reply"))
        send(reply)
        if (!ui.eventually(90_000, 3_000) { aliceMessage(conversation, reply) != null }) fail("alice did not receive the reply")
        val replyRow = aliceMessage(conversation, reply)
        notes += if (replyRow.toString().contains("reply", ignoreCase = true)) {
            "reply reference present on alice"
        } else {
            "reply arrived without a reply reference on alice"
        }
        val ownSide = ownSide(reply)
        notes += "own reply drawn on the ${if (ownSide) "own" else "incoming"} side"
        // Edit the first message.
        val edited = "$first-edited"
        openActions(first)
        ui.tapText(ui.str("ui_edit"))
        ui.fill("composer", edited)
        ui.tap("composer-send")
        if (!ui.eventually(90_000, 3_000) { aliceMessage(conversation, edited)?.optBoolean("edited") == true }) {
            fail("alice did not see the edit (text and edited flag); ${notes.joinToString("; ")}")
        }
        ui.text(edited, 30_000) ?: fail("edited bubble not shown on the phone")
        ui.shot("06-edited")
        // Erase the reply for everyone.
        openActions(reply)
        ui.tapText(ui.str("ui_delete_for_everyone"))
        confirmIfAsked()
        if (!ui.eventually(90_000, 3_000) {
                val row = aliceMessage(conversation, reply)
                row == null || (row.has("erasure") && !row.isNull("erasure"))
            }
        ) {
            fail("alice still shows the reply after delete for everyone; ${notes.joinToString("; ")}")
        }
        ui.shot("06-erased")
        aliceMessage(conversation, edited)?.let {
            notes += "receipts on alice for the phone's message: ${receipts(it).ifEmpty { listOf("none") }.joinToString(",")}"
        }
        val own = ui.desc(ui.str("ui_receipt_delivered"), 2_000) != null || ui.desc(ui.str("ui_receipt_read"), 1_000) != null ||
            ui.desc(ui.str("ui_receipt_sent"), 1_000) != null
        notes += if (own) "own bubbles state their receipt" else "no receipt label found on own bubbles"
        if (!ownSide) fail("the phone's own reply is drawn on the incoming side; ${notes.joinToString("; ")}")
        liveFailure?.let { fail("$it; otherwise: ${notes.joinToString("; ")}") }
        "send, live receive, reply, edit and erase for everyone all reached alice in $conversation; ${notes.joinToString("; ")}"
    }

    // Flow 4 (continued): background and return keeps the session and the open chat.

    @Test fun f07_backgroundAndReturn() = flow("07-background") {
        val conversation = aliceConversation()
        ensureShell()
        openConversation(conversation)
        val marker = "rr-bg-" + token()
        ui.fill("composer", marker)
        ui.device.pressHome()
        Thread.sleep(BACKGROUND_WAIT)
        val incoming = "rr-alice-bg-" + token()
        control.rf("alice", "conversation", "send", "--conversation", conversation, "--text", incoming)
        ui.launch()
        val back = ui.first(
            "composer",
            "shell-tabs",
            "startup-unlock-header",
            "startup-details-header",
            "startup-info-header",
            "unlock-account-name",
            timeout = Ui.LONG
        )
            ?: fail("nothing shown after returning: ${ui.screen()}")
        if (back != "composer" && back != "shell-tabs") {
            fail(
                "returning from the background asked for the account code ('$back'): ${ui.screen()}"
            )
        }
        val inChat = ui.find("composer", 20_000) != null
        if (!inChat) fail("after returning the app did not reopen the chat: ${ui.screen()}")
        if (ui.text(incoming, 60_000) == null) {
            fail(
                "alice's message sent while the app was in the background did not appear after returning"
            )
        }
        val draft = ui.eventually(10_000) { ui.hasText(marker) }
        ui.shot("07-returned")
        if (draft) {
            ui.tap("composer-send")
            if (!ui.eventually(
                    60_000,
                    3_000
                ) { aliceMessage(conversation, marker) != null }
            ) {
                fail("the kept draft was not delivered after sending")
            }
        }
        if (!draft) fail("the draft typed before going to the background was not kept: ${ui.screen()}")
        "after ${BACKGROUND_WAIT / 1000} s in the background the app returned to the open chat with no prompt" +
            "; the message alice sent meanwhile is shown" + (if (draft) "; the draft was kept and sent" else "; the draft was not kept")
    }

    // Flow 7, media M1: receive an image and a file from alice, view them; send an image to alice.

    @Test fun f08_mediaM1() = flow("08-media") {
        val conversation = aliceConversation()
        ensureShell()
        val commitment = RunState["commitment"] ?: blocked("needs flow 04 (contact with alice)")
        val notes = mutableListOf<String>()
        notes += exchangeCards("alice", "08-my-card")
        // This device's id from My devices; alice's attachment send addresses it directly.
        ensureShell()
        openSettings()
        ui.tap("devices")
        val current = ui.str("settings_current_device")
        var device: String? = null
        ui.eventually(30_000) {
            device = ui.device.findObjects(By.pkg(ui.packageName).res(java.util.regex.Pattern.compile("device-.+")))
                .firstOrNull { row -> rowText(row).contains(current) }?.resourceName
            device != null
        }
        val phoneDevice = device ?: fail("My devices lists no current device: ${ui.screen()}")
        val targetJson = JSONArray(listOf(commitment, phoneDevice)).toString().toByteArray()
        val target = "root~" + Base64.getUrlEncoder().withoutPadding().encodeToString(targetJson)
        val peers = control.config().getJSONObject("peers")
        val alice = peers.getJSONObject("alice")
        val captions = mutableListOf<String>()
        var receiveBlocked: String? = null
        for ((file, kind, size) in listOf(Triple("rr-image.png", "png", 60_000), Triple("rr-file.txt", "text", 3_000))) {
            val made = control.makeFile(file, kind, size)
            val caption = "rr-media-$file-" + token()
            val id = "rr-msg-" + token()
            val result = control.rf(
                "alice", "dm", "send", "--conversation", conversation, "--message", id, "--envelope", id,
                "--source-principal", alice.getString("principal_id"), "--sender", alice.getString("device_id"),
                "--recipient-device", phoneDevice, "--recipient-principal-commitment", commitment, "--target", target,
                "--body", caption, "--attach", made.getString("path"), timeoutSecs = 120
            )
            if (result.optInt("exit") != 0) {
                val stderr = result.optString("stderr").takeLast(300)
                receiveBlocked = "alice: rf dm send --attach $file failed (exit ${result.optInt("exit")}): $stderr"
                break
            }
            notes += "alice sent $file"
            captions += caption
        }
        ensureShell()
        openConversation(conversation)
        if (receiveBlocked == null) {
            for (caption in captions) {
                ui.text(caption, 90_000) ?: fail("message $caption from alice did not appear; ${notes.joinToString("; ")}")
            }
            // rf dm send --attach declares the sniffed media type: the PNG arrives as an image tile (no file name drawn),
            // the text file as a file card named by its stem.
            val pending = listOf(ui.str("chat_media_download"), ui.str("chat_media_loading"))
            val failed = ui.str("chat_media_failed")
            val incoming = java.util.regex.Pattern.compile("attachment-(?!local:).+")
            for (file in listOf("rr-image.png", "rr-file.txt")) {
                // The file name is drawn with bidi isolates around its extension: match the stem on the attachment card.
                val stem = file.substringBefore('.')
                fun visible(): UiObject2? = if (file.endsWith(".png")) {
                    ui.device.findObjects(By.res(incoming)).lastOrNull { it.findObject(By.textContains("rr-file")) == null }
                } else {
                    ui.device.findObject(By.res(incoming).hasDescendant(By.textContains(stem)))
                }

                // The card may sit above the visible part of the timeline (new rows scroll it away): look upwards too.
                fun card(): UiObject2? {
                    visible()?.let { return it }
                    val timeline = ui.device.findObject(By.res("chat-timeline")) ?: return null
                    repeat(3) {
                        runCatching { timeline.scroll(androidx.test.uiautomator.Direction.UP, 0.5f) }
                        visible()?.let { return it }
                    }
                    return null
                }
                if (!ui.eventually(30_000) { card() != null }) fail("the attachment card of $file is not shown; ${ui.screen()}")
                card()?.press()
                // Downloaded means opened, or a card that is neither pending nor failed ("Download failed, tap to retry");
                // a failed card ends the wait at once (eventually swallows exceptions, so the failure is checked after it).
                var state = ""
                val downloaded = ui.eventually(90_000, 2_000) {
                    if (ui.hasText(ui.str("chat_media_open_title")) || ui.find("media-viewer", 300) != null) {
                        state = "opened"
                        return@eventually true
                    }
                    val text = card()?.let { rowText(it) } ?: return@eventually false
                    state = text
                    pending.none { text.contains(it) }
                }
                if (state.contains(failed)) fail("the phone's download of $file failed ($state); ${notes.joinToString("; ")}")
                notes += if (downloaded) {
                    "phone downloaded $file ($state)"
                } else {
                    "phone did not finish downloading $file within 90 s ($state)"
                }
                if (!downloaded) fail(notes.joinToString("; "))
                returnToChat(conversation)
            }
            ui.shot("08-received")
        }
        // Send an image from the phone. The system photo picker is answered with a test image (the shared phone's
        // own photos are never offered); the app's copy, prepare, upload and send are the real path.
        val image = File(ui.targetContext.cacheDir, "media-capture").apply { mkdirs() }.resolve("rr-phone.png")
        image.writeBytes(testPng())
        val expected = sha256(image.readBytes())
        val uri = Uri.parse("content://${ui.packageName}.chatmedia/capture/rr-phone.png")
        val monitor = ui.stubPicker(setOf(MediaStore.ACTION_PICK_IMAGES, Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT), uri)
        try {
            (ui.desc(ui.str("ui_attach"), Ui.SHORT) ?: fail("no attach control in the composer")).press()
            ui.need("attach-menu")
            ui.tapText(ui.str("chat_attach_photo"))
            if (!ui.eventually(10_000, 500) { monitor.hits > 0 }) fail("the app did not request the photo picker")
            ui.tap("preview-send", 20_000)
        } finally {
            ui.removeMonitor(monitor)
        }
        var imported: JSONObject? = null
        val delivered = ui.eventually(150_000, 5_000) {
            val row = aliceMessages(conversation).lastOrNull { row ->
                !row.optBoolean("is_own", true) && messageText(row) !in captions && row.toString().contains("media")
            } ?: return@eventually false
            val out = control.freshPath("alice-import.bin")
            val result = control.rf(
                "alice", "attachment", "import", "--message",
                row.optString(
                    "id"
                ),
                "--index", "0", "--output", out, timeoutSecs = 120
            )
            if (result.optInt("exit") != 0) return@eventually false
            imported = control.fileInfo(out)
            true
        }
        if (!delivered) {
            val detail = (listOfNotNull(receiveBlocked) + notes).joinToString("; ")
            fail("alice never received an importable image from the phone; ${ui.screen()}; $detail")
        }
        val same = imported?.optString("sha256") == expected
        notes += if (same) {
            "alice imported identical bytes of the phone's image"
        } else {
            "alice imported ${imported?.optLong("size")} bytes with a different sha256"
        }
        if (!same) fail(notes.joinToString("; "))
        receiveBlocked?.let { blocked("receive: $it; send: ${notes.joinToString("; ")}") }
        notes.joinToString("; ")
    }

    // Flow 8b: media against alice. Photo metadata and thumbnail on finish, determinate upload progress with pause and
    // resume of a large file, deletes for everyone of a paused and of a running send, a lock during an upload that
    // continues after unlock, and a download from alice with determinate progress. Every step checks that the page it
    // reaches shows no failure text and captures it.
    @Test fun f08b_mediaM2() = flow("08b-media-m2") {
        val conversation = aliceConversation()
        ensureShell()
        RunState["commitment"] ?: blocked("needs flow 04 (contact with alice)")
        val notes = mutableListOf<String>()
        val failures = listOf(
            "chat_media_unsent",
            "chat_media_failed",
            "chat_media_not_enabled",
            "chat_media_integrity_failed",
            "chat_send_needs_card",
            "chat_media_disk_full",
            "chat_delete_everyone_failed",
            "chat_media_metadata_not_removed"
        ).map { ui.str(it) }
        fun clean(step: String) {
            failures.firstOrNull { ui.hasText(it) }?.let { fail("$step shows '$it'; ${ui.screen()}") }
            ui.shot("08b-$step")
        }
        openConversation(conversation)

        // The first media action enables attachments; the photo carries its size and a thumbnail.
        val photo = File(ui.targetContext.cacheDir, "media-capture").apply { mkdirs() }.resolve("rr-m2-photo.png")
        photo.writeBytes(testPng())
        sendPicked(Uri.parse("content://${ui.packageName}.chatmedia/capture/rr-m2-photo.png"), ui.str("chat_attach_photo"), preview = true)
        val photoRow = waitForAliceMedia(conversation, emptySet()) ?: fail("alice never received the phone's photo; ${ui.screen()}")
        val media = photoRow.optJSONObject("content")?.optJSONObject("message")?.optJSONArray("media")?.optJSONObject(0)
            ?: fail("alice's row of the photo has no media item: ${photoRow.toString().take(300)}")
        if (!media.has("width") || !media.has("height")) fail("the photo arrived without width and height")
        if (!media.has("inlineThumbnail") && !media.has("inline_thumbnail")) fail("the photo arrived without a thumbnail")
        notes += "photo arrived with ${media.opt("width")}x${media.opt("height")} and a thumbnail"
        clean("photo-sent")

        // A large file shows its upload percent, holds it while paused and completes after resume.
        val big = File(ui.targetContext.cacheDir, "media-capture").resolve("rr-m2-large.bin")
        big.outputStream().use { out ->
            val block = ByteArray(1 shl 20) { (it % 251).toByte() }
            repeat(LARGE_MB) { index ->
                block[0] = index.toByte()
                out.write(block)
            }
        }
        val expected = sha256(big.readBytes())
        val seen = photoRow.optString("id")
        sendPicked(Uri.parse("content://${ui.packageName}.chatmedia/capture/rr-m2-large.bin"), ui.str("chat_attach_file"), preview = false)
        // "Sending 37%": the words before the number, then the number.
        val sending = Regex(Regex.escape(ui.str("chat_media_sending_percent").substringBefore("%1")) + "(\\d+)")
        var percent = -1
        if (!ui.eventually(120_000, 500) {
                percent = outgoingPercent(sending)
                percent >= 10
            }
        ) {
            fail("the upload never showed a percent of at least 10; ${ui.screen()}")
        }
        val transferTag = java.util.regex.Pattern.compile("transfer-local:.+")
        (ui.device.findObject(By.res(transferTag)) ?: fail("no pause control on the upload")).press()
        val paused = ui.str("chat_media_paused_percent").substringBefore("%1")
        if (!ui.eventually(10_000, 500) { ui.hasText(paused) }) fail("the upload did not show Paused; ${ui.screen()}")
        val held = rowText(ui.device.findObject(By.res(java.util.regex.Pattern.compile("attachment-local:.+"))) ?: fail("no upload row"))
        Thread.sleep(PAUSE_HOLD_MS)
        val later = rowText(ui.device.findObject(By.res(java.util.regex.Pattern.compile("attachment-local:.+"))) ?: fail("no upload row"))
        if (held != later) fail("the paused upload moved: '$held' then '$later'")
        clean("large-paused")
        (ui.device.findObject(By.res(java.util.regex.Pattern.compile("transfer-local:.+"))) ?: fail("no resume control")).press()
        val large = waitForAliceMedia(conversation, setOf(seen), 600_000) ?: fail("alice never received the large file; ${ui.screen()}")
        val out = control.freshPath("alice-m2-large.bin")
        val imported = control.rf(
            "alice", "attachment", "import", "--message",
            large.optString(
                "id"
            ),
            "--index", "0", "--output", out, timeoutSecs = 600
        )
        if (imported.optInt("exit") != 0) fail("alice could not import the large file: ${imported.optString("stderr").takeLast(300)}")
        if (control.fileInfo(out).optString("sha256") != expected) fail("alice imported different bytes of the large file")
        notes += "paused at $percent %, held for ${PAUSE_HOLD_MS / 1000} s, resumed; alice imported identical bytes"
        clean("large-sent")

        // Delete for everyone of a send while it is held paused: nothing can race the confirm, so alice must never have it.
        // Alice "has it" when her list holds a media row from the phone that was not there before this step.
        val beforePaused = aliceMessages(conversation).map { it.optString("id") }.toSet()
        sendPicked(Uri.parse("content://${ui.packageName}.chatmedia/capture/rr-m2-large.bin"), ui.str("chat_attach_file"), preview = false)
        var heldAt = -1
        val inWindow = ui.eventually(120_000, 300) {
            heldAt = outgoingPercent(sending)
            heldAt in 10..90
        }
        if (!inWindow) {
            notes += "delete while paused: not exercised (the upload never showed 10 to 90 %)"
        } else {
            (ui.device.findObject(By.res(transferTag)) ?: fail("no pause control on the upload")).press()
            var stable = ""
            val holding = ui.eventually(20_000, 500) {
                val before = uploadRow() ?: return@eventually false
                Thread.sleep(PAUSE_STABLE_MS)
                val after = uploadRow() ?: return@eventually false
                stable = after
                ui.hasText(paused) && before == after
            }
            if (!holding) {
                notes += "delete while paused: not exercised (the paused percent did not hold for ${PAUSE_STABLE_MS / 1000} s)"
            } else {
                ui.shot("08b-delete-paused-before")
                deleteForEveryoneOnTheRow()
                if (!ui.eventually(30_000, 500) { uploadRow() == null }) {
                    fail("delete while paused: the row is still shown after 30 s (${stable.length} characters on it); ${ui.screen()}")
                }
                clean("delete-paused-gone")
                if (waitForAliceMedia(conversation, beforePaused, CANCEL_WATCH_MS * 2) != null) {
                    fail("delete while paused: peer received the deleted message: 1")
                }
                notes += "delete while paused: row gone, alice never had it in ${CANCEL_WATCH_MS * 2 / 1000} s"
            }
        }
        // A delete after a relaunch needs the app stopped between invocations of the suite; it is not run in this process.
        notes += "delete after relaunch: not exercised in this process (needs the app stopped between invocations)"

        // Delete for everyone while the upload runs: the end state must agree with alice, whatever the network did.
        val beforeRunning = aliceMessages(conversation).map { it.optString("id") }.toSet()
        sendPicked(Uri.parse("content://${ui.packageName}.chatmedia/capture/rr-m2-large.bin"), ui.str("chat_attach_file"), preview = false)
        if (!ui.eventually(120_000, 300) { outgoingPercent(sending) in 20..60 }) {
            notes += "delete while running: not exercised (the upload never showed 20 to 60 %)"
        } else {
            deleteForEveryoneOnTheRow()
            val undecided = ui.str("chat_delete_everyone_maybe_reached")
            val deleting = ui.str("chat_media_deleting")
            var end = "working"
            ui.eventually(60_000, 1_000) {
                end = when {
                    uploadRow() == null -> "gone"
                    ui.hasText(undecided) -> "undecided"
                    ui.hasText(deleting) -> "working"
                    else -> "other"
                }
                end != "working"
            }
            ui.shot("08b-delete-running-end")
            if (end == "working") fail("delete while running: still deleting after 60 s; ${ui.screen()}")
            val reached = waitForAliceMedia(conversation, beforeRunning, CANCEL_WATCH_MS)
            when (end) {
                // Gone is never delivered or deleted for everyone: alice holds no live row of it.
                "gone" -> if (reached != null && reached.optBoolean("deleted") != true && reached.optString("state") != "deleted") {
                    fail("delete while running: the row went but peer still has the message: 1")
                }
                "undecided" -> notes += "delete while running: undecided, not exercised strictly (alice has it: ${reached != null})"
                else -> fail("delete while running: unexpected end state; ${ui.screen()}")
            }
            if (end == "undecided") {
                // Clear the row so the next steps start clean: Remove from this phone, after its confirmation.
                ui.tapText(ui.str("chat_remove_from_phone"))
                ui.tap("remove-send-confirm", Ui.SHORT)
            }
            notes += "delete while running: end state $end"
        }

        // Lock during an upload: the SDK stops it; after unlock it continues and alice imports identical bytes.
        val beforeLock = aliceMessages(conversation).map { it.optString("id") }.toSet()
        sendPicked(Uri.parse("content://${ui.packageName}.chatmedia/capture/rr-m2-large.bin"), ui.str("chat_attach_file"), preview = false)
        if (!ui.eventually(120_000, 500) { outgoingPercent(sending) >= 10 }) fail("the third upload never showed a percent; ${ui.screen()}")
        val lockedAt = outgoingPercent(sending)
        lockNowFromSettings()
        ui.shot("08b-locked-during-upload")
        unlock()
        returnToChat(conversation)
        clean("unlocked-upload")
        val afterLock = waitForAliceMedia(conversation, beforeLock, 600_000)
            ?: fail("the upload did not finish after unlock; ${ui.screen()}")
        val lockedOut = control.freshPath("alice-m2-locked.bin")
        val lockedImport = control.rf(
            "alice", "attachment", "import", "--message",
            afterLock.optString(
                "id"
            ),
            "--index", "0", "--output", lockedOut, timeoutSecs = 600
        )
        if (lockedImport.optInt("exit") != 0) {
            fail(
                "alice could not import the file sent across the lock: ${lockedImport.optString("stderr").takeLast(300)}"
            )
        }
        if (control.fileInfo(lockedOut).optString("sha256") != expected) {
            fail(
                "alice imported different bytes of the file sent across the lock"
            )
        }
        notes += "locked at $lockedAt %, unlocked, the upload continued; alice imported identical bytes"
        clean("unlocked-sent")

        // alice sends a file; the phone shows its size, downloads with a percent and reaches the file.
        val made = control.makeFile("rr-m2-incoming.txt", "text", PEER_FILE_BYTES)
        val alice = control.config().getJSONObject("peers").getJSONObject("alice")
        val id = "rr-msg-" + token()
        val caption = "rr-m2-incoming-" + token()
        val phoneDevice = phoneDevice()
        val commitment = RunState["commitment"].orEmpty()
        val targetJson = JSONArray(listOf(commitment, phoneDevice)).toString().toByteArray()
        val target = "root~" + Base64.getUrlEncoder().withoutPadding().encodeToString(targetJson)
        val sent = control.rf(
            "alice", "dm", "send", "--conversation", conversation, "--message", id, "--envelope", id,
            "--source-principal", alice.getString("principal_id"), "--sender", alice.getString("device_id"),
            "--recipient-device", phoneDevice, "--recipient-principal-commitment", commitment, "--target", target,
            "--body", caption, "--attach", made.getString("path"), timeoutSecs = 120
        )
        if (sent.optInt("exit") != 0) {
            blocked(
                "alice could not send the file: ${sent.optString("stderr").takeLast(300)}; ${notes.joinToString("; ")}"
            )
        }
        returnToChat(conversation)
        ui.text(caption, 90_000) ?: fail("alice's file message did not appear")
        val incoming = By.res(java.util.regex.Pattern.compile("attachment-(?!local:).+")).hasDescendant(By.textContains("rr-m2-incoming"))
        val card = ui.device.wait(Until.findObject(incoming), 30_000) ?: fail("alice's file card is not shown; ${ui.screen()}")
        clean("download-available")
        card.press()
        val loading = ui.str("chat_media_loading")
        val downloading = ui.str("chat_media_downloading_percent").substringBefore("%1")
        val done = ui.eventually(120_000, 1_000) {
            val row = ui.device.findObject(incoming)?.let { rowText(it) } ?: return@eventually false
            !row.contains(loading) && !row.contains(downloading) && !row.contains(ui.str("chat_media_download"))
        }
        if (!done) fail("the download did not finish within 120 s; ${ui.screen()}")
        notes += "alice's file downloaded"
        clean("download-ready")
        notes.joinToString("; ")
    }

    /** Answers the next picker with [uri] and sends it from the attach menu entry [entry]. */
    private fun sendPicked(uri: Uri, entry: String, preview: Boolean) {
        val monitor = ui.stubPicker(setOf(MediaStore.ACTION_PICK_IMAGES, Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT), uri)
        try {
            (ui.desc(ui.str("ui_attach"), Ui.SHORT) ?: fail("no attach control in the composer")).press()
            ui.need("attach-menu")
            ui.tapText(entry)
            if (!ui.eventually(10_000, 500) { monitor.hits > 0 }) fail("the app did not request the picker")
            if (preview) ui.tap("preview-send", 20_000)
        } finally {
            ui.removeMonitor(monitor)
        }
    }

    /** The text of the outgoing attachment row, or null when none is shown. */
    private fun uploadRow(): String? {
        val row = ui.device.findObject(By.res(java.util.regex.Pattern.compile("attachment-local:.+"))) ?: return null
        return rowText(row)
    }

    /** Cancel on the outgoing row, then "Delete for everyone" in the real confirmation. */
    private fun deleteForEveryoneOnTheRow() {
        val cancelTag = java.util.regex.Pattern.compile("transfer-cancel-local:.+")
        (ui.device.findObject(By.res(cancelTag)) ?: fail("no cancel control on the upload")).press()
        ui.need("cancel-send-confirm", Ui.SHORT, "delete for everyone confirmation")
        if (!ui.hasText(ui.str("chat_cancel_send_title"))) fail("the confirmation does not ask to delete for everyone; ${ui.screen()}")
        ui.shot("08b-cancel-confirm")
        ui.tap("cancel-send-confirm")
    }

    /** The newest media row the phone sent that alice can read, other than [seen]. */
    private fun waitForAliceMedia(conversation: String, seen: Set<String>, timeout: Long = 150_000): JSONObject? {
        var found: JSONObject? = null
        ui.eventually(timeout, 5_000) {
            found = aliceMessages(conversation).lastOrNull { row ->
                !row.optBoolean("is_own", true) && row.optString("id") !in seen && row.toString().contains("media")
            }
            found != null
        }
        return found
    }

    /** The whole percent an outgoing attachment row shows, or -1. */
    private fun outgoingPercent(pattern: Regex): Int {
        val row = ui.device.findObject(By.res(java.util.regex.Pattern.compile("attachment-local:.+"))) ?: return -1
        return pattern.find(rowText(row))?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
    }

    // Flow 5: groups with alice and bob.

    @Test fun f09_groups() = flow("09-groups") {
        ensureShell()
        val notes = mutableListOf<String>()
        addContact("bob")
        notes += "bob added as a contact"
        // Group media goes to every member's home node: the phone and both peers exchange contact cards (flow 08 did
        // it for alice already; doing it again here keeps this flow's precondition to flow 04).
        notes += exchangeCards("alice")
        notes += exchangeCards("bob")
        ensureShell()
        val name = "rr-group-" + token()
        ui.tap("shell-tabs-1")
        // The Groups tab offers creation in exactly one place: the empty state's action when there is no group, the
        // list's create button otherwise (also while the first page loads). Wait for whichever is laid out; the header
        // alone says nothing about which one will be there.
        val entry = ui.first("groups-empty-action", "groups-create", "groups-error", timeout = Ui.LONG)
            ?: fail("the Groups tab offered no create action: ${ui.screen()}")
        if (entry == "groups-error") fail("the Groups tab showed an error: ${ui.screen()}")
        notes += "created from '$entry'"
        ui.tap(entry)
        ui.fill(null, name)
        ui.tap("groups-review-create")
        ui.tap("host-confirmation-confirm", Ui.SHORT)
        // After creation the app opens the new group's conversation or its detail.
        val after = ui.first("composer", "groups-open-chat", "groups-error", timeout = 90_000)
            ?: fail("group creation was not acknowledged: ${ui.screen()}")
        if (after == "groups-error") fail("group creation ended in an error: ${ui.screen()}")
        ui.shot("09-group-created")
        notes += "group created; the app opened its ${if (after == "composer") "conversation" else "detail"}"
        if (after == "composer") ui.device.pressBack()
        if (ui.find("groups-open-members", 5_000) == null) {
            ui.tap("shell-tabs-1")
            ui.tapText(name, 30_000)
        }
        ui.tap("groups-open-members", Ui.LONG)
        if (!mlsGroupMembers) {
            // Adding members to an MLS group and sending group posts arrive with batch GROUP-MLS-UI; until then the add
            // row says "Not available in this build" and the rest of this flow cannot run.
            ui.text(ui.str("groups_not_in_build"), Ui.LONG)
                ?: fail("the add-member row does not say it is not in this build: ${ui.screen()}")
            ui.shot("09-group-members")
            blocked("group created; adding members and group posts arrive with batch GROUP-MLS-UI; ${notes.joinToString("; ")}")
        }
        for (peer in listOf("alice", "bob")) {
            ui.tap("groups-open-invite", Ui.LONG)
            ui.text(peerName(peer), 30_000)?.press() ?: fail("$peer is not offered in the invite picker: ${ui.screen()}")
            ui.tap("host-confirmation-confirm", Ui.SHORT)
            // The app returns to the member list once the SDK answered the add; the picker also shows the principal.
            ui.find("groups-open-invite", 90_000) ?: fail("the app did not return to the member list after adding $peer: ${ui.screen()}")
            val principal = peerArg(peer, "principal")
            if (!ui.eventually(90_000, 2_000) {
                    ui.hasText(principal) || ui.hasText(principal.removePrefix("principal-")) || ui.hasText(peerName(peer))
                }
            ) {
                fail("$peer is not listed as a member after the add: ${ui.screen()}; ${notes.joinToString("; ")}")
            }
        }
        ui.shot("09-group-members")
        notes += "members list shows alice and bob"
        var group: JSONObject? = null
        if (!ui.eventually(120_000, 4_000) {
                group = jsonRows(control.rf("alice", "group", "list"), "groups").firstOrNull {
                    it.optString("name") == name || it.optString("title") == name
                }
                group != null
            }
        ) {
            fail("alice never listed the group $name; ${notes.joinToString("; ")}")
        }
        val groupId = group!!.optString("group_id")
        val groupConversation = group!!.optString("conversation_id").ifEmpty { groupId }
        notes += "alice lists the group"
        // Phone sends; alice and bob read it. The members page's own back control returns to the group's detail.
        ui.find("groups-header-back", 5_000)?.press() ?: ui.device.pressBack()
        // The detail re-reads the group after the members page: a tap while that read runs is dropped, so tap again
        // while the detail is still shown without the chat.
        ui.open("groups-open-chat", "composer", Ui.LONG)
        ui.need("composer", Ui.LONG, "group chat composer")
        val fromPhone = "rr-gphone-" + token()
        send(fromPhone)
        for (peer in listOf("alice", "bob")) {
            if (!ui.eventually(120_000, 4_000) { groupTexts(peer, groupId, groupConversation).any { it.contains(fromPhone) } }) {
                fail("$peer did not receive the phone's group message; ${notes.joinToString("; ")}")
            }
        }
        notes += "alice and bob received the phone's group message"
        val fromBob = "rr-gbob-" + token()
        val bob = control.config().getJSONObject("peers").getJSONObject("bob")
        val sent = control.rf(
            "bob", "group", "send", "--group", groupId, "--conversation", groupConversation, "--message", "rr-gmsg-" + token(),
            "--sender", bob.getString("device_id"), "--body", fromBob, timeoutSecs = 120
        )
        if (sent.optInt("exit") != 0) {
            blocked(
                "bob: rf group send failed (exit ${sent.optInt(
                    "exit"
                )}): ${sent.optString("stderr").takeLast(300)}; ${notes.joinToString("; ")}"
            )
        }
        ui.text(fromBob, 90_000) ?: fail("bob's group message did not appear on the phone; ${notes.joinToString("; ")}")
        ui.shot("09-group-chat")
        notes += "bob's group message appeared on the phone"
        // The phone sends an image in the group through the same test-image interception as the direct chat (the
        // shared phone's own photos are never offered); alice imports it, and the bytes must be the phone's PNG.
        val groupImage = File(ui.targetContext.cacheDir, "media-capture").apply { mkdirs() }.resolve("rr-group.png")
        groupImage.writeBytes(testPng())
        val groupExpected = sha256(groupImage.readBytes())
        val groupUri = Uri.parse("content://${ui.packageName}.chatmedia/capture/rr-group.png")
        val pick = ui.stubPicker(setOf(MediaStore.ACTION_PICK_IMAGES, Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT), groupUri)
        try {
            (ui.desc(ui.str("ui_attach"), Ui.SHORT) ?: fail("no attach control in the group composer")).press()
            ui.need("attach-menu")
            ui.tapText(ui.str("chat_attach_photo"))
            if (!ui.eventually(10_000, 500) { pick.hits > 0 }) fail("the app did not request the photo picker in the group")
            ui.tap("preview-send", 20_000)
        } finally {
            ui.removeMonitor(pick)
        }
        var groupImported: JSONObject? = null
        val groupDelivered = ui.eventually(150_000, 5_000) {
            val read = control.rf("alice", "group", "read", "--group", groupId, "--conversation", groupConversation)
            val rows = jsonRows(read, "messages")
            val row = rows.lastOrNull { !it.optBoolean("is_own", true) && it.toString().contains("media") } ?: return@eventually false
            val out = control.freshPath("alice-group-import.bin")
            val result = control.rf(
                "alice", "attachment", "import", "--message", row.optString("id"), "--index", "0", "--output", out, timeoutSecs = 120
            )
            if (result.optInt("exit") != 0) return@eventually false
            groupImported = control.fileInfo(out)
            true
        }
        ui.shot("09-group-image")
        if (!groupDelivered) fail("alice never received an importable image in the group; ${ui.screen()}; ${notes.joinToString("; ")}")
        if (groupImported?.optString("sha256") != groupExpected) {
            val size = groupImported?.optLong("size")
            fail("alice imported $size bytes of the group image with a different sha256; ${notes.joinToString("; ")}")
        }
        notes += "alice imported identical bytes of the phone's group image (64 by 64 PNG)"
        notes.joinToString("; ")
    }

    // Flow 10: settings (devices, language), change the account code, lock and unlock with the new code.

    @Test fun f10_settingsAndCode() = flow("10-settings-code") {
        ensureShell()
        val notes = mutableListOf<String>()
        openSettings()
        ui.tap("devices")
        val current = ui.str("settings_current_device")
        if (ui.text(current, Ui.LONG) == null) fail("My devices does not list this device: ${ui.screen()}")
        notes += "My devices lists this device"
        ui.device.pressBack()
        ui.tap("appearance")
        ui.tap("language")
        // The id list is cut at 700 characters, so a row far down the screen never showed in it: ask for the row itself.
        val languages = ui.eventually(10_000) { ui.find("language:system", 500) != null }
        notes += if (languages) {
            "language screen lists the system-language row"
        } else {
            "language screen did not show the system-language row within 10 s"
        }
        ui.shot("10-language")
        ensureShell()
        openAccountSecurity()
        ui.tap("change-code")
        ui.need("code-form", Ui.LONG, "change code form")
        val old = RunCode.load() ?: blocked("no saved run code")
        val next = RunCode.next(old)
        try {
            old.forEach { ui.tap("code-key-$it") }
            next.forEach { ui.tap("code-key-$it") }
            // The page asks for the new code twice: current, new, then the repeat, all from the same keypad.
            next.forEach { ui.tap("code-key-$it") }
            if (!ui.scrollTo("code-submit")) fail("the code change has no submit action on screen: ${ui.screen()}")
            ui.tap("code-submit")
            ui.find("code-changed", Ui.LONG) ?: fail("the code change was not confirmed: ${ui.screen()}")
            RunCode.save(next)
        } finally {
            old.fill('\u0000')
            next.fill('\u0000')
        }
        ui.shot("10-code-changed")
        notes += "account.passphrase.rotate accepted"
        ensureShell()
        val switchedOn = lockNowFromSettings()
        unlock()
        ensureShell()
        notes += "lock and unlock with the new code work" + restoreAppLockOff(switchedOn)
        notes.joinToString("; ")
    }

    // Flow 14: backup create and verify.

    @Test fun f11_backup() = flow("11-backup") {
        ensureShell()
        openSettings()
        ui.open("backup", "backup-create")
        ui.tap("backup-create", Ui.LONG)
        val passphrase = UUID.randomUUID().toString().replace("-", "").take(20).toCharArray()
        try {
            ui.need("backup-create-confirm", Ui.LONG, "backup passphrase form")
            ui.keys("backup-passphrase", passphrase)
            ui.tap("backup-create-confirm")
            confirmIfAsked()
        } finally {
            passphrase.fill('\u0000')
        }
        val failed = ui.str("backup_state_failed")
        val done = ui.eventually(180_000, 3_000) { ui.ids().contains("job-save") || ui.hasText(failed) }
        if (ui.hasText(failed)) fail("the backup job failed: ${ui.screen()}")
        ui.shot("11-backup")
        if (!done) fail("the backup job did not finish within 180 s: ${ui.screen()}")
        val created = "backup job created and finished (${ui.texts().take(160)})"
        if (args.coverChecks) "$created; ${coverCheckBackupExport()}" else created
    }

    // Flows 8, 9, 12, 15 and the pairing entry: the screens load and show honest states.

    @Test fun f12_honestStates() = flow("12-honest-states") {
        ensureShell()
        val notes = mutableListOf<String>()
        ui.tap("shell-tabs-2")
        val agents = ui.first("agents-empty", "agents-account", "agents-error", "agents-header", timeout = Ui.LONG)
        ui.shot("12-agents")
        notes += "Agents tab: ${agents ?: "nothing"}"
        ensureShell()
        ui.more("shell-more-tasks")
        Thread.sleep(3_000)
        ui.shot("12-tasks")
        notes += "Tasks: ${ui.texts().take(120)}"
        ensureShell()
        ui.more("shell-more-calls")
        Thread.sleep(3_000)
        ui.shot("12-calls")
        notes += "Calls: ${ui.texts().take(120)}"
        ensureShell()
        openAccountSecurity()
        ui.tap("privacy")
        Thread.sleep(3_000)
        ui.shot("12-privacy")
        val policy = ui.ids().contains("policy:")
        notes += if (policy) {
            "privacy shows the request policy from the SDK"
        } else {
            "privacy shows no request policy rows: ${ui.texts().take(120)}"
        }
        ui.find("open-account", 3_000)?.let { row ->
            val label = rowText(row)
            if (row.isEnabled) {
                row.press()
                Thread.sleep(2_000)
                ui.shot("12-open-account")
                notes += "open account: ${ui.texts().take(160)}"
            } else {
                notes += "open account row disabled with its typed unavailable state: $label"
            }
        }
        ensureShell()
        openSettings()
        ui.tap("devices")
        val link = ui.need("link-device", Ui.SHORT, "link device row")
        if (link.isEnabled) {
            link.press()
            Thread.sleep(3_000)
            ui.shot("12-pairing")
            notes += "link device: ${ui.texts().take(160)}"
        } else {
            notes += "link device row disabled: ${rowText(link)}"
        }
        if (agents == null) fail(notes.joinToString("; "))
        notes.joinToString("; ")
    }

    // Helpers.

    /** The word check: three challenge fields; the keyboard of the earlier ones covers the later, so scroll each into view first. */
    private fun answerWordCheck() {
        for (index in 0..2) {
            if (!reach("challenge-$index")) fail("word check field $index cannot be scrolled into view: ${ui.screen()}")
            val position = challengePosition(index)
            var drawn = false
            RealRunProbe.borrow(position - 1) { word ->
                ui.keys("challenge-$index", word)
                drawn = true
            }
            if (!drawn) fail("recovery word $position was not drawn (realrun probe)")
        }
    }

    /**
     * The account code under the word check, then Create account. The code field sits below the three word fields, where
     * the keyboard of the last word can hide it, so it is scrolled into view first (a hidden field is not on screen for
     * the flow); Create account is tapped only once the form is complete and the button enabled.
     */
    private fun enterCodeAndCreate(code: CharArray) {
        if (!reach("account-code")) fail("the account code field cannot be scrolled into view: ${ui.screen()}")
        ui.keys("account-code", code)
        if (!ui.eventually(Ui.SHORT, 300) { ui.find("confirm-account", 300)?.isEnabled == true }) {
            fail("Create account is not enabled with the three words and the code entered: ${ui.screen()}")
        }
        ui.tap("confirm-account")
    }

    private fun challengePosition(index: Int): Int {
        val field = ui.need("challenge-$index")
        val label = listOfNotNull(field.contentDescription, field.text).joinToString(" ") +
            " " + (field.parent?.children?.mapNotNull { it.text }?.joinToString(" ") ?: "")
        return Regex("\\b([1-9]|1[0-9]|2[0-4])\\b").find(label)?.value?.toInt()
            ?: fail("could not read the position of challenge word ${index + 1}")
    }

    /** After creation the app shows the permission explanations; leave them without granting anything. */
    private fun leavePermissionFlow() {
        repeat(4) {
            if (ui.first("shell-tabs", timeout = 4_000) != null) return
            if (!ui.foreground()) {
                ui.launch()
                return@repeat
            }
            ui.device.pressBack()
        }
    }

    // Flow 5 (invitations): the Groups tab must load without an error. MLS groups have no held invitations (joining by
    // invite link arrives with batch GROUP-MLS-UI), so no invitation is listed.

    @Test fun f13_invitationList() = flow("13-invitations") {
        ensureShell()
        ui.tap("shell-tabs-1")
        val shown = ui.first("groups-header", "groups-empty", "groups-error", timeout = Ui.LONG)
            ?: fail("the Groups tab did not load: ${ui.screen()}")
        ui.device.waitForIdle()
        val codeFailure = ui.str("groups_error_code", "\u0000").substringBefore('\u0000')
        val failed = shown == "groups-error" || ui.find("groups-error", 3_000) != null
        if (failed || (codeFailure.isNotBlank() && ui.hasText(codeFailure))) {
            fail("the group and invitation lists did not load: ${ui.screen()}")
        }
        val pending = ui.hasText(ui.str("groups_invitations"))
        ui.shot("13-invitations")
        "the group list loaded with no error; " +
            if (pending) "an invitations section is shown" else "no invitation section (MLS groups hold no invitations in this build)"
    }

    // Flow 10 (account actions): sign out on this phone, then sign back in with the run's code.

    @Test fun f14_signOutAndBack() = flow("14-sign-out") {
        ensureShell()
        openAccountSecurity()
        if (!reach("sign-out")) fail("Account and security has no Sign out row: ${ui.screen()}")
        ui.tap("sign-out")
        if (!reach("confirm-exit")) fail("Sign out asked for no confirmation: ${ui.screen()}")
        ui.shot("14-sign-out-confirm")
        ui.tap("confirm-exit")
        // Signed out, the only account's own lock page shows at the root (its "Add another account" row tells
        // it from the window cover), or the account chooser. A sign-out never raises the app-lock cover.
        val locked = ui.first(
            "app-lock-add-account",
            "onboarding-header",
            "startup-unlock-header",
            "unlock-account-name",
            "shell-locked",
            timeout = Ui.LONG
        )
            ?: if (ui.find("app-lock-code", 500) != null) {
                fail("Sign out raised the app-lock cover instead of the signed-out lock page or the account chooser: ${ui.screen()}")
            } else {
                fail("no signed-out state after Sign out: ${ui.screen()}")
            }
        ui.shot("14-signed-out")
        unlock()
        // After an unlock the app reopens the screens that were open: here Account and security.
        val back = ui.first("lock-account", "sign-out", "shell-tabs", timeout = Ui.LONG)
            ?: fail("signing back in opened neither the account screen nor the shell: ${ui.screen()}")
        ensureShell()
        "account.sign_out accepted; the signed-out state showed '$locked' and offered the account; signed back in with the " +
            "six-digit code and the app reopened '$back'"
    }

    // Flow 10 (account actions), the last step of a run: remove the account from this phone. It erases the account, so
    // nothing may run after it on this install.

    @Test fun f15_removeFromPhone() = flow("15-remove-local") {
        ensureShell()
        val name = RunState["name"] ?: blocked("needs the display name flow f01 stores: $NO_ACCOUNT")
        openAccountSecurity()
        if (!reach("remove-account")) fail("Account and security has no Remove from this phone row: ${ui.screen()}")
        ui.assertNoErrorElements("Account and security")
        ui.tap("remove-account")
        if (!reach("confirm-exit")) fail("Remove from this phone asked for no confirmation: ${ui.screen()}")
        ui.assertNoErrorElements("the remove confirmation")
        // The short id identifies the account after the removal even where a row reads "Account" (no known name).
        val short = ui.find("remove-dialog-name-short-id", 500)?.text.orEmpty()
        if (ui.find("remove-dialog-name", 1_000)?.text != name || short.isBlank()) {
            fail("the remove confirmation does not name the account with its short id: ${ui.screen()}")
        }
        if (ui.find("confirm-exit", Ui.SHORT)?.isEnabled != false) fail("confirm-exit is enabled before 'I understand' is ticked")
        ui.shot("15-remove-confirm")
        ui.tap("remove-understand")
        if (!ui.eventually(Ui.SHORT, 300) { ui.find("confirm-exit", 300)?.isEnabled == true }) {
            fail("confirm-exit did not enable after 'I understand': ${ui.screen()}")
        }
        ui.tap("confirm-exit")
        val removedText = ui.str("ui_account_removed", name)
        // The notice is drawn in the app window above the destination (onboarding when this was the only account).
        val toast = toastShown(removedText)
        if (toast) ui.shot("15-removed-toast")
        val after = ui.first("startup-gateway", "startup-welcome", "onboarding-header", "startup-unlock-header", timeout = Ui.LONG)
            ?: fail("no start state after the removal: ${ui.screen()}")
        ui.assertNoErrorElements("the start state after the removal ('$after')")
        val stillListed = ui.eventually(5_000) { ui.hasExactText(name) || ui.hasExactText(short) }
        ui.shot("15-removed")
        if (stillListed) fail("the removed account '$name' ($short) is still offered: ${ui.screen()}")
        // The run's account is gone from this install: flows after this one report BLOCKED (no account) instead of failing
        // on the onboarding screen, and the flows that create their own accounts (f22, f23) start clean.
        RunCode.erase()
        RunState.clear()
        if (!toast) fail("the removed notice '$removedText' was not shown (the app went to '$after')")
        "account.remove_local accepted after 'I understand'; the removal notice named the account; " +
            "the app returned to '$after' and no longer offers '$name'"
    }

    // Flow 4 (receipts): the phone reads alice's message and alice's copy shows it read (CHAT-ACTIONS-01).

    @Test fun f16_readReceiptSeenByPeer() = flow("16-read-receipt") {
        val conversation = aliceConversation()
        ensureShell()
        ui.tap("shell-tabs-0")
        val text = "rr-read-" + token()
        val sent = control.rf("alice", "conversation", "send", "--conversation", conversation, "--text", text)
        if (sent.optInt("exit") != 0) {
            blocked(
                "alice: rf conversation send failed (exit ${sent.optInt("exit")}): ${sent.optString("stderr").takeLast(300)}"
            )
        }
        openConversation(conversation)
        ui.text(text, 60_000) ?: fail("alice's message did not appear on the phone: ${ui.screen()}")
        ui.shot("16-displayed")
        var states = "none"
        val read = ui.eventually(60_000, 3_000) {
            val now = receipts(aliceMessage(conversation, text))
            states = now.ifEmpty { listOf("none") }.joinToString(",")
            "read" in now
        }
        if (!read) fail("alice's copy shows no read receipt within 60 s after the phone displayed it (receipts: $states)")
        "the phone displayed alice's message and alice's copy shows it read (receipts: $states)"
    }

    // Flow 5 (invitation and leave): bob, not yet a contact of the phone, creates a group with the phone in it; the phone
    // gets an invitation, accepts it, then leaves the group; bob's roster no longer lists the phone. Run it before flow
    // 09, which makes bob a contact (a contact's group joins directly, without an invitation).

    @Test fun f17_invitationAcceptAndLeave() = flow("17-invitation-leave") {
        ensureShell()
        val notes = mutableListOf<String>()
        val commitment = RunState["commitment"] ?: blocked("needs flow 04 (the phone's identity commitment)")
        val device = phoneDevice()
        val card = ownCard()
        val bob = control.config().getJSONObject("peers").getJSONObject("bob")
        // A contact's group joins directly and no invitation exists, so the flow only means something while bob is no
        // contact of this account yet (flow 09 makes him one).
        if (jsonRows(control.rf("bob", "contact", "list"), "contacts").any { it.optString("root_commitment") == commitment }) {
            blocked("bob is already a contact of this account, so his group joins directly; run this flow before flow 09 (groups)")
        }
        val carded = control.rf("bob", "contact", "add", "--card", card)
        notes += "bob took the phone's contact card (exit ${carded.optInt("exit")})"
        val group = UUID.randomUUID().toString()
        val created = control.rf("bob", "group", "create", "--group", group, "--creator", bob.getString("device_id"), timeoutSecs = 120)
        if (created.optInt("exit") != 0) {
            blocked(
                "bob: rf group create failed (exit ${created.optInt("exit")}): ${created.optString("stderr").takeLast(300)}"
            )
        }
        val added = control.rf(
            "bob", "group", "member", "add", "--group", group, "--member-device", device, "--member-principal-commitment", commitment,
            timeoutSecs = 120
        )
        if (added.optInt("exit") != 0) {
            blocked(
                "bob: rf group member add failed (exit ${added.optInt("exit")}): ${added.optString("stderr").takeLast(300)}"
            )
        }
        notes += "bob created a group and added the phone"
        ensureShell()
        ui.tap("shell-tabs-1")
        if (!ui.eventually(120_000, 3_000) { ui.find(group, 1_000) != null }) {
            fail("no invitation to bob's group reached the Groups tab within 120 s: ${ui.screen()}; ${notes.joinToString("; ")}")
        }
        val pending = ui.hasText(ui.str("groups_invitations"))
        ui.shot("17-invitation")
        notes += if (pending) "the invitation is listed under Invitations" else "the group is listed without an Invitations section"
        ui.tap(group)
        ui.tap("groups-invitation-accept", Ui.LONG)
        ui.tap("host-confirmation-confirm", Ui.SHORT)
        if (!ui.eventually(120_000, 4_000) { bobMembers(group).contains(device) }) {
            fail("bob's roster never listed the phone after it accepted: ${ui.screen()}; ${notes.joinToString("; ")}")
        }
        notes += "accepted; bob's roster lists the phone"
        ensureShell()
        ui.tap("shell-tabs-1")
        ui.tap(group, 30_000)
        if (!ui.scrollToTag("groups-leave")) fail("the group detail offers no Leave group: ${ui.screen()}")
        ui.tap("groups-leave", Ui.LONG)
        ui.shot("17-leave-confirm")
        ui.tap("host-confirmation-confirm", Ui.SHORT)
        if (!ui.eventually(120_000, 4_000) { !bobMembers(group).contains(device) }) {
            fail("bob's roster still lists the phone 120 s after it left: ${ui.screen()}; ${notes.joinToString("; ")}")
        }
        ui.shot("17-left")
        notes += "left; bob's roster no longer lists the phone"
        notes += acceptRequestFrom("bob")
        notes.joinToString("; ")
    }

    // Flow 15 (usernames): this account's username in settings and adding a contact by @name (OPEN-USERNAME-ABI-01).

    @Test fun f18_usernames() = flow("18-usernames") {
        ensureShell()
        openAccountSecurity()
        ui.tap("privacy")
        if (!reach("username")) fail("Privacy has no username row: ${ui.screen()}")
        val row = ui.need("username", Ui.LONG, "username row")
        val status = ui.eventually(30_000) { rowText(ui.find("username", 1_000) ?: row).contains("@") }
        val shown = rowText(ui.find("username") ?: row)
        ui.shot("18-username")
        ensureShell()
        ui.more("shell-more-contacts")
        ui.tap("contacts-add")
        val alice = peerName("alice")
        ui.fill(null, "@" + alice.lowercase().replace(Regex("[^a-z0-9_]"), ""))
        ui.tap("contacts-send")
        confirmIfAsked()
        Thread.sleep(3_000)
        val answer = ui.texts().take(300)
        ui.shot("18-add-by-name")
        val unavailable = ui.str("settings_username_unavailable", "\u0000").substringBefore('\u0000')
        if (shown.contains(unavailable)) {
            blocked("username directory not available to this account: settings shows '$shown'; adding @name answered: $answer")
        }
        if (!status) fail("the username row shows no name or state: '$shown'")
        "settings shows '$shown'; adding @name answered: $answer"
    }

    // Flow 20: the app lock on its cover. Steps 1 to 6 run in this process with the lock switched on. Steps 7 and 8
    // start with a process that was killed: am force-stop cannot run inside the suite (the suite runs in the app's own
    // process), so the script stops the app before each invocation and these steps run as the first flow of the next
    // invocations. The phase is kept in RunState: none, then APP_LOCK_LOCKED (step 7 next), then APP_LOCK_OFF (step 8
    // next), then none again when the flow has passed. Between the invocations the lock stays on: run f20 to the end
    // before the flows that expect no lock.

    @Test fun f20_appLock() = flow("20-app-lock") {
        val phase = RunState[APP_LOCK_PHASE]
        if (phase != null && !coldProcess) {
            throw FlowStop(
                "NOT RUN",
                "the app lock steps resume in a new app process (phase '$phase'): run f20 alone in its own invocation " +
                    "(scripts/realrun.sh --skip-build --no-install --tests \"f20\"); ${RunState[APP_LOCK_NOTES].orEmpty()}"
            )
        }
        when (phase) {
            null -> leaveAppLockOffOnFailure { appLockOnSteps() }
            APP_LOCK_LOCKED -> leaveAppLockOffOnFailure { appLockAfterRestart() }
            APP_LOCK_OFF -> appLockOffAfterRestart()
            else -> fail("unknown app lock phase '$phase'")
        }
    }

    /**
     * Runs [steps]; when they fail (a stop that is not the planned hand-over to the next invocation), the app lock is turned
     * off with the run's code before the failure is reported, so a failed phase never leaves a lock on for the flows after it.
     * The state of the screen at the failure is kept as evidence first, and the phase starts over.
     */
    private fun leaveAppLockOffOnFailure(steps: () -> Nothing): Nothing {
        try {
            steps()
        } catch (stop: FlowStop) {
            if (stop.status != "NOT RUN") appLockOffAfterFailure("20-app-lock-failed")
            throw stop
        } catch (error: Throwable) {
            appLockOffAfterFailure("20-app-lock-failed")
            throw error
        }
    }

    private fun appLockOffAfterFailure(evidenceName: String) {
        evidence(evidenceName)
        runCatching { turnAppLockOffWithRunCode() }
        RunState[APP_LOCK_PHASE] = ""
        RunState[APP_LOCK_NOTES] = ""
    }

    /**
     * The lock may be on from an earlier phase that failed: when the launched app shows the lock form, opens it with the run's
     * code and turns the lock off. Returns the note for the flow detail, or null when the app opened with no cover.
     */
    private fun clearStaleAppLock(): String? {
        ui.launch()
        if (!ui.eventually(6_000, 500) { ui.find("app-lock-code", 300) != null || ui.find("app-lock-retry", 300) != null }) return null
        lockForm()
        enterAppLockCode()
        turnAppLockOffWithRunCode()
        return "a stale app lock from an earlier phase was opened with the run's code and turned off"
    }

    /**
     * Settings > Privacy > App lock: turns the lock off. When the account-code sheet asks, the run's code is typed into it.
     * Fails unless the lock reads off afterwards (the switch is unchecked and the timeouts are disabled). Returns whether the
     * sheet asked; with [requireOn] a lock that is already off fails.
     */
    private fun turnAppLockOffWithRunCode(requireOn: Boolean = false): Boolean {
        if (ui.find("app-lock-code", 1_000) != null) enterAppLockCode()
        openAppLockPage()
        val switch = ui.need("app-lock-switch", Ui.LONG, "app lock switch")
        if (!switch.isChecked) {
            if (requireOn) fail("the app lock was already off before it was turned off: ${ui.screen()}")
            ensureShell()
            return false
        }
        ui.tap("app-lock-switch", Ui.LONG)
        val asked = ui.eventually(4_000, 300) { ui.windowNode("app-lock-reauth") != null }
        if (asked) enterReauthRunCode()
        if (!ui.eventually(Ui.LONG, 300) { ui.find("app-lock-switch", 300)?.isChecked == false }) {
            fail("the app lock is still on after the turn-off (the code was ${if (asked) "asked" else "not asked"}): ${ui.screen()}")
        }
        if (ui.find("app-lock-timeout:0", 300)?.isEnabled != false) {
            fail("the app lock timeouts stay enabled after the lock was turned off: ${ui.screen()}")
        }
        ensureShell()
        return asked
    }

    /** Settings > Privacy > App lock, from the settings root. */
    private fun openAppLockPage() {
        ensureShell()
        openAccountSecurity()
        ui.tap("privacy")
        ui.tap("app-lock")
    }

    /**
     * With the lock on and the timeout Immediately: a longer timeout asks for the account code. Cancel changes nothing
     * and shows nothing; a wrong code is refused with the wrong-code text and the timeout stays; the right code applies 15
     * minutes. Then Immediately again (a shorter timeout asks for nothing), so the steps after it run as before.
     */
    private fun longerTimeoutWithCode(): String {
        openAppLockPage()
        ui.need("app-lock-timeout:0", Ui.LONG, "app lock timeouts")
        // Cancel: the sheet closes, the timeout stays Immediately and no error text shows.
        ui.tap("app-lock-timeout:900000", Ui.LONG)
        if (!ui.eventually(Ui.LONG, 300) { ui.windowNode("app-lock-reauth") != null }) {
            fail("the longer timeout did not ask for the account code: ${ui.screen()}")
        }
        if (!ui.tapWindowNode("app-lock-cancel")) fail("the account-code sheet has no cancel button: ${ui.screen()}")
        if (!ui.eventually(Ui.LONG, 300) { ui.windowNode("app-lock-reauth") == null }) {
            fail("the account-code sheet stayed open after cancel: ${ui.screen()}")
        }
        ui.need("app-lock-timeout:0", Ui.LONG, "app lock timeouts after cancel")
        if (ui.find("app-lock-timeout:0", 300)?.let { it.isSelected || it.isChecked } != true) {
            fail(
                "cancel changed the timeout: ${ui.screen()}"
            )
        }
        if (ui.find("app-lock-wrong-code", 300) != null || ui.find("app-lock-not-changed", 300) != null) {
            fail("cancel showed an error text: ${ui.screen()}")
        }
        // A wrong code: the sheet closes with the wrong-code text, and the timeout stays Immediately.
        ui.tap("app-lock-timeout:900000", Ui.LONG)
        if (!ui.eventually(Ui.LONG, 300) { ui.windowNode("app-lock-reauth") != null }) {
            fail("the longer timeout did not ask for the account code again: ${ui.screen()}")
        }
        val old = RunCode.load() ?: blocked("no saved run code on this install")
        val wrong = RunCode.next(old)
        old.fill('\u0000')
        try {
            typeReauthCode(wrong)
        } finally {
            wrong.fill('\u0000')
        }
        if (!ui.eventually(Ui.LONG, 300) { ui.find("app-lock-wrong-code", 300) != null }) {
            fail("a wrong code was not refused with the wrong-code text: ${ui.screen()}")
        }
        if (ui.find("app-lock-timeout:0", 300)?.let {
                it.isSelected || it.isChecked
            } != true
        ) {
            fail("a wrong code changed the timeout: ${ui.screen()}")
        }
        // The right code: the timeout becomes 15 minutes.
        ui.tap("app-lock-timeout:900000", Ui.LONG)
        if (!ui.eventually(Ui.LONG, 300) { ui.windowNode("app-lock-reauth") != null }) {
            fail("the longer timeout did not ask for the account code a third time: ${ui.screen()}")
        }
        enterReauthRunCode()
        if (!ui.eventually(Ui.LONG, 300) { ui.find("app-lock-timeout:900000", 300)?.let { it.isSelected || it.isChecked } == true }) {
            fail("the right code did not apply the 15 minute timeout: ${ui.screen()}")
        }
        if (ui.find("app-lock-wrong-code", 300) != null) fail("the right code still shows the wrong-code text: ${ui.screen()}")
        // Back to Immediately: a shorter timeout asks for nothing.
        ui.tap("app-lock-timeout:0", Ui.LONG)
        if (ui.eventually(1_500, 300) { ui.windowNode("app-lock-reauth") != null }) {
            fail("a shorter timeout asked for the account code: ${ui.screen()}")
        }
        if (!ui.eventually(Ui.LONG, 300) { ui.find("app-lock-timeout:0", 300)?.let { it.isSelected || it.isChecked } == true }) {
            fail("the shorter timeout did not apply: ${ui.screen()}")
        }
        ensureShell()
        return "a longer timeout asked for the code; cancel changed nothing and showed nothing; a wrong code was refused " +
            "with the wrong-code text; the right code applied 15 minutes; Immediately again asked for no code"
    }

    /**
     * Types the run's code on the account-code sheet (a dialog window: its keys are found in any window) and confirms it.
     * The digits are never logged or put in a message; the caller wipes its array.
     */
    private fun typeReauthCode(code: CharArray) {
        for (digit in code) {
            if (!ui.tapWindowNode("app-lock-code-key-$digit", Ui.SHORT)) {
                fail("the account-code sheet has no key to type on: ${ui.screen()}")
            }
        }
        if (!ui.tapWindowNode("app-lock-confirm", Ui.SHORT)) fail("the account-code sheet did not enable confirm: ${ui.screen()}")
    }

    /** Types the run's code on the account-code sheet and confirms it; the loaded code is wiped after use. */
    private fun enterReauthRunCode() {
        val code = RunCode.load() ?: blocked("no saved run code on this install")
        try {
            typeReauthCode(code)
        } finally {
            code.fill('\u0000')
        }
    }

    /** Steps 1 to 6: the lock is off by default; then on with timeout Immediately; the lock form; back; relocks; a menu. */
    private fun appLockOnSteps(): Nothing {
        val conversation = aliceConversation()
        val alice = peerName("alice")
        val name = RunState["name"].orEmpty()
        val notes = mutableListOf<String>()
        clearStaleAppLock()?.let { notes += it }
        ensureShell()
        openConversation(conversation)
        // 1. Lock off by default: background, relaunch, no lock form, the same chat.
        // The header names the peer before HOME, so a failure after the relaunch means the name was lost on resume.
        if (!ui.hasText(alice)) fail("before HOME the chat header does not show $alice (never named): ${ui.screen()}")
        ui.device.pressHome()
        Thread.sleep(BACKGROUND_WAIT)
        ui.launch()
        ui.need("composer", Ui.LONG, "chat after relaunch")
        Thread.sleep(2_000)
        if (ui.find("app-lock-code", 1_000) != null) fail("the app lock is on before it was switched on: ${ui.screen()}")
        if (!ui.hasText(alice)) fail("after relaunch the chat header does not show $alice (lost on resume): ${ui.screen()}")
        notes += "lock off by default: relaunch opened the chat with no lock form"
        // 2. Settings > Privacy > App lock: on, timeout Immediately; the biometric row is disabled.
        ensureShell()
        openAccountSecurity()
        ui.tap("privacy")
        ui.tap("app-lock")
        ui.tap("app-lock-switch", Ui.LONG)
        ui.tap("app-lock-timeout:0", Ui.LONG)
        val biometric = ui.need("app-lock-biometric", Ui.LONG, "biometric row")
        if (biometric.isEnabled) fail("the biometric unlock row is enabled; it must be disabled until the core offers it")
        notes += "app lock on with timeout Immediately; biometric row disabled"
        notes += longerTimeoutWithCode()
        ensureShell()
        openConversation(conversation)
        // 3. Background, return: the lock form only, no account or chat text; a wrong code is refused.
        ui.device.pressHome()
        Thread.sleep(BACKGROUND_WAIT)
        ui.launch()
        lockForm()
        ui.shot("20-locked")
        // The cover names its own account; nothing else of the account, such as the peer's name, shows.
        if (alice.isNotEmpty() && ui.hasText(alice)) fail("the lock form shows the peer's name")
        if (name.isNotEmpty() && ui.find("app-lock-name", 1_000)?.text != name) fail("the lock form does not name its account")
        val old = RunCode.load() ?: blocked("no saved run code on this install")
        val wrong = RunCode.next(old)
        old.fill('\u0000')
        try {
            ui.keys("app-lock-code", wrong)
        } finally {
            wrong.fill('\u0000')
        }
        ui.tap("app-lock-unlock")
        if (!ui.eventually(Ui.LONG) { ui.find("app-lock-notice", 300)?.text in wrongCodeTexts() }) {
            fail("a wrong code was not refused with the wrong-code text: ${ui.screen()}")
        }
        notes += "lock form names only its own account; a wrong code is refused"
        // 4. BACK with the keyboard up: the form keeps its content and stays; the run's code then opens the same chat.
        val right = RunCode.load() ?: blocked("no saved run code on this install")
        try {
            ui.keys("app-lock-code", right)
        } finally {
            right.fill('\u0000')
        }
        ui.device.pressBack()
        Thread.sleep(1_000)
        if (ui.find("app-lock-code", 2_000) == null) fail("BACK on the lock form left it: ${ui.screen()}")
        ui.tap("app-lock-unlock")
        appLockOpened()
        sameChat(alice)
        notes += "BACK kept the lock form and its code; the run's code opened the same chat"
        // 5. Lock and unlock twice more, each time the same chat.
        repeat(2) { round ->
            relockAndUnlock(alice)
            notes += "relock ${round + 2}: the same chat"
        }
        // 6. A message menu open when the app is backgrounded: only the lock form, and the menu is gone after the unlock.
        openConversation(conversation)
        val marker = "rr-lock-" + token()
        send(marker)
        openActions(marker)
        ui.device.pressHome()
        Thread.sleep(BACKGROUND_WAIT)
        ui.launch()
        lockForm()
        if (ui.find("message-menu", 1_000) != null) fail("the message menu shows on the lock form: ${ui.screen()}")
        if (ui.hasText(marker)) fail("a message text shows on the lock form: ${ui.screen()}")
        enterAppLockCode()
        if (ui.find("message-menu", 2_000) != null) fail("the message menu is still open after the unlock: ${ui.screen()}")
        sameChat(alice)
        notes += "menu open on background: only the lock form shown; the menu is gone after the unlock"
        if (args.coverChecks) notes += coverChecksInChat(conversation, marker)
        RunState[APP_LOCK_NOTES] = notes.joinToString("; ")
        RunState[APP_LOCK_PHASE] = APP_LOCK_LOCKED
        throw FlowStop(
            "NOT RUN",
            "steps 1 to 6 PASS (${notes.joinToString("; ")}); steps 7 and 8 need a new app process: run f20 alone in its own " +
                "invocation (scripts/realrun.sh --skip-build --no-install --tests \"f20\")"
        )
    }

    /** Step 7: the killed app opens on the lock form; the run's code opens the shell with the account's data. */
    private fun appLockAfterRestart(): Nothing {
        val conversation = aliceConversation()
        val alice = peerName("alice")
        ui.launch()
        lockForm()
        ui.shot("20-restart-locked")
        if (ui.hasText(alice)) fail("after a force-stop the lock form shows $alice: ${ui.screen()}")
        enterAppLockCode()
        ensureShell()
        ui.tap("shell-tabs-0")
        ui.need("conversation-$conversation", Ui.LONG, "conversation row after the unlock")
        val notes = RunState[APP_LOCK_NOTES].orEmpty() +
            "; after a force-stop the lock form came first; the run's code opened the shell with the account's conversation"
        // Step 8, part 1: turn the lock off with the run's code when the sheet asks for it; both outcomes are recorded.
        val asked = turnAppLockOffWithRunCode(requireOn = true)
        RunState[APP_LOCK_NOTES] = notes + "; turned off: the code was ${if (asked) "asked" else "not asked"}"
        RunState[APP_LOCK_PHASE] = APP_LOCK_OFF
        throw FlowStop(
            "NOT RUN",
            "step 7 PASS and the lock is off (${RunState[APP_LOCK_NOTES]}); step 8 needs a new app process: run f20 alone " +
                "in its own invocation (scripts/realrun.sh --skip-build --no-install --tests \"f20\")"
        )
    }

    /** Step 8, part 2: after the force-stop the app opens with no cover. */
    private fun appLockOffAfterRestart(): String {
        // A lock that is on here was not turned off by the phase before (it failed): open it, turn it off, note it, go on.
        val stale = clearStaleAppLock()
        ensureShell()
        val notes = RunState[APP_LOCK_NOTES].orEmpty() +
            (stale?.let { "; $it" } ?: "; after a force-stop and relaunch the app opened with no cover")
        RunState[APP_LOCK_PHASE] = ""
        RunState[APP_LOCK_NOTES] = ""
        return notes
    }

    /** The lock form once it is up; the cover may first show its retry action while the lock state is read. */
    private fun lockForm(): UiObject2 {
        val end = System.currentTimeMillis() + Ui.LONG
        while (System.currentTimeMillis() < end) {
            ui.find("app-lock-code", 300)?.let { return it }
            if (ui.find("app-lock-retry", 300) != null) ui.tap("app-lock-retry")
            Thread.sleep(300)
        }
        fail("the app lock form did not show: ${ui.screen()}")
    }

    /** Types the run's code into the lock form and taps unlock. The caller checks the result. */
    private fun enterAppLockCode() {
        val code = RunCode.load() ?: blocked("no saved run code on this install")
        try {
            ui.keys("app-lock-code", code)
        } finally {
            code.fill('\u0000')
        }
        ui.tap("app-lock-unlock")
        appLockOpened()
    }

    /** The lock form is gone: the cover released the app. */
    private fun appLockOpened() {
        if (!ui.eventually(Ui.LONG) { ui.find("app-lock-code", 300) == null }) {
            fail("the app lock did not open with the run's code: ${ui.screen()}")
        }
    }

    /** The chat with [alice] is open again after an unlock (the composer and the chat header). */
    private fun sameChat(alice: String) {
        if (ui.find("composer", Ui.LONG) == null || !ui.hasText(alice)) {
            fail("after the unlock the app did not show the chat with $alice: ${ui.screen()}")
        }
    }

    /** Background for the timeout, return to the lock form, and unlock with the run's code. */
    private fun relockAndUnlock(alice: String) {
        ui.device.pressHome()
        Thread.sleep(BACKGROUND_WAIT)
        ui.launch()
        lockForm()
        enterAppLockCode()
        sameChat(alice)
    }

    /** This phone's device id, from My devices (public). */
    private fun phoneDevice(): String {
        RunState["device"]?.let { return it }
        ensureShell()
        openSettings()
        ui.tap("devices")
        val current = ui.str("settings_current_device")
        var device: String? = null
        ui.eventually(30_000) {
            device = ui.device.findObjects(By.pkg(ui.packageName).res(java.util.regex.Pattern.compile("device-.+")))
                .firstOrNull { row -> rowText(row).contains(current) }?.resourceName
            device != null
        }
        val found = device ?: fail("My devices lists no current device: ${ui.screen()}")
        RunState["device"] = found
        return found
    }

    /** The phone's own contact card text, read through Share on My contact card (the sheet never opens). */
    private fun ownCard(): String {
        ensureShell()
        openAccountSecurity()
        ui.tap("my-card")
        ui.need("my-card-text", Ui.LONG, "contact card text")
        if (!ui.scrollTo("my-card-share")) fail("My contact card has no Share action: ${ui.screen()}")
        val shared = ui.captureShare { ui.tap("my-card-share") }
        return Regex("ramflux-card:v[0-9]+:[A-Za-z0-9_=.-]+").find(shared.orEmpty())?.value
            ?: fail("Share on My contact card handed over no card text: ${ui.screen()}")
    }

    /** The device ids in bob's roster of [group] (`member_roster`; excluded devices are not members). */
    private fun bobMembers(group: String): List<String> {
        val roster = control.rf("bob", "group", "members", "--group", group).optJSONObject("json")?.optJSONArray("member_roster")
            ?: return emptyList()
        return (0 until roster.length()).mapNotNull { roster.optJSONObject(it)?.optJSONObject("identity")?.optString("device_id") }
    }

    /** Accepts [peer]'s pending contact request on the phone, when there is one (Contacts, Strangers). */
    private fun acceptRequestFrom(peer: String): String {
        val name = peerName(peer)
        ensureShell()
        ui.more("shell-more-contacts")
        ui.find("tab:STRANGERS", 5_000)?.press() ?: return "no Strangers tab"
        val row = ui.text(name, 20_000) ?: return "no pending request from $peer on the phone"
        row.press()
        ui.tap("contacts-accept", Ui.LONG)
        confirmIfAsked()
        return "the phone accepted $peer's contact request"
    }

    /** Brings the app to its unlocked shell with the tab bar shown. */
    private fun ensureShell() {
        if (!ui.foreground()) ui.launch() else ui.portrait()
        repeat(6) {
            when (
                ui.first(
                    "app-lock-code",
                    "app-lock-retry",
                    "shell-tabs",
                    "startup-unlock-header",
                    "startup-details-header",
                    "startup-info-header",
                    "unlock-account-name",
                    timeout = 3_000
                )
            ) {
                "shell-tabs" -> return
                null -> {
                    if (ui.find("host-confirmation-deny", 500) != null) ui.tap("host-confirmation-deny") else ui.device.pressBack()
                    if (!ui.foreground()) ui.launch()
                }
                else -> unlock()
            }
        }
        ui.need("shell-tabs", Ui.SHORT, "unlocked shell")
    }

    /** Walks the locked screens to the code page and unlocks with the run's code. */
    private fun unlock() {
        val end = System.currentTimeMillis() + Ui.LONG
        while (System.currentTimeMillis() < end) {
            // The locked screens by their headers: A01 (account offered), its details, the unlock information.
            when (
                ui.first(
                    // The app lock cover first: the shell stays composed under it.
                    "app-lock-code",
                    "app-lock-retry",
                    "shell-tabs",
                    "composer",
                    "unlock-account-name",
                    "startup-info-header",
                    "startup-details-header",
                    "startup-unlock-header",
                    "shell-locked",
                    "onboarding-header",
                    timeout = Ui.SHORT
                )
            ) {
                // The cover released the app: it comes back on the screen open before the lock (the App lock page here).
                "app-lock-code" -> {
                    enterAppLockCode()
                    return
                }
                "app-lock-retry" -> ui.tap("app-lock-retry")
                "shell-tabs", "composer" -> return
                "startup-unlock-header" -> ui.tap("startup-unlock-continue")
                "shell-locked" -> ui.tap("shell-locked-unlock")
                "startup-details-header" -> ui.tap("startup-view-unlock")
                "startup-info-header" -> ui.tap("startup-unlock-code")
                // After a lock from settings the account chooser offers the locked account by name.
                "onboarding-header" -> lockedAccountRow()?.press() ?: fail("the account chooser offers no account: ${ui.screen()}")
                "unlock-account-name" -> {
                    val code = RunCode.load() ?: blocked("no saved run code on this install")
                    try {
                        ui.keys("unlock-code", code)
                    } finally {
                        code.fill('\u0000')
                    }
                    ui.tap("unlock-account")
                    // The shell, or the screen that was open before the lock (it comes back after the unlock): done once
                    // no locked screen is left.
                    val locked =
                        listOf(
                            "app-lock-code",
                            "unlock-account-name",
                            "onboarding-header",
                            "startup-unlock-header",
                            "startup-details-header",
                            "startup-info-header"
                        )
                    if (ui.eventually(
                            Ui.LONG
                        ) { ui.foreground() && locked.none { tag -> ui.find(tag, 300) != null } && ui.ids().isNotEmpty() }
                    ) {
                        ui.shot("unlocked")
                        return
                    }
                    fail("unlock with the run's code did not open the shell: ${ui.screen()}")
                }
                null -> fail("no unlock step on screen: ${ui.screen()}")
            }
            Thread.sleep(500)
        }
        fail("unlock did not finish within ${Ui.LONG / 1000} s: ${ui.screen()}")
    }

    /** True when [text] appears on the screen (the app window's removal notice, or any window) within the short timeout. */
    private fun toastShown(text: String): Boolean =
        ui.device.wait(androidx.test.uiautomator.Until.hasObject(By.textContains(text)), Ui.SHORT)

    private fun lockedAccountRow(): UiObject2? =
        ui.device.findObjects(By.pkg(ui.packageName).res(java.util.regex.Pattern.compile("account-.+"))).firstOrNull()

    private fun openSettings() {
        ui.more("shell-more-settings")
    }

    /**
     * Settings > Account and security. Settings may reopen on this page; from the root the row is tapped again while the
     * root is still shown (a tap that lands while the root's first read is still running is lost: see [Ui.open]).
     */
    private fun openAccountSecurity() {
        openSettings()
        if (ui.find("change-code", 1_500) != null) return
        ui.open("account-security", "change-code")
        ui.need("change-code", Ui.SHORT, "Account and security")
    }

    /**
     * The phone pins [peer]'s home node from the peer's card: the SDK refuses media to a contact known only by a lookup
     * (typed authority_unavailable) until the sender has imported that contact's card (contact.add with the card).
     */
    private fun importCard(peer: String): String {
        val card = control.rf(peer, "contact", "card").optJSONObject("json")?.optString("card").orEmpty()
        if (!card.startsWith("ramflux-card:")) return "$peer's contact card could not be read"
        ensureShell()
        ui.more("shell-more-contacts")
        ui.tap("contacts-add")
        ui.fill(null, card)
        ui.tap("contacts-send")
        confirmIfAsked()
        ui.shot("card-$peer")
        return "the phone imported $peer's contact card"
    }

    /**
     * The phone's own contact card goes to [peer] (so the peer's record of the phone names its home node) and the
     * phone imports the peer's card: media in either direction needs both.
     */
    private fun exchangeCards(peer: String, shot: String? = null): String {
        ensureShell()
        openAccountSecurity()
        ui.tap("my-card")
        ui.need("my-card-text", Ui.LONG, "contact card text")
        shot?.let(ui::shot)
        // The card is drawn in short runs; Share hands over the whole text, read here without opening the sheet.
        if (!ui.scrollTo("my-card-share")) fail("My contact card has no Share action: ${ui.screen()}")
        val shared = ui.captureShare { ui.tap("my-card-share") }
        val card = Regex("ramflux-card:v[0-9]+:[A-Za-z0-9_=.-]+").find(shared.orEmpty())?.value
            ?: fail("Share on My contact card handed over no card text: ${ui.screen()}")
        val added = control.rf(peer, "contact", "add", "--card", card)
        val sent = if (added.optInt("exit") == 0) {
            "$peer added the phone's contact card"
        } else {
            "$peer: rf contact add --card exit ${added.optInt("exit")}: ${added.optString("stderr").takeLast(200)}"
        }
        return sent + "; " + importCard(peer)
    }

    /** Scrolls [tag] into view, again when the list recomposed under the scroll (a stale node). */
    private fun reach(tag: String): Boolean {
        repeat(3) {
            try {
                return ui.scrollTo(tag)
            } catch (_: androidx.test.uiautomator.StaleObjectException) {
                ui.device.waitForIdle()
            }
        }
        return false
    }

    private fun confirmIfAsked() {
        ui.find("host-confirmation-confirm", 3_000)?.press()
        ui.device.waitForIdle()
    }

    /** Adds [peer] by principal id unless listed already; the peer accepts with rf. Returns the peer's row for the phone. */
    private fun addContact(peer: String): JSONObject {
        val name = RunState["name"] ?: blocked("needs flow 01 (display name)")
        ui.more("shell-more-contacts")
        val listed = ui.text(peerName(peer), 5_000) != null
        if (!listed) {
            ui.tap("contacts-add")
            ui.fill(null, peerArg(peer, "principal"))
            ui.tap("contacts-send")
            confirmIfAsked()
            ui.shot("contact-request-$peer")
        }
        var request: JSONObject? = null
        if (!ui.eventually(90_000, 3_000) {
                request = jsonRows(control.rf(peer, "contact", "list"), "contacts").firstOrNull { it.optString("display_name") == name }
                request != null
            }
        ) {
            fail("$peer never saw a contact request from $name; phone: ${ui.screen()}")
        }
        val row = request!!
        RunState["principal"] = row.optString("principal_id")
        RunState["commitment"] = row.optString("root_commitment")
        if (row.optString("state") != "accepted") {
            val accepted = control.rf(peer, "contact", "accept", "--principal", row.optString("principal_id"))
            if (accepted.optInt("exit") != 0) {
                blocked(
                    "$peer: rf contact accept failed (exit ${accepted.optInt("exit")}): ${accepted.optString("stderr").takeLast(300)}"
                )
            }
        }
        // The add page stays open after the request; the list is one back away. Back may first close the keyboard, so
        // back is pressed while the add page is the screen; once the list's add button shows (also while the add page
        // is still leaving) no further back is pressed, which would leave Contacts.
        repeat(3) {
            if (ui.first("contacts-add", "contacts-send", timeout = 3_000) != "contacts-send") return@repeat
            ui.device.pressBack()
            ui.device.waitForIdle()
        }
        if (!ui.eventually(90_000, 3_000) {
                if (ui.hasText(peerName(peer))) {
                    true
                } else {
                    // The list refreshes by pulling it down (there is no refresh button).
                    ui.device.swipe(
                        ui.device.displayWidth / 2,
                        ui.device.displayHeight / 3,
                        ui.device.displayWidth / 2,
                        ui.device.displayHeight * 2 / 3,
                        24
                    )
                    false
                }
            }
        ) {
            fail("$peer did not appear in the phone's contacts after accepting: ${ui.screen()}")
        }
        return row
    }

    private fun openContactRow(peer: String) {
        ui.text(peerName(peer), Ui.SHORT)?.press() ?: fail("no contact row for $peer")
        ui.need("security-section", Ui.SHORT, "contact detail")
    }

    private fun aliceConversation(): String {
        RunState["conversation"]?.let { return it }
        val commitment = RunState["commitment"] ?: blocked("needs flow 04 (contact with alice)")
        val derived = control.dmConversation(commitment, peerArg("alice", "commitment"))
        if (!derived.startsWith("dm:")) fail("could not derive the dm conversation id")
        RunState["conversation"] = derived
        return derived
    }

    private fun openConversation(id: String) {
        if (ui.find("composer", 1_000) != null && ui.find("conversation-$id", 500) == null && ui.hasText(peerName("alice"))) return
        ensureShell()
        ui.tap("shell-tabs-0")
        ui.tap("conversation-$id", 30_000)
        ui.need("composer", 20_000, "chat composer")
    }

    private fun returnToChat(id: String) {
        repeat(3) {
            if (ui.find("composer", 2_000) != null) return
            if (ui.find("viewer-close", 500) != null) ui.tap("viewer-close") else ui.device.pressBack()
            if (!ui.foreground()) ui.launch()
        }
        openConversation(id)
    }

    private fun send(text: String) {
        ui.fill("composer", text)
        ui.tap("composer-send")
    }

    private fun openActions(fragment: String) {
        repeat(2) {
            val bubble = ui.text(fragment, 20_000) ?: fail("no bubble with '$fragment'")
            ui.longPress(bubble)
            if (ui.find("message-menu", Ui.SHORT) != null) return
        }
        fail("a long press on the bubble '$fragment' did not open the message actions; ${ui.screen()}")
    }

    /** Own bubbles sit on the trailing (end) half of the timeline. */
    private fun ownSide(fragment: String): Boolean {
        val bubble = ui.text(fragment, 10_000) ?: return false
        val width = ui.device.displayWidth
        val bounds = bubble.visibleBounds
        return bounds.right > width * 3 / 4 && bounds.left > width / 8
    }

    private fun rowText(row: UiObject2): String = (
        listOf(row) + row.children + row.children.flatMap {
            it.children
        }
        ).flatMap { listOfNotNull(it.text, it.contentDescription) }.joinToString(" ")

    private fun peerName(peer: String): String = control.config().getJSONObject("peers").getJSONObject(peer).getString("display_name")

    private fun peerArg(peer: String, field: String): String = args.peer(peer, field).ifEmpty { fail("missing peer argument $peer $field") }

    private fun jsonRows(result: JSONObject, key: String): List<JSONObject> {
        val rows = result.optJSONObject("json")?.optJSONArray(key) ?: return emptyList()
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
    }

    private fun aliceMessages(conversation: String): List<JSONObject> =
        jsonRows(control.rf("alice", "dm", "read", "--conversation", conversation, "--limit", "100"), "messages")

    private fun messageText(row: JSONObject): String =
        row.optJSONObject("content")?.optJSONObject("message")?.optString("text")?.takeIf { it.isNotEmpty() } ?: row.optString("text")

    private fun aliceMessage(conversation: String, fragment: String): JSONObject? = aliceMessages(conversation).firstOrNull {
        messageText(it).contains(fragment)
    }

    private fun receipts(row: JSONObject?): List<String> {
        val list = row?.optJSONArray("receipts") ?: return emptyList()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it)?.optString("state") }
    }

    private fun groupTexts(peer: String, group: String, conversation: String): List<String> {
        val value = control.rf(peer, "group", "read", "--group", group, "--conversation", conversation)
        return jsonRows(value, "messages").map(::messageText) + value.optString("stdout")
    }

    private fun token() = UUID.randomUUID().toString().take(8)

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** A small deterministic RGB PNG (64 by 64 gradient). */
    private fun testPng(): ByteArray {
        val bitmap = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        for (x in 0 until 64) for (y in 0 until 64) bitmap.setPixel(x, y, android.graphics.Color.rgb(x * 4, y * 4, (x + y) * 2))
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    // Flow 21: the card gallery (test and realrun builds only; the release build has no such activity). It lists every
    // fixture id and scenario, each drawn by the card renderer from the standalone card runtime. Run conformance runs
    // checks A to C over the fixtures and writes card-conformance.json on the phone; the flow sends that report to the
    // control server (artifacts/card-conformance.json) and keeps screenshots of the gallery. Any FAIL fails the flow.
    @Test fun f21_cardGallery() = flow("21-card-gallery", needsAccount = false) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName(context.packageName, CARD_GALLERY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        if (ui.find("card-gallery", 20_000) == null) fail("the card gallery did not open: ${ui.screen()}")
        if (ui.texts().contains(ui.str("card_gallery_runtime_missing"))) {
            fail("this build has no card runtime fixture library (build with RAMFLUX_CARD_FIXTURE=1 before the realrun build)")
        }
        ui.shot("21-gallery-open")
        ui.tap("card-gallery-run", 10_000)
        // A tap on Run is sometimes lost (or the activity is recreated under it): when the summary is still empty and the
        // button is enabled after a short wait, tap once more and say so.
        val summaryEmpty = { ui.find("card-gallery-summary", 1_000)?.text.orEmpty().isEmpty() }
        var retapped = false
        Thread.sleep(RUN_RETAP_WAIT)
        if (summaryEmpty() && ui.find("card-gallery-run", 1_000)?.isEnabled == true) {
            retapped = true
            control.log("f21: the summary was still empty ${RUN_RETAP_WAIT / 1000} s after Run with the button enabled: tapped Run again")
            ui.tap("card-gallery-run", 10_000)
        }
        val finished = ui.eventually(300_000, every = 2_000) { ui.find("card-gallery-summary")?.text.orEmpty().contains("checks") }
        if (!finished) fail("conformance did not finish within 300 s: ${ui.screen()}")
        val summary = ui.find("card-gallery-summary")?.text.orEmpty()
        val report = File(context.cacheDir, "card-conformance.json").readBytes()
        control.artifact("card-conformance.json", report)
        File(context.cacheDir, "card-host-slots.json").takeIf { it.isFile }?.let {
            control.artifact("card-host-slots.json", it.readBytes())
        }
        val records = JSONArray(report.decodeToString())
        val failed = (0 until records.length()).map { records.getJSONObject(it) }.filter { !it.getBoolean("pass") }
        ui.shot("21-gallery-conformance")
        val device = ui.device
        val x = device.displayWidth / 2
        repeat(GALLERY_PAGES) { page ->
            device.swipe(x, device.displayHeight * 4 / 5, x, device.displayHeight / 5, 25)
            Thread.sleep(600)
            ui.shot("21-gallery-${page + 1}")
        }
        // Dark: the same gallery with the Dark switch on; the runtime presents the dark theme to every held card. The
        // list is left on the Image cards by the pages above, so it goes back to the top before the switch is looked for.
        if (ui.find("card-gallery", 10_000) == null) fail("the card gallery is not in front after the conformance pages: ${ui.screen()}")
        ui.scrollToTop()
        if (!ui.scrollToTag("card-gallery-dark")) fail("the card gallery has no Dark switch: ${ui.screen()}")
        ui.tap("card-gallery-dark", 10_000)
        Thread.sleep(600)
        repeat(DARK_PAGES) { page ->
            ui.shot("21-gallery-dark-${page + 1}")
            device.swipe(x, device.displayHeight * 4 / 5, x, device.displayHeight / 5, 25)
            Thread.sleep(600)
        }
        device.pressBack()
        if (failed.isNotEmpty()) {
            fail(
                "${failed.size} of ${records.length()} checks FAIL ($summary): " +
                    failed.take(20).joinToString("; ") { "${it.getString("id")} ${it.getString("check")} ${it.getString("detail")}" }
            )
        }
        "${records.length()} checks, all PASS ($summary); report kept as artifacts/card-conformance.json; screenshots 21-gallery-*" +
            if (retapped) "; Run was tapped a second time (first tap had no effect)" else ""
    }

    // Flows 25 to 28: the phone walk of the MLS M3 states on the realrun MLS gallery (fixtures F3-1 to F3-15, no node and no account
    // needed). Each flow walks its half (admin: W3-1 to W3-6; edge: W3-7 to W3-15) in one theme and both languages (en, zh-CN; the gallery
    // takes the language from its intent), keeps a screenshot per state as screenshots/mls-m3-<walk>-<state>-<language>-<theme>.png and
    // writes the call counters of every fixture to the control log. A step whose target is missing fails the flow.
    @Test fun f25_mlsGroupsAdminLight() = flow("25-mls-groups-admin-light", needsAccount = false) {
        mlsWalk(MlsWalkPart.ADMIN, dark = false)
    }

    @Test fun f26_mlsGroupsAdminDark() = flow("26-mls-groups-admin-dark", needsAccount = false) {
        mlsWalk(MlsWalkPart.ADMIN, dark = true)
    }

    @Test fun f27_mlsGroupsEdgeLight() = flow("27-mls-groups-edge-light", needsAccount = false) {
        mlsWalk(MlsWalkPart.EDGE, dark = false)
    }

    @Test fun f28_mlsGroupsEdgeDark() = flow("28-mls-groups-edge-dark", needsAccount = false) {
        mlsWalk(MlsWalkPart.EDGE, dark = true)
    }

    private fun mlsWalk(part: MlsWalkPart, dark: Boolean): String {
        val counts = MLS_WALK_LOCALES.map { locale -> locale to MlsGroupWalk(ui, control, locale, dark).run(part) }
        ui.device.pressBack()
        return counts.joinToString("; ") { (locale, states) -> "$locale: $states states" } +
            " (${if (dark) "dark" else "light"}); screenshots mls-m3-*"
    }

    // Flow 22: an app-locked account whose code attempts are exhausted, on the lock cover. The
    // recovery phrase and the account code exist only in this process (secure fields, nothing in the accessibility tree),
    // so the flow creates its own throwaway account, keeps the phrase and the code in memory only (never logged, saved or
    // shown on a screenshot) and runs the whole path in one process: 10 wrong codes with the escalating waits (30, 60, 120,
    // 240, 480 s) and the exhausted page, also after a relaunch; recovery with the phrase and a wrong code (still locked);
    // recovery with the phrase and the right code (unlocked, the lock still on); exhaust again; remove from this device
    // (the confirmation dialog, cancel, confirm). It runs about 50 minutes: the waits alone are two rounds of 15.5 minutes
    // plus up to 8 minutes each after the two recoveries. Run it alone, in its own invocation, as a background command: it
    // is longer than a ten-minute command. It needs a fresh install with no account (one account is enough for it): it
    // creates the one throwaway account itself through the onboarding path of flow 01 and removes it at the end.

    @Test fun f22_exhaustRecoverRemove() = flow("22-exhaust-recover-remove", needsAccount = false) {
        val name = "Phone Throwaway " + token()
        val notes = mutableListOf<String>()
        val secrets = createThrowawayAccount(name) {
            blocked("run f22 alone on a fresh install (scripts/realrun.sh … --tests f22 without --no-install, after uninstall)")
        }
        try {
            appLockOnForThrowaway()
            notes += "throwaway account created; app lock on with timeout Immediately"
            // Step 1: lock, ten wrong codes, the exhausted page, also after a relaunch.
            relaunch()
            lockForm()
            ui.assertNoErrorElements("the lock form")
            assertCoverShortId("the lock form")
            ui.shot("22-lock-form")
            var lastFailureAt = exhaustWithWrongCodes(secrets.code, detailed = true, notes = notes)
            assertExhaustedPage(name)
            ui.shot("22-exhausted")
            relaunch()
            assertExhaustedPage(name)
            ui.shot("22-exhausted-relaunched")
            notes += "exhausted page after the 10th wrong code and after a relaunch: restore and remove offered, no code field"
            // Step 2: the right phrase and a WRONG code: refused, still locked.
            val wrong = RunCode.next(secrets.code)
            try {
                when (recoverOnExhaustedPage(secrets.phrase, wrong)) {
                    RecoveryOutcome.WRONG_CODE -> notes += "recovery with a wrong code: wrong-code notice on the exhausted page"
                    RecoveryOutcome.RETRY_LATER -> {
                        notes += "recovery with a wrong code: the phrase was accepted and the wait of the 10th failure still ran"
                        waitOutPhraseAcceptedWait()
                        ui.keys("app-lock-code", wrong)
                        submitCoverCode()
                        // The granted try is the recovery's code check: its wrong code reads as the recovery's.
                        val wrongTexts = wrongCodeTexts()
                        val refused = ui.eventually(Ui.LONG) { ui.find("app-lock-notice", 300)?.text in wrongTexts }
                        if (!refused) {
                            fail(
                                "the granted code try with a wrong code was not refused with the wrong-code text: ${ui.screen()}"
                            )
                        }
                        notes += "the one granted try with a wrong code was refused"
                    }
                    RecoveryOutcome.UNLOCKED -> fail("recovery with a wrong account code opened the account")
                }
            } finally {
                wrong.fill('\u0000')
            }
            val notice = ui.find("app-lock-notice", Ui.SHORT)?.text.orEmpty()
            if (notice != ui.str("app_lock_code_wrong")) {
                fail("the wrong code was not refused with a wrong-code notice: ${ui.screen()}")
            }
            // The one expected error: the wrong-code line, directly above Recover.
            assertExhaustedPage(name, notice = ui.str("app_lock_code_wrong"))
            ui.shot("22-recover-wrong-code")
            lastFailureAt = System.currentTimeMillis()
            // Step 3: the right phrase and the right code, after the wait of the last failure: unlocked, the lock still on.
            waitUntilAfter(lastFailureAt, EXHAUST_WAITS_SECS.last() + 10)
            when (recoverOnExhaustedPage(secrets.phrase, secrets.code)) {
                RecoveryOutcome.UNLOCKED -> notes += "recovery with the phrase and the right code unlocked the account"
                RecoveryOutcome.RETRY_LATER -> {
                    notes += "recovery with the right code: the phrase was accepted, the wait still ran (waited it out)"
                    waitOutPhraseAcceptedWait()
                    ui.keys("app-lock-code", secrets.code)
                    submitCoverCode()
                }
                RecoveryOutcome.WRONG_CODE -> fail("recovery with the right phrase and the right code refused the code: ${ui.screen()}")
            }
            if (!ui.eventually(Ui.LONG, 500) { ui.find("app-lock-code", 300) == null && ui.find("app-lock-exhausted", 300) == null }) {
                fail("the cover is still up after a recovery with the right phrase and code: ${ui.screen()}")
            }
            openAppLockPageWithoutUnlock()
            ui.need("app-lock-switch", Ui.LONG, "app lock switch")
            // The page draws the switch before account.app_lock.state answers: wait for the read, not the first frame.
            if (!ui.eventually(Ui.LONG, 300) { ui.find("app-lock-switch", 300)?.isChecked == true }) {
                fail("the app lock setting is off after the recovery: ${ui.screen()}")
            }
            ui.shot("22-recovered-lock-still-on")
            notes += "the app lock setting is still on after the recovery"
            // Step 4: exhaust again, then remove from this device.
            relaunch()
            lockForm()
            exhaustWithWrongCodes(secrets.code, detailed = false, notes = notes)
            assertExhaustedPage(name)
            ui.shot("22-exhausted-again")
            notes += removeFromExhaustedPage(name)
            // Step 5: the onboarding "forget-account" button appears only after a non-code unlock failure of a locked
            // account (OnboardingViewModel.submitUnlock), which this flow cannot cause; recorded, not exercised.
            notes += "forget-account (onboarding) not reachable here: it shows only after an unlock refused for a reason that " +
                "is not a code refusal; the remove-dialog was exercised from the lock cover"
        } finally {
            secretScreen = false
            secrets.phrase.fill('\u0000')
            secrets.code.fill('\u0000')
        }
        notes.joinToString("; ")
    }

    // Flow 24: a fresh account that never turns the app lock on must never show an unlock page: after the background, Recents,
    // a cold start and the screen off and on, the shell opens with no lock page, code field or locked account row. It runs
    // in two app processes on a fresh install: steps 1 to 4 in the first, the cold start, the screen off and the clean-up
    // in the next (the suite cannot force-stop its own process). Every step writes its own row (ids 24a to 24f). The suite
    // has no locale switch: the checks use test tags, and texts in a detail are quoted as the phone shows them.

    @Test fun f24_noAppLockNoUnlockPage() = flow("24-no-app-lock-no-unlock", needsAccount = false) {
        val phase = RunState[F24_PHASE]
        if (phase != null && !coldProcess) {
            throw FlowStop(
                "NOT RUN",
                "the cold-start steps of f24 resume in a new app process (phase '$phase'): run f24 alone in its own invocation " +
                    "(scripts/realrun.sh --skip-build --no-install --tests \"f24\"); ${RunState[F24_NOTES].orEmpty()}"
            )
        }
        when (phase) {
            null -> noLockUntilColdStart()
            F24_COLD -> noLockFromColdStart()
            else -> fail("unknown f24 phase '$phase'")
        }
    }

    /** Steps 1 to 4: account without app lock, the app lock page, Home with a wait, Recents. Hands the rest to a new process. */
    private fun noLockUntilColdStart(): Nothing {
        val name = "Phone NoLock " + token()
        val secrets = createThrowawayAccount(name) {
            blocked("run f24 alone on a fresh install (scripts/realrun.sh … --tests f24 without --no-install, after uninstall)")
        }
        // The code is never needed again: the app lock stays off and the account is removed without it.
        secrets.phrase.fill('\u0000')
        secrets.code.fill('\u0000')
        RunState[F24_NAME] = name
        try {
            var shownTimeout: Long? = null
            val settings = stepRow(F24_ROW_SETTINGS) { appLockOffByDefault { shownTimeout = it } }
            val homeWaitMs = homeWaitMillis(shownTimeout)
            val home = stepRow(F24_ROW_HOME) {
                ui.device.pressHome()
                Thread.sleep(homeWaitMs)
                ui.launch()
                assertNoUnlockPage("after Home and ${homeWaitMs / 1000} s", "24-after-home") +
                    "; relaunched through the launcher intent with the process kept"
            }
            val recents = stepRow(F24_ROW_RECENTS) {
                ui.device.pressRecentApps()
                Thread.sleep(RECENTS_HOLD_MILLIS)
                if (!ui.foreground()) ui.launch()
                assertNoUnlockPage("after Recents", "24-after-recents") + "; returned from Recents through the launcher intent"
            }
            RunState[F24_NOTES] = "settings: $settings; home: $home; recents: $recents"
        } catch (error: Throwable) {
            removeAfterFailure(name)
            throw error
        }
        RunState[F24_PHASE] = F24_COLD
        throw FlowStop(
            "NOT RUN",
            "steps 1 to 4 PASS (${RunState[F24_NOTES]}); the cold start, the screen off and the clean-up need a new app process: " +
                "run f24 alone in its own invocation (scripts/realrun.sh --skip-build --no-install --tests \"f24\")"
        )
    }

    /** Steps 5 to 7 in the new process: cold start, screen off and on, removal of the account. */
    private fun noLockFromColdStart(): String {
        val name = RunState[F24_NAME] ?: blocked("the account name of the first phase is lost; run f24 again on a fresh install")
        val earlier = RunState[F24_NOTES].orEmpty()
        try {
            val cold = stepRow(F24_ROW_COLD) {
                ui.launch()
                assertNoUnlockPage("after a force-stop and cold start", "24-cold-start") + "; a new app process opened the shell"
            }
            val screen = screenOffAndOn()
            val removed = stepRow(F24_ROW_REMOVE) { removeUnlockedAccount(name) }
            clearF24State()
            return "$earlier; cold start: $cold; screen off: $screen; clean-up: $removed"
        } catch (error: Throwable) {
            removeAfterFailure(name)
            throw error
        }
    }

    /** Runs [block] as the row [id]: PASS with the detail it returns, or the failure it throws. Returns the detail. */
    private fun stepRow(id: String, block: () -> String): String {
        val detail = try {
            block()
        } catch (stop: FlowStop) {
            control.result(id, stop.status, stop.message.orEmpty())
            throw stop
        } catch (error: Throwable) {
            control.result(id, "FAIL", "${error.javaClass.simpleName}: ${error.message.orEmpty().take(600)}")
            throw error
        }
        control.result(id, "PASS", detail)
        return detail
    }

    /** Step 2: Settings > Privacy > App lock reads off on a new account. [onShown] gets the timeout the page marks, if readable. */
    private fun appLockOffByDefault(onShown: (Long?) -> Unit): String {
        openAppLockPageWithoutUnlock()
        ui.need("app-lock-switch", Ui.LONG, "app lock switch")
        // The page draws the switch before the lock state is read: wait for the read, not the first frame.
        if (!ui.eventually(Ui.LONG, 300) { ui.find("app-lock-switch", 300)?.isEnabled == true }) {
            fail("the app lock page never finished reading the lock state: ${ui.screen()}")
        }
        if (ui.find("app-lock-switch", Ui.SHORT)?.isChecked != false) fail("the app lock switch is on for a new account: ${ui.screen()}")
        val shown = shownTimeoutMillis()
        onShown(shown)
        ui.shot("24-app-lock-page")
        ui.dump("24-app-lock-page")
        leaveToShell()
        return "the app lock switch is off by default on a new account; default timeout " +
            (shown?.let { "read from the page: ${it / 1000} s" } ?: "not readable from the page while the lock is off")
    }

    /** How long to stay in the background: 90 s, or the default timeout plus 30 s when that is longer, at most ten minutes. */
    private fun homeWaitMillis(shownTimeout: Long?): Long {
        val shown = shownTimeout?.takeIf { it > 0 } ?: return HOME_WAIT_MILLIS
        return maxOf(HOME_WAIT_MILLIS, shown + 30_000L).coerceAtMost(HOME_WAIT_CAP_MILLIS)
    }

    /**
     * The timeout the page marks as chosen: the one row whose subtree is larger than the others' (the check mark), or null
     * when no row stands out.
     */
    private fun shownTimeoutMillis(): Long? {
        val sizes = APP_LOCK_TIMEOUTS_MS.associateWith { timeout ->
            ui.find("app-lock-timeout:$timeout", 500)?.let { subtreeSize(it) } ?: return null
        }
        val top = sizes.maxByOrNull { it.value } ?: return null
        return top.key.takeIf { sizes.count { it.value == top.value } == 1 }
    }

    private fun subtreeSize(node: UiObject2): Int = 1 + node.children.sumOf { subtreeSize(it) }

    /** Every tag the unlock and cover screens carry; none may show for an account without an app lock. */
    private fun lockTagsShown(): List<String> =
        F24_LOCK_TAGS.filter { ui.find(it, 100) != null } + (if (lockedAccountRow() != null) listOf("account row") else emptyList())

    /**
     * The conversation list shell is shown, with no lock page, code field or locked account row, at once and again after 3 s.
     * Keeps a screenshot and a view dump of the settled screen. Returns the detail.
     */
    private fun assertNoUnlockPage(step: String, shot: String): String {
        val first = ui.first("shell-tabs", *F24_LOCK_TAGS.toTypedArray(), timeout = Ui.LONG)
        if (first != "shell-tabs") fail("$step: ${first ?: "no screen"} instead of the shell: ${ui.screen()}")
        lockTagsShown().let { if (it.isNotEmpty()) fail("$step: lock screens shown at once: $it: ${ui.screen()}") }
        ui.shot(shot)
        ui.dump(shot)
        Thread.sleep(F24_SETTLE_MILLIS)
        if (ui.find("shell-tabs", Ui.SHORT) == null) fail("$step: the shell left the screen within 3 s: ${ui.screen()}")
        lockTagsShown().let { if (it.isNotEmpty()) fail("$step: lock screens shown after 3 s: $it: ${ui.screen()}") }
        ui.shot("$shot-after-3s")
        ui.dump("$shot-after-3s")
        return "the conversation list was shown at once and after 3 s with no lock page, code field or locked row"
    }

    /** Step 6: screen off and on. NOT RUN (a row, not a failure) when the phone has a screen lock the suite cannot dismiss. */
    private fun screenOffAndOn(): String {
        val keyguard = ui.targetContext.getSystemService(android.app.KeyguardManager::class.java)
        if (keyguard == null || keyguard.isDeviceSecure) {
            val reason = "the phone has a screen lock set (or its state is unknown), so the suite cannot dismiss it after the screen is on"
            control.result(F24_ROW_SCREEN, "NOT RUN", reason)
            return "NOT RUN ($reason)"
        }
        return stepRow(F24_ROW_SCREEN) {
            ui.device.sleep()
            Thread.sleep(F24_SCREEN_OFF_MILLIS)
            ui.device.wakeUp()
            ui.device.executeShellCommand("wm dismiss-keyguard")
            ui.device.waitForIdle()
            if (!ui.foreground()) ui.launch()
            assertNoUnlockPage("after the screen was off for ${F24_SCREEN_OFF_MILLIS / 1000} s", "24-screen-on") +
                "; the screen was switched off and on"
        }
    }

    /** Step 7: removes the account through Settings > Account and security, as the account-removal flow does. */
    private fun removeUnlockedAccount(name: String): String {
        ensureShell()
        openAccountSecurity()
        if (!reach("remove-account")) fail("Account and security has no Remove from this phone row: ${ui.screen()}")
        ui.tap("remove-account")
        if (!reach("confirm-exit")) fail("Remove from this phone asked for no confirmation: ${ui.screen()}")
        ui.tap("remove-understand")
        if (!ui.eventually(Ui.SHORT, 300) { ui.find("confirm-exit", 300)?.isEnabled == true }) {
            fail("confirm-exit did not enable after 'I understand': ${ui.screen()}")
        }
        ui.tap("confirm-exit")
        val after = ui.first("startup-gateway", "startup-welcome", "onboarding-header", timeout = Ui.LONG)
            ?: fail("no start state after the removal: ${ui.screen()}")
        if (ui.eventually(5_000) { ui.hasExactText(name) }) fail("the removed account '$name' is still offered: ${ui.screen()}")
        return "the account was removed from this phone; the app went to '$after' and no longer offers it"
    }

    private fun removeAfterFailure(name: String) {
        runCatching { removeUnlockedAccount(name) }
        clearF24State()
    }

    private fun clearF24State() {
        listOf(F24_PHASE, F24_NAME, F24_NOTES).forEach { RunState[it] = "" }
    }

    // Flow 23: two accounts with the app lock. Creating or switching to a second account, and returning from the
    // background with two accounts, must open the target and never stick on the lock cover's retry (app_lock_unauthorized
    // on account.app_lock.state for the account the event subscription is not attended for). The words and codes of both
    // accounts exist only in this process (secure fields, in memory only): nothing is logged, saved or shown on a
    // screenshot while a secret is on screen. The app offers another account only through Lock account (Settings > Account
    // and security), which leads to the account chooser. While A's app lock is engaged there is no route to the chooser
    // (Lock account raises A's cover; node.list is refused app_lock by design), a known product gap, so the
    // flow runs in two phases on one fresh install: phase 1 with the app lock of both accounts off, phase 2 turns A's lock
    // on and never leaves A. Run it alone on a fresh install (scripts/realrun.sh ... --tests f23 without --no-install, after
    // uninstall).

    // Flow 23 runs in three invocations: two accounts in one process (P1 to R8), then two cold starts
    // (after a force-stop no account is presented, so a closed account never covers and two accounts give the list). The
    // script stops the app before each invocation; the phase, the names and the sealed codes are kept between them.

    @Test fun f23_twoAccountsAppLock() = flow("23-two-accounts-app-lock", needsAccount = false) {
        val phase = RunState[F23_PHASE]
        if (phase != null && !coldProcess) {
            throw FlowStop(
                "NOT RUN",
                "the cold-start steps of f23 resume in a new app process (phase '$phase'): run f23 alone in its own invocation " +
                    "(scripts/realrun.sh --skip-build --no-install --tests \"f23\"); ${RunState[F23_NOTES].orEmpty()}"
            )
        }
        when (phase) {
            null -> twoAccountsInOneProcess()
            F23_COLD_ONE_HELD -> coldStartWithOneHeld()
            F23_COLD_BOTH_HELD -> coldStartWithBothHeld()
            else -> fail("unknown f23 phase '$phase'")
        }
    }

    /** P1 to R8 of flow 23 in one app process; hands the cold-start steps to the next invocation. */
    private fun twoAccountsInOneProcess(): Nothing {
        val token = token()
        val nameA = "Phone Two A $token"
        val nameB = "Phone Two B $token"
        val notes = mutableListOf<String>()
        val a = createThrowawayAccount(nameA) {
            blocked("run f23 alone on a fresh install (scripts/realrun.sh ... --tests f23 without --no-install, after uninstall)")
        }
        var b: Throwaway? = null
        try {
            // Phase 1, app lock off for both accounts. P1: from A, open the chooser and create B: B opens, no cover left.
            leaveToShell()
            openAccountChooser()
            // With an account on the device the welcome page offers the setup choices behind "Add another account".
            ui.tap("add-account")
            ui.tap("CREATE")
            b = createCeremony(nameB)
            assertTwoAccountShell("P1 create B")
            notes += "P1: A created, B created from the chooser and opened (lock off)"
            // P2: switch B to A and A to B; each opens its target cleanly.
            switchTo(nameA, a.code, "P2 B to A")
            switchTo(nameB, b.code, "P2 A to B")
            notes += "P2: B to A and A to B each opened the target, no retry, no leftover cover"
            // P3: three background and return cycles on B, one on A (two accounts in the survey on every return).
            repeat(3) { cycle ->
                relaunch()
                val state = settledState("P3 B cycle ${cycle + 1}")
                if (state != "shell-tabs") fail("P3 B cycle ${cycle + 1}: expected B's shell, saw '$state': ${ui.screen()}")
                assertTwoAccountShell("P3 B cycle ${cycle + 1}")
            }
            switchTo(nameA, a.code, "P3 A")
            relaunch()
            val onA = settledState("P3 A cycle")
            if (onA != "shell-tabs") fail("P3 A cycle: expected A's shell, saw '$onA': ${ui.screen()}")
            assertTwoAccountShell("P3 A cycle")
            notes += "P3: three returns on B and one on A ended on the shell"
            // Phase 2: A is open; turn A's app lock on (Immediately).
            appLockOnForThrowaway()
            notes += "P4: A's app lock on, Immediately"
            // Leave Settings so a return restores A's shell rather than the app-lock page.
            for (step in 0 until 6) {
                if (ui.find("shell-tabs", 1_500) != null) break
                ui.device.pressBack()
            }
            ui.need("shell-tabs", Ui.SHORT, "A's shell before P5")
            // P5: background and return on A raises the cover; A's code opens A.
            relaunch()
            lockForm()
            ui.assertNoErrorElements("P5 the cover")
            // Early recovery under Unlock, before any attempt is used: recovery step 1 is neutral; Back returns to the form.
            ui.tap("app-lock-recover-early", Ui.LONG)
            ui.need("recovery-instruction", Ui.LONG, "P5 early recovery: step 1")
            if (ui.find("recovery-instruction", 500)?.text != ui.str("ui_recover_requirements")) {
                fail("P5 early recovery: step 1 does not say that recovery needs the current account code: ${ui.screen()}")
            }
            ui.assertNoErrorElements("P5 early recovery step 1")
            ui.tap("app-lock-recovery-back")
            lockForm()
            ui.assertNoErrorElements("P5 the cover after the early recovery")
            notes += "P5: the early recovery under Unlock opened a neutral recovery step 1; Back returned to the code form"
            enterCode("app-lock-code", a.code)
            ui.tap("app-lock-unlock")
            appLockOpened()
            assertTwoAccountShell("P5 return on A")
            notes += "P5: return on A raised the cover; A's code opened A"
            // P6: relaunch with A engaged shows the cover; A's code opens A.
            relaunch()
            lockForm()
            ui.assertNoErrorElements("P6 the cover")
            enterCode("app-lock-code", a.code)
            ui.tap("app-lock-unlock")
            appLockOpened()
            assertTwoAccountShell("P6 relaunch on A")
            notes += "P6: relaunch with A engaged showed the cover; A's code opened A"
            // R8 on A: three returns, each raises the cover and A's code opens A's shell.
            repeat(3) { cycle ->
                relaunch()
                lockForm()
                enterCode("app-lock-code", a.code)
                ui.tap("app-lock-unlock")
                appLockOpened()
                assertTwoAccountShell("R8 A cycle ${cycle + 1}")
            }
            notes += "R8: three returns on A each raised the cover and A's code opened A's shell"
            // The flow runs in the instrumentation process and cannot read the app's private trace file.
            notes += "app_lock_unauthorized absence is NOT asserted by the flow (the app trace is not readable here): the runner " +
                "must grep app-trace.txt for app_lock_unauthorized and expect none"
            notes += "NOT exercised: B, or a switch, while A's lock is engaged (no route to the chooser)"
            // The cold-start steps need both codes in the next app processes: sealed on the phone until the flow ends.
            ThrowawayCodes.save(F23_CODE_A, a.code)
            ThrowawayCodes.save(F23_CODE_B, b.code)
            RunState[F23_NAME_A] = nameA
            RunState[F23_NAME_B] = nameB
            RunState[F23_NOTES] = notes.joinToString("; ")
            RunState[F23_PHASE] = F23_COLD_ONE_HELD
        } finally {
            secretScreen = false
            a.phrase.fill('\u0000')
            a.code.fill('\u0000')
            b?.phrase?.fill('\u0000')
            b?.code?.fill('\u0000')
        }
        throw FlowStop(
            "NOT RUN",
            "P1 to R8 PASS (${RunState[F23_NOTES]}); the cold-start steps need a new app process: run f23 alone in its own " +
                "invocation (scripts/realrun.sh --skip-build --no-install --tests \"f23\")"
        )
    }

    /**
     * Cold start 1 (setup for the next one): A's app lock is on, B was signed out. No account is presented after a force-stop,
     * so neither covers: the account list shows both (A's name may read "Account": core leaves it out of an app-locked row).
     * B is opened from its row (its lock page offers "Back to accounts"; its short id is kept to tell the rows apart later)
     * and B's app lock is switched on, so the next cold start has both accounts held.
     */
    private fun coldStartWithOneHeld(): Nothing {
        val nameB = RunState[F23_NAME_B] ?: f23Lost("B's name")
        val codeB = ThrowawayCodes.load(F23_CODE_B) ?: f23Lost("B's code")
        try {
            ui.launch()
            assertAccountList(listOf(nameB), "cold start 1")
            ui.shot("23-cold-one-held-list")
            ui.tapText(nameB, Ui.LONG, "cold start 1: B's row")
            ui.need("unlock-account-name", Ui.LONG, "cold start 1: B's lock page")
            ui.need("back-to-accounts", Ui.SHORT, "cold start 1: Back to accounts on B's lock page")
            // A row's lock page also has the top bar back arrow (announced "Back to accounts").
            ui.need("unlock-header-back", Ui.SHORT, "cold start 1: the top bar back arrow on B's lock page")
            ui.assertNoErrorElements("cold start 1: B's lock page")
            RunState[F23_SHORT_B] = ui.need("unlock-account-name-short-id", Ui.SHORT, "cold start 1: B's short id").text
            ui.shot("23-cold-one-held-row-lock-page")
            ui.dump("23-cold-one-held-row-lock-page")
            enterCode("unlock-code", codeB)
            ui.tap("unlock-account")
            assertTwoAccountShell("cold start 1: B opened")
            appLockOnForThrowaway()
        } catch (error: Throwable) {
            f23Erase()
            throw error
        } finally {
            codeB.fill('\u0000')
        }
        RunState[F23_NOTES] = RunState[F23_NOTES].orEmpty() + "; cold start 1: the list showed A (app lock on) and B with no " +
            "cover; B opened from its row; B's app lock on"
        RunState[F23_PHASE] = F23_COLD_BOTH_HELD
        throw FlowStop(
            "NOT RUN",
            "cold start 1 PASS (${RunState[F23_NOTES]}); the cold start with both accounts held needs a new app process: run " +
                "f23 alone in its own invocation (scripts/realrun.sh --skip-build --no-install --tests \"f23\")"
        )
    }

    /**
     * Cold start 2: both accounts held by their app locks. The window shows the account list (never a retry-only cover);
     * each row opens that account's own lock page with "Back to accounts", and A's code opens A. The rows are told apart
     * by the short id line (both names may read "Account").
     */
    private fun coldStartWithBothHeld(): String {
        val shortB = RunState[F23_SHORT_B] ?: f23Lost("B's short id")
        val codeA = ThrowawayCodes.load(F23_CODE_A) ?: f23Lost("A's code")
        try {
            ui.launch()
            assertAccountList(emptyList(), "cold start 2")
            ui.shot("23-cold-both-held-list")
            var opened = false
            for (index in 0 until 2) {
                // The rows by their tags (each is its account id), tapped through the suite's settled press.
                val rows = accountRows().mapNotNull { runCatching { it.resourceName }.getOrNull() }.sorted()
                if (rows.size < 2) fail("cold start 2: the list shows ${rows.size} account rows, not two: ${ui.screen()}")
                ui.tap(rows[index], Ui.LONG)
                ui.need("unlock-account-name", Ui.LONG, "cold start 2: row ${index + 1}'s lock page")
                val short = ui.need("unlock-account-name-short-id", Ui.SHORT, "cold start 2: short id").text
                ui.assertNoErrorElements("cold start 2: row ${index + 1}'s lock page")
                ui.shot("23-cold-both-held-row-${index + 1}-lock-page")
                if (short == shortB) {
                    ui.tap("back-to-accounts")
                    assertAccountList(emptyList(), "cold start 2, back from B's lock page")
                    continue
                }
                enterCode("unlock-code", codeA)
                ui.tap("unlock-account")
                val reached = ui.eventually(Ui.LONG) { ui.find("shell-tabs", 500) != null || ui.find("app-lock-code", 500) != null }
                if (!reached) fail("cold start 2: neither the shell nor the code form showed after A's code: ${ui.screen()}")
                if (ui.find("app-lock-code", 500) != null) {
                    enterCode("app-lock-code", codeA)
                    ui.tap("app-lock-unlock")
                    appLockOpened()
                }
                assertTwoAccountShell("cold start 2: A opened")
                opened = true
                break
            }
            if (!opened) fail("cold start 2: no row of the list was A: ${ui.screen()}")
        } finally {
            codeA.fill('\u0000')
            f23Erase()
        }
        return RunState[F23_NOTES].orEmpty() + "; cold start 2 with both accounts held: the account list showed two locked " +
            "rows (no cover, no retry); B's row opened B's lock page and Back to accounts returned to the list; A's code opened A"
    }

    /** The rows of the account list: each is tagged with its account id. */
    private fun accountRows(): List<UiObject2> =
        ui.device.findObjects(By.pkg(ui.packageName).res(java.util.regex.Pattern.compile("account-.+")))

    /** The account list: two account rows (with [names] among them), no cover and no retry. */
    private fun assertAccountList(names: List<String>, step: String) {
        val listed = ui.eventually(Ui.LONG) {
            ui.find("accounts-section", 500) != null && names.all { ui.hasText(it) } &&
                accountRows().size >= 2
        }
        if (!listed) fail("$step: the account list with two rows did not show: ${ui.screen()}")
        if (ui.find("app-lock-retry", 300) != null || ui.find("app-lock-code", 300) != null) {
            fail("$step: a cover is up over the account list: ${ui.screen()}")
        }
        ui.assertNoErrorElements("$step: the account list")
    }

    private fun f23Lost(what: String): Nothing {
        f23Erase()
        blocked("f23 lost $what between its invocations; run f23 again from a fresh install")
    }

    /** Ends the flow's state between invocations: the phase, the names, the notes and the sealed codes. */
    private fun f23Erase() {
        listOf(F23_PHASE, F23_NAME_A, F23_NAME_B, F23_SHORT_B, F23_NOTES).forEach { RunState[it] = "" }
        ThrowawayCodes.erase(F23_CODE_A)
        ThrowawayCodes.erase(F23_CODE_B)
    }

    /** Back to the open account's shell from a settings page. */
    private fun leaveToShell() {
        repeat(6) {
            if (ui.find("shell-tabs", 1_500) != null) return
            ui.device.pressBack()
        }
        ui.need("shell-tabs", Ui.SHORT, "shell")
    }

    /**
     * Settings > Account and security > Privacy > App lock > Lock now (`account.app_lock.lock`). The row is enabled only while
     * the app lock is on, so the flow switches the app lock on first when it is off (turning it on needs no code). The
     * app-lock cover comes up over the open screen: the helper returns once its code form shows. Unlock it with [unlock],
     * then hand the result to [restoreAppLockOff]: the app lock is off by default, and every later flow expects it off.
     * Returns whether this helper switched the app lock on.
     */
    private fun lockNowFromSettings(): Boolean {
        openAccountSecurity()
        ui.tap("privacy")
        ui.tap("app-lock")
        val lockSwitch = ui.need("app-lock-switch", Ui.LONG, "app lock switch")
        // The page draws the switch before account.app_lock.state answers: give the read a moment before judging it off.
        val wasOn = ui.eventually(3_000, 300) { ui.find("app-lock-switch", 300)?.isChecked == true } || lockSwitch.isChecked
        if (!wasOn) {
            ui.tap("app-lock-switch", Ui.LONG)
            if (!ui.eventually(Ui.LONG, 300) { ui.find("app-lock-switch", 300)?.isChecked == true }) {
                fail("the app lock did not switch on for Lock now: ${ui.screen()}")
            }
        }
        ui.tap("lock-account", Ui.SHORT)
        lockForm()
        return !wasOn
    }

    /**
     * After Lock now and the unlock: turns the app lock off again with the run's code when [switchedOn] (Lock now switched it
     * on), so the flows after this one start from the default (off). Returns the note for the flow detail.
     */
    private fun restoreAppLockOff(switchedOn: Boolean): String {
        if (!switchedOn) return ""
        val asked = turnAppLockOffWithRunCode(requireOn = true)
        return "; the app lock Lock now switched on was turned off again (the code was ${if (asked) "asked" else "not asked"})"
    }

    /** Settings > Account and security > Sign out leaves the open account and shows the account chooser. */
    private fun openAccountChooser() {
        openAccountSecurity()
        ui.tap("sign-out", Ui.SHORT)
        ui.need("confirm-exit", Ui.LONG, "sign-out confirmation")
        ui.assertNoErrorElements("the sign-out confirmation")
        ui.tap("confirm-exit")
        ui.need("onboarding-header", Ui.LONG, "account chooser")
        ui.assertNoErrorElements("the account chooser after the sign-out")
    }

    /** Opens [name] from the chooser with its account code, and lowers the app-lock cover with the same code if it asks. */
    private fun openFromChooser(name: String, code: CharArray, step: String) {
        ui.tapText(name, Ui.LONG, "$step: chooser row")
        ui.need("unlock-account-name", Ui.LONG, "$step: unlock page")
        enterCode("unlock-code", code)
        ui.tap("unlock-account")
        val reached = ui.eventually(Ui.LONG) {
            ui.find("shell-tabs", 500) != null || ui.find("app-lock-code", 500) != null
        }
        if (!reached) fail("$step: neither the shell nor the code form showed: ${ui.screen()}")
        if (ui.find("app-lock-code", 500) != null) {
            enterCode("app-lock-code", code)
            ui.tap("app-lock-unlock")
            appLockOpened()
        }
    }

    /** Leaves the open account through the chooser and opens [name]. */
    private fun switchTo(name: String, code: CharArray, step: String) {
        leaveToShell()
        openAccountChooser()
        openFromChooser(name, code, step)
        assertTwoAccountShell(step)
    }

    private fun enterCode(tag: String, code: CharArray) {
        ui.keys(tag, code)
    }

    /** The shell is up and no cover is stuck on retry or the code form. */
    private fun assertTwoAccountShell(step: String) {
        val ok = ui.eventually(Ui.LONG) {
            ui.find("shell-tabs", 500) != null && ui.find("app-lock-retry", 300) == null && ui.find("app-lock-code", 300) == null
        }
        if (!ok) fail("$step: the shell did not open cleanly (a cover or retry is up): ${ui.screen()}")
    }

    /**
     * After a return or relaunch the app settles on the code form, the shell or the account chooser. A cover that stays on
     * retry is the defect; the retry action is not tapped. Returns the tag it settled on.
     */
    private fun settledState(step: String): String {
        val good = arrayOf("app-lock-code", "shell-tabs", "onboarding-header")
        var seen: String? = null
        ui.eventually(Ui.LONG) {
            seen = ui.first(*good, timeout = 500)
            seen != null
        }
        return seen ?: fail("$step: no code form, shell or chooser (stuck cover?): ${ui.screen()}")
    }

    private class Throwaway(val phrase: CharArray, val code: CharArray)

    private enum class RecoveryOutcome { UNLOCKED, RETRY_LATER, WRONG_CODE }

    /**
     * Creates the run's only account on a fresh install through the onboarding path of flow 01 (node confirm, create) and
     * keeps its recovery phrase (24 words joined by spaces) and its code in memory. The code is not saved as the run's
     * code. [existing] is called when the app already holds an account.
     */
    private fun createThrowawayAccount(name: String, existing: () -> Nothing): Throwaway {
        onboardToDisplayName(existing)
        return createCeremony(name)
    }

    /** The create ceremony from the display-name form to the shell: words, word check and code stay in memory only. */
    private fun createCeremony(name: String): Throwaway {
        ui.type("display-name", name)
        ui.tap("begin-create")
        ui.need("phrase-saved", Ui.LONG, "recovery phrase")
        ui.need("phrase-word-23")
        // No screenshot from here until the account exists: the words and later the code are on screen.
        secretScreen = true
        val words = ArrayList<CharArray>()
        var phrase: CharArray? = null
        var code: CharArray? = null
        try {
            for (index in 0 until PHRASE_WORDS) {
                if (!RealRunProbe.borrow(index) { words += it.copyOf() }) fail("recovery word ${index + 1} was not drawn (realrun probe)")
            }
            phrase = joinWords(words)
            ui.tap("phrase-saved")
            ui.need("challenge-0", Ui.LONG, "word challenge")
            answerWordCheck()
            code = RunCode.next(CharArray(CODE_DIGITS) { '0' })
            enterCodeAndCreate(code)
            ui.need("continue-created", Ui.LONG, "account created")
            secretScreen = false
            RealRunProbe.erase()
            ui.tap("continue-created")
            leavePermissionFlow()
            ui.need("shell-tabs", Ui.LONG, "shell after creation")
            return Throwaway(phrase, code)
        } catch (error: Throwable) {
            phrase?.fill('\u0000')
            code?.fill('\u0000')
            throw error
        } finally {
            words.forEach { it.fill('\u0000') }
            RealRunProbe.erase()
        }
    }

    private fun joinWords(words: List<CharArray>): CharArray {
        val out = CharArray(words.sumOf { it.size } + words.size - 1)
        var at = 0
        words.forEachIndexed { index, word ->
            if (index > 0) out[at++] = ' '
            word.copyInto(out, at)
            at += word.size
        }
        return out
    }

    /** Settings > Privacy > App lock of the active throwaway account, with no unlock helper (the run's code is another account's). */
    private fun openAppLockPageWithoutUnlock() {
        repeat(6) {
            if (ui.find("shell-tabs", 1_500) != null) return@repeat
            ui.device.pressBack()
        }
        openAccountSecurity()
        ui.tap("privacy")
        ui.tap("app-lock")
    }

    private fun appLockOnForThrowaway() {
        openAppLockPageWithoutUnlock()
        ui.tap("app-lock-switch", Ui.LONG)
        ui.tap("app-lock-timeout:0", Ui.LONG)
        if (ui.find("app-lock-switch", Ui.SHORT)?.isChecked != true) fail("the app lock is not on: ${ui.screen()}")
    }

    private fun relaunch() {
        ui.device.pressHome()
        Thread.sleep(BACKGROUND_WAIT)
        ui.launch()
    }

    /** The wrong-code line, plain or with the attempts left core reports (one to ten). */
    private fun wrongCodeTexts(): Set<String> {
        val res = ui.targetContext.resources
        val id = res.getIdentifier("app_lock_code_wrong_attempts", "plurals", ui.packageName)
        if (id == 0) throw FlowStop("FAIL", "the app has no plurals resource app_lock_code_wrong_attempts")
        return setOf(ui.str("app_lock_code_wrong")) + (1..EXHAUST_ATTEMPTS).map { res.getQuantityString(id, it, it.toString()) }
    }

    /** The countdown the cover shows, in seconds, or null when none is shown. */
    private fun shownWaitSecs(): Long? {
        val text = ui.find("app-lock-wait", 1_000)?.text ?: return null
        val match = Regex("(\\d{2}):(\\d{2})").find(text) ?: return null
        return match.groupValues[1].toLong() * 60 + match.groupValues[2].toLong()
    }

    /** True once the code form takes input again: no countdown and the unlock button enabled. */
    private fun codeFormReady(): Boolean = ui.find("app-lock-wait", 300) == null && ui.find("app-lock-unlock", 300)?.isEnabled == true

    /** The cover answered a submitted code: a notice, a countdown, the exhausted page, a request in flight, or no cover. */
    private fun coverAnswered(): Boolean = ui.find("app-lock-notice", 100) != null || ui.find("app-lock-wait", 100) != null ||
        ui.find("app-lock-exhausted", 100) != null || ui.find("app-lock-unlock", 100)?.isEnabled == false ||
        ui.find("app-lock-code", 100) == null

    /**
     * Taps Unlock for the code typed into the cover and returns once the cover answered. Typing clears the form's notice,
     * so before the tap the form shows no answer. A tap the phone did not deliver to the button leaves the form exactly as it
     * was (no notice, no countdown, Unlock enabled, the code still typed): on the cover branch at core 089f an injected tap
     * at Unlock's centre right after a wait ended reached no click (no `app_lock.unlock:` trace line; f22 "no countdown after
     * failure 7"). Only that state is tapped again, so a code is never sent twice: a delivered tap always ends in an answer.
     */
    private fun submitCoverCode() {
        // A notice still shown after typing would hide a lost tap; then the form is tapped once and the answer awaited.
        val clean = ui.eventually(3_000, 200) { ui.find("app-lock-notice", 100) == null }
        repeat(UNLOCK_TAPS) { round ->
            ui.tap("app-lock-unlock")
            if (ui.eventually(UNLOCK_ANSWER_MILLIS, 200) { coverAnswered() } || !clean) {
                if (round > 0) control.log("cover Unlock: answered after ${round + 1} taps (an earlier tap reached no click)")
                Thread.sleep(1_500)
                return
            }
            control.log("cover Unlock: tap ${round + 1} reached no answer within ${UNLOCK_ANSWER_MILLIS / 1000} s; the form is unchanged")
        }
        fail("the cover gave no answer after $UNLOCK_TAPS taps on Unlock: ${ui.screen()}")
    }

    /**
     * Types wrong codes until core answers with the exhausted page; returns when the 10th was refused. After the 5th to the
     * 9th the countdown (30, 60, 120, 240, 480 s) must show with the unlock button disabled, and the wait must last as long
     * as core said. Nothing is sent while a wait runs. With [detailed] there are screenshots and a relaunch inside the first wait.
     */
    private fun exhaustWithWrongCodes(code: CharArray, detailed: Boolean, notes: MutableList<String>): Long {
        val waits = mutableListOf<String>()
        // The error and countdown texts as the cover shows them (no secret in them); the lock screen blocks screenshots, so
        // each step also keeps a view dump.
        val shownTexts = mutableListOf<String>()
        var failedAt = 0L
        for (attempt in 1..EXHAUST_ATTEMPTS) {
            if (!ui.eventually(
                    Ui.LONG,
                    500
                ) { codeFormReady() }
            ) {
                fail("the code form did not take input for attempt $attempt: ${ui.screen()}")
            }
            val wrong = RunCode.next(code)
            try {
                ui.keys("app-lock-code", wrong)
            } finally {
                wrong.fill('\u0000')
            }
            submitCoverCode()
            failedAt = System.currentTimeMillis()
            when {
                attempt < WAIT_FROM_ATTEMPT -> {
                    val refused = ui.eventually(Ui.LONG, 300) {
                        ui.find("app-lock-notice", 300)?.text in wrongCodeTexts() &&
                            ui.find("app-lock-unlock", 300)?.isEnabled == true
                    }
                    if (!refused) fail("attempt $attempt was not refused with the wrong-code text and an enabled form: ${ui.screen()}")
                    shownTexts += "attempt $attempt error: \"${ui.find("app-lock-notice", 500)?.text.orEmpty()}\""
                    ui.shot("22-attempt-$attempt")
                    ui.dump("22-attempt-$attempt")
                }
                attempt < EXHAUST_ATTEMPTS -> {
                    val expected = EXHAUST_WAITS_SECS[attempt - WAIT_FROM_ATTEMPT]
                    if (!ui.eventually(
                            Ui.LONG,
                            300
                        ) { shownWaitSecs() != null }
                    ) {
                        fail("no countdown after failure $attempt: ${ui.screen()}")
                    }
                    val shown = shownWaitSecs() ?: fail("the countdown vanished after failure $attempt")
                    shownTexts += "attempt $attempt error: \"${ui.find("app-lock-notice", 500)?.text.orEmpty()}\", " +
                        "countdown: \"${ui.find("app-lock-wait", 500)?.text.orEmpty()}\""
                    ui.shot("22-attempt-$attempt")
                    ui.dump("22-attempt-$attempt")
                    if (shown > expected || shown < expected - WAIT_READ_SLACK_SECS) {
                        fail("after failure $attempt the countdown shows $shown s, expected $expected s")
                    }
                    if (ui.find("app-lock-unlock", 1_000)?.isEnabled != false) {
                        fail(
                            "the unlock button is enabled during the wait: ${ui.screen()}"
                        )
                    }
                    val fieldEnabled = ui.find("app-lock-code", 1_000)?.isEnabled
                    if (detailed && (attempt == WAIT_FROM_ATTEMPT || attempt == EXHAUST_ATTEMPTS - 1)) ui.shot("22-wait-$attempt")
                    if (detailed && attempt == WAIT_FROM_ATTEMPT) {
                        // The wait survives a relaunch: the cover reads core's state again.
                        relaunch()
                        lockForm()
                        val again = shownWaitSecs() ?: fail("no countdown after the relaunch inside the first wait: ${ui.screen()}")
                        if (again > expected || ui.find("app-lock-unlock", 1_000)?.isEnabled != false) {
                            fail("after the relaunch the wait is not kept (shows $again s): ${ui.screen()}")
                        }
                        ui.shot("22-wait-relaunched")
                    }
                    if (!ui.eventually((expected + WAIT_END_SLACK_SECS) * 1_000, 1_000) { codeFormReady() }) {
                        fail("the wait of $expected s after failure $attempt did not end: ${ui.screen()}")
                    }
                    val lasted = (System.currentTimeMillis() - failedAt) / 1_000
                    if (lasted < expected - WAIT_EARLY_SLACK_SECS) {
                        fail(
                            "the wait after failure $attempt ended after $lasted s, expected $expected s"
                        )
                    }
                    waits += "$attempt: ${expected}s (shown $shown, lasted $lasted, field enabled during wait: $fieldEnabled)"
                }
                else -> if (!ui.eventually(Ui.LONG, 300) { ui.find("app-lock-exhausted", 300) != null }) {
                    fail("the 10th wrong code did not lead to the exhausted page: ${ui.screen()}")
                }
            }
        }
        notes += "10 wrong codes: refused with the wrong-code text up to the 4th; waits after failures 5 to 9 ${waits.joinToString(", ")}"
        if (shownTexts.isNotEmpty()) {
            notes += "texts on screen: ${shownTexts.joinToString("; ")}"
            control.log("f22 texts on screen: ${shownTexts.joinToString("; ")}")
        }
        return failedAt
    }

    /**
     * The exhausted page: its marker, restore and remove offered, no code field, the locked account's own name on top. With
     * [notice] (the recovery's wrong code) that line is the page's one error element, directly above Recover; otherwise
     * the page shows no error element.
     */
    private fun assertExhaustedPage(name: String, notice: String? = null) {
        ui.need("app-lock-exhausted", Ui.LONG, "exhausted page")
        val restore = ui.need("app-lock-restore")
        ui.need("app-lock-remove")
        if (notice == null) {
            ui.assertNoErrorElements("the exhausted page")
        } else {
            ui.assertOnlyError("the exhausted page after the recovery's wrong code", "app-lock-notice", notice)
            val line = ui.need("app-lock-notice").visibleBounds
            if (line.bottom > restore.visibleBounds.top) fail("the recovery's wrong-code line is not above Recover: ${ui.screen()}")
        }
        if (ui.find("app-lock-code", 1_000) != null) fail("the exhausted page still has the code field: ${ui.screen()}")
        if (ui.find("app-lock-unlock", 500) != null) fail("the exhausted page still has the unlock button: ${ui.screen()}")
        if (ui.find("app-lock-name", 500)?.text != name) fail("the exhausted page does not name the account: ${ui.screen()}")
        assertCoverShortId("the exhausted page")
    }

    /** The cover shows the bound account's short id line under the name, at most eight characters, never the full id. */
    private fun assertCoverShortId(where: String) {
        val line = ui.find("app-lock-name-short-id", 1_000)?.text ?: fail("$where shows no short id line: ${ui.screen()}")
        // The formatter's definition (shortAccountId): the first eight characters after the type prefix of the id, grouped
        // `xxxx xxxx`. The id alphabet includes '-' and '_' (base64url), so they are valid characters of the line.
        if (!SHORT_ID_LINE.matches(line)) fail("$where shows '$line' as the short id line, not the picker-row format")
    }

    /** Recovery from the exhausted page with [phrase] and [code]; the screens with the secret fields are never captured. */
    private fun recoverOnExhaustedPage(phrase: CharArray, code: CharArray): RecoveryOutcome {
        ui.tap("app-lock-restore", Ui.LONG)
        ui.need("recovery-phrase-entry", Ui.LONG, "recovery form")
        // A neutral instruction and the account's name; the fingerprint only inside the collapsed Details.
        ui.need("recovery-instruction")
        ui.need("app-lock-recovery-name-short-id")
        if (ui.find("recovery-anchor", 500) != null) fail("the recovery page shows the fingerprint outside Details: ${ui.screen()}")
        if (ui.find("recovery-instruction", 500)?.text != ui.str("ui_recover_requirements")) {
            fail("recovery step 1 does not say that recovery needs the phrase and the current account code: ${ui.screen()}")
        }
        ui.assertNoErrorElements("recovery step 1")
        secretScreen = true
        try {
            ui.keys("recovery-phrase-entry", phrase)
            ui.keys("recovery-code", code)
            ui.tap("confirm-recovery", Ui.LONG)
            if (!ui.eventually(Ui.LONG, 300) { ui.find("recovery-phrase-entry", 200) == null }) {
                fail("the recovery stayed on its form: notice '${ui.find("app-lock-notice", 500)?.text.orEmpty()}'")
            }
        } finally {
            secretScreen = false
        }
        var outcome: RecoveryOutcome? = null
        val decided = ui.eventually(Ui.LONG, 500) {
            outcome = when {
                ui.find("app-lock-recovery", 200) != null -> null
                ui.find("app-lock-wait", 200) != null -> RecoveryOutcome.RETRY_LATER
                ui.find("app-lock-exhausted", 200) != null -> RecoveryOutcome.WRONG_CODE
                ui.find("app-lock-code", 200) == null && ui.find("app-lock-retry", 200) == null -> RecoveryOutcome.UNLOCKED
                else -> null
            }
            outcome != null
        }
        if (!decided) fail("the recovery reached no result: ${ui.screen()}")
        if (outcome == RecoveryOutcome.UNLOCKED) {
            Thread.sleep(1_000)
            if (ui.find("app-lock-code", 500) != null || ui.find("app-lock-exhausted", 500) != null) {
                fail(
                    "the cover came back: ${ui.screen()}"
                )
            }
        }
        return outcome ?: fail("the recovery reached no result")
    }

    /** After a recovery that was answered with the wait still running: the phrase-accepted line, then the wait until the field returns. */
    private fun waitOutPhraseAcceptedWait() {
        val accepted = ui.str("app_lock_phrase_accepted", "\u0000").substringBefore('\u0000')
        if (ui.find("app-lock-wait", Ui.SHORT)?.text?.contains(accepted) != true) {
            fail(
                "the wait does not read 'phrase accepted': ${ui.screen()}"
            )
        }
        if (ui.find("app-lock-unlock", 1_000)?.isEnabled != false) fail("the unlock button is enabled during the wait: ${ui.screen()}")
        ui.shot("22-phrase-accepted-wait")
        if (!ui.eventually((EXHAUST_WAITS_SECS.last() + WAIT_END_SLACK_SECS) * 1_000, 1_000) { codeFormReady() }) {
            fail("the wait after the accepted phrase did not end: ${ui.screen()}")
        }
    }

    /** Sleeps (with a look at the screen every 30 s, which keeps the phone awake) until [secs] after [since]. */
    private fun waitUntilAfter(since: Long, secs: Long) {
        val end = since + secs * 1_000
        while (System.currentTimeMillis() < end) {
            Thread.sleep(minOf(30_000L, maxOf(end - System.currentTimeMillis(), 0L)))
            ui.find("app-lock-exhausted", 500)
        }
    }

    /** The remove dialog from the exhausted page: names the account with its short id, confirm disabled until "I understand", cancel keeps, confirm removes. */
    private fun removeFromExhaustedPage(name: String): String {
        ui.tap("app-lock-remove", Ui.LONG)
        ui.need("remove-dialog", Ui.LONG, "remove dialog")
        ui.assertNoErrorElements("the remove dialog")
        val held = if (args.coverChecks) "; ${coverCheckRemoveDialog()}" else ""
        // The short id identifies the account after the removal even where a row reads "Account" (no known name).
        val short = ui.find("remove-dialog-name-short-id", 500)?.text.orEmpty()
        if (ui.find("remove-dialog-name", 500)?.text != name || short.isBlank()) {
            fail("the remove dialog does not name the account with its short id: ${ui.screen()}")
        }
        if (ui.find("remove-confirm", Ui.SHORT)?.isEnabled != false) fail("remove-confirm is enabled before 'I understand' is ticked")
        // The dialog opens with focus on Cancel (touch mode on the phone).
        if (!ui.eventually(Ui.SHORT, 300) { ui.find("remove-cancel", 300)?.isFocused == true }) {
            fail("the remove dialog did not open with focus on Cancel: ${ui.screen()}")
        }
        ui.shot("22-remove-dialog")
        ui.tap("remove-cancel")
        if (!ui.eventually(Ui.SHORT, 300) { ui.find("remove-dialog", 300) == null }) fail("Cancel did not close the remove dialog")
        assertExhaustedPage(name)
        ui.shot("22-remove-cancelled")
        ui.tap("app-lock-remove", Ui.LONG)
        ui.need("remove-dialog", Ui.LONG, "remove dialog again")
        if (ui.find("remove-confirm", Ui.SHORT)?.isEnabled != false) fail("remove-confirm is enabled when the dialog is opened again")
        ui.tap("remove-understand")
        if (!ui.eventually(Ui.SHORT, 300) { ui.find("remove-confirm", 300)?.isEnabled == true }) {
            fail("remove-confirm did not enable after 'I understand': ${ui.screen()}")
        }
        ui.tap("remove-confirm")
        val removedText = ui.str("ui_account_removed", name)
        val toast = toastShown(removedText)
        val after = ui.first(
            "onboarding-header", "startup-gateway", "startup-welcome", "startup-unlock-header", "unlock-account-name", "shell-locked",
            timeout = Ui.LONG
        ) ?: fail("no start state after the removal: ${ui.screen()}")
        ui.assertNoErrorElements("the start state after the removal ('$after')")
        if (ui.find("app-lock-code", 1_000) != null || ui.find("app-lock-exhausted", 500) != null) {
            fail(
                "the cover is still up after the removal"
            )
        }
        if (ui.eventually(5_000) { ui.hasExactText(name) || ui.hasExactText(short) }) {
            fail("the removed throwaway account ($short) is still offered: ${ui.screen()}")
        }
        ui.shot("22-removed")
        if (!toast) fail("the removed notice '$removedText' was not shown (the app went to '$after')")
        return "remove dialog named the account with its short id and opened with focus on Cancel, confirm needed 'I understand', " +
            "Cancel kept the account, " +
            "confirm removed it: the removal notice named the account, the app went to '$after' and no longer offers the account$held"
    }

    // Cover checks (scripts/realrun.sh --cover-checks): the device checks of the app-lock cover gating that only the flow can
    // drive, because only the flow knows the account code. Each check saves a screenshot and the window state (the app's
    // accessibility windows and its `dumpsys window windows` blocks) and asserts on window state, never on a synthetic tap
    // into a window that should be gone. f20 hosts the chat checks (they need the conversation with the peer alice), f11 the
    // backup export, f22 the cover's own remove dialog. Without the flag none of this runs.

    /** Engages the lock by the background route (timeout Immediately): HOME, wait, relaunch, the code form, a few sweeps. */
    private fun engageByBackground() {
        ui.device.pressHome()
        Thread.sleep(BACKGROUND_WAIT)
        ui.launch()
        lockForm()
        Thread.sleep(COVER_SETTLE_MILLIS)
    }

    /** Only the cover is on screen: no window of the app besides the one holding the cover is visible or has a shown surface. */
    private fun assertOnlyCover(step: String) {
        val own = ui.ownWindows()
        if (own.none { it.cover }) fail("$step: the cover is not on screen: $own")
        if (own.any { !it.cover }) fail("$step: a window of the app besides the cover is on screen: $own")
        val side = ui.shownSideWindows()
        if (side.isNotEmpty()) fail("$step: dumpsys reports shown windows besides the activity: $side")
    }

    /** Filters for the activity starts a picker result check holds (with and without a MIME type, which a filter must name). */
    private fun heldStartFilters(vararg actions: String): List<IntentFilter> = actions.flatMap { action ->
        listOf(IntentFilter(action), IntentFilter(action).apply { addDataType("*/*") })
    }

    private fun openAttachMenu() {
        (ui.desc(ui.str("ui_attach"), Ui.SHORT) ?: fail("no attach control in the composer")).press()
        ui.need("attach-menu")
    }

    /** f20 with --cover-checks, in the open chat with the lock on (Immediately): emoji popup, camera, photo picker, share task. */
    private fun coverChecksInChat(conversation: String, marker: String): List<String> {
        val notes = mutableListOf<String>()
        openConversation(conversation)
        notes += coverCheckEmojiPopup(marker)
        openConversation(conversation)
        notes += coverCheckCamera()
        openConversation(conversation)
        notes += coverCheckPhotoPicker()
        notes += coverCheckShareTask()
        notes += "card link browser: NOT DRIVEN (needs a conversation with an agent card that carries a link; the link " +
            "intent's own task is checked by the AppLockLibraryWindowsTest unit test only)"
        notes += "Lock now with the emoji popup open: NOT DRIVEN (Lock now sits on the App lock page; the popup belongs to " +
            "the chat and takes focus, so both cannot be on screen at once; the background route is driven)"
        ensureShell()
        openConversation(conversation)
        return notes
    }

    /**
     * The emoji picker's skin-tone popup (a platform PopupWindow of androidx.emoji2) opened before the lock engages: after the
     * background lock only the cover is on screen, and after the unlock the popup does not come back. Needs a message to
     * react to: the marker the f20 steps sent to alice.
     */
    private fun coverCheckEmojiPopup(marker: String): String {
        openActions(marker)
        ui.tap("message-reactions-more")
        ui.need("emoji-picker", Ui.LONG, "emoji picker")
        val before = ui.ownWindows().size
        var opened = false
        for (scroll in 0 until EMOJI_SCROLLS) {
            val candidates = ui.device.findObject(By.res("emoji-picker"))?.findObjects(By.longClickable(true)).orEmpty()
            for (candidate in candidates.take(EMOJI_TRIES_PER_PAGE)) {
                runCatching { ui.longPress(candidate) }
                if (ui.eventually(2_000, 200) { ui.ownWindows().size > before }) {
                    opened = true
                    break
                }
            }
            if (opened) break
            ui.device.findObject(By.res("emoji-picker"))?.findObject(By.scrollable(true))
                ?.let { runCatching { it.scroll(Direction.DOWN, 0.7f) } }
        }
        if (!opened) {
            ui.windowEvidence("cc-emoji-no-popup")
            ui.device.pressBack()
            return "emoji skin-tone popup: NOT DRIVEN (no long-clickable emoji in the picker opened a popup window)"
        }
        val open = ui.windowEvidence("cc-emoji-popup-open")
        engageByBackground()
        val covered = ui.windowEvidence("cc-emoji-popup-covered")
        assertOnlyCover("emoji popup, background lock")
        enterAppLockCode()
        Thread.sleep(COVER_SETTLE_MILLIS)
        val unlocked = ui.windowEvidence("cc-emoji-popup-unlocked")
        if (ui.ownWindows().size > 1 || ui.shownSideWindows().isNotEmpty()) fail("the skin-tone popup came back after the unlock")
        if (ui.find("emoji-picker", 1_000) != null) ui.device.pressBack()
        return "emoji skin-tone popup: open before the background lock ($open); under the cover only the cover ($covered); " +
            "not back after the unlock ($unlocked)"
    }

    /**
     * A camera result that returns into the locked account: the camera start is held (no camera opens), the lock engages,
     * the result is handed back under the cover, and the refused capture file is deleted. Nothing opens after the unlock.
     */
    private fun coverCheckCamera(): String {
        if (!ui.targetContext.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            return "camera result: NOT DRIVEN (the phone reports no camera)"
        }
        // The app asks for the camera through its permission explainer first; the realrun app is granted it here.
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(ui.packageName, Manifest.permission.CAMERA)
        val folder = File(ui.targetContext.cacheDir, "media-capture")
        val held = ui.holdStarts(heldStartFilters(MediaStore.ACTION_IMAGE_CAPTURE))
        try {
            openAttachMenu()
            ui.tapText(ui.str("chat_attach_camera"))
            if (!ui.eventually(10_000, 300) { held.sumOf { it.hits } > 0 }) fail("the app did not request the camera")
            val capture = folder.listFiles()?.singleOrNull() ?: fail("no capture file was prepared for the camera")
            engageByBackground()
            if (!ui.deliverHeldResult(Activity.RESULT_OK, null)) fail("the held camera result could not be handed back")
            val deleted = ui.eventually(10_000, 300) { !capture.exists() }
            val evidence = ui.windowEvidence("cc-camera-refused")
            if (!deleted) fail("a camera result that returned into the locked account kept its capture file")
            assertOnlyCover("camera result while locked")
            enterAppLockCode()
            if (ui.find("preview-send", 3_000) != null) fail("the refused capture opened the send preview after the unlock")
            return "camera result under the cover: refused, capture file deleted, no preview after the unlock ($evidence)"
        } finally {
            held.forEach(ui::removeMonitor)
        }
    }

    /** A photo-picker result that returns into the locked account is refused: no send preview, also not after the unlock. */
    private fun coverCheckPhotoPicker(): String {
        val image = File(ui.targetContext.cacheDir, "media-capture").apply { mkdirs() }.resolve("rr-cover.png")
        image.writeBytes(testPng())
        val uri = Uri.parse("content://${ui.packageName}.chatmedia/capture/rr-cover.png")
        val held = ui.holdStarts(
            heldStartFilters(MediaStore.ACTION_PICK_IMAGES, Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)
        )
        try {
            openAttachMenu()
            ui.tapText(ui.str("chat_attach_photo"))
            if (!ui.eventually(10_000, 300) { held.sumOf { it.hits } > 0 }) fail("the app did not request the photo picker")
            engageByBackground()
            if (!ui.deliverHeldResult(Activity.RESULT_OK, Intent().setData(uri))) fail("the held photo result could not be handed back")
            Thread.sleep(COVER_SETTLE_MILLIS)
            val evidence = ui.windowEvidence("cc-photo-refused")
            assertOnlyCover("photo result while locked")
            enterAppLockCode()
            if (ui.find("preview-send", 5_000) != null) fail("the photo picked into the locked account opened the send preview")
            return "photo picker result under the cover: refused, no preview after the unlock ($evidence)"
        } finally {
            held.forEach(ui::removeMonitor)
            image.delete()
        }
    }

    /** The contact-card share sheet starts in its own task (FLAG_ACTIVITY_NEW_TASK); the sheet itself is intercepted. */
    private fun coverCheckShareTask(): String {
        ensureShell()
        openAccountSecurity()
        ui.tap("my-card")
        ui.need("my-card-text", Ui.LONG, "contact card text")
        if (!ui.scrollTo("my-card-share")) fail("My contact card has no Share action: ${ui.screen()}")
        var flags: Int? = null
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                flags = intent.flags
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        InstrumentationRegistry.getInstrumentation().addMonitor(monitor)
        try {
            ui.tap("my-card-share")
            if (!ui.eventually(10_000, 300) { flags != null }) fail("Share on My contact card started no share sheet")
        } finally {
            ui.removeMonitor(monitor)
        }
        val evidence = ui.windowEvidence("cc-share-task")
        if ((flags ?: 0) and Intent.FLAG_ACTIVITY_NEW_TASK == 0) fail("the share sheet does not start in its own task")
        ensureShell()
        return "share sheet: starts in its own task (FLAG_ACTIVITY_NEW_TASK), intercepted, nothing opened ($evidence)"
    }

    /**
     * f11 with --cover-checks: backup export across the lock. The save-location start is held, the lock engages, the location
     * is handed back under the cover, and nothing is written (also not after the unlock).
     */
    private fun coverCheckBackupExport(): String = withImmediateAppLock {
        ensureShell()
        openSettings()
        ui.open("backup", "backup-create")
        ui.need("job-save", Ui.LONG, "a finished backup to save")
        val target = File(ui.targetContext.cacheDir, "cc-export.rfbackup").apply { delete() }
        val held = ui.holdStarts(heldStartFilters(Intent.ACTION_CREATE_DOCUMENT))
        try {
            ui.tap("job-save")
            if (!ui.eventually(10_000, 300) { held.sumOf { it.hits } > 0 }) fail("the app did not ask for a save location")
            engageByBackground()
            if (!ui.deliverHeldResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(target)))) {
                fail("the held save location could not be handed back")
            }
            Thread.sleep(COVER_SETTLE_MILLIS)
            val evidence = ui.windowEvidence("cc-backup-export-refused")
            assertOnlyCover("backup save location while locked")
            if (target.exists()) fail("the backup was written while the account was locked")
            enterAppLockCode()
            if (ui.text(ui.str("backup_saved"), 3_000) != null || target.exists()) fail("the refused export was saved after the unlock")
            "backup export across the lock: the save location handed back under the cover was refused, nothing written ($evidence)"
        } finally {
            held.forEach(ui::removeMonitor)
            target.delete()
        }
    }

    /** Runs [block] with the app lock on and the timeout Immediately, then puts back what was set before (off, or the timeout). */
    private fun <T> withImmediateAppLock(block: () -> T): T {
        openAppLockPage()
        val wasOn = ui.need("app-lock-switch", Ui.LONG, "app lock switch").isChecked
        if (!wasOn) {
            ui.tap("app-lock-switch", Ui.LONG)
            if (!ui.eventually(Ui.LONG, 300) { ui.find("app-lock-switch", 300)?.isChecked == true }) fail("the app lock did not switch on")
        }
        val before = APP_LOCK_TIMEOUTS_MS.firstOrNull { timeout ->
            ui.find("app-lock-timeout:$timeout", 300)?.let { it.isSelected || it.isChecked } == true
        }
        ui.tap("app-lock-timeout:0", Ui.LONG)
        ensureShell()
        try {
            return block()
        } finally {
            runCatching {
                if (ui.find("app-lock-code", 1_000) != null) enterAppLockCode()
                if (!wasOn) {
                    turnAppLockOffWithRunCode()
                } else if (before != null && before != 0L) {
                    openAppLockPage()
                    ui.tap("app-lock-timeout:$before", Ui.LONG)
                    if (ui.eventually(4_000, 300) { ui.windowNode("app-lock-reauth") != null }) enterReauthRunCode()
                    ensureShell()
                }
            }
        }
    }

    /**
     * f22 with --cover-checks: the cover's own remove dialog stays on screen and usable while the window sweep runs (every
     * 100 ms): after a hold it is still a visible window, and "I understand" still enables Remove.
     */
    private fun coverCheckRemoveDialog(): String {
        Thread.sleep(REMOVE_DIALOG_HOLD_MILLIS)
        val evidence = ui.windowEvidence("cc-remove-dialog-held")
        val own = ui.ownWindows()
        val held = REMOVE_DIALOG_HOLD_MILLIS / 1000
        if (own.none { it.removeDialog }) fail("the cover's remove dialog is not a visible window after $held s: $own")
        ui.tap("remove-understand")
        if (!ui.eventually(Ui.SHORT, 300) { ui.find("remove-confirm", 300)?.isEnabled == true }) {
            fail("the cover's remove dialog did not take 'I understand' while the sweep runs: ${ui.screen()}")
        }
        ui.tap("remove-understand")
        if (!ui.eventually(Ui.SHORT, 300) { ui.find("remove-confirm", 300)?.isEnabled == false }) {
            fail("'I understand' did not untick in the cover's remove dialog: ${ui.screen()}")
        }
        return "the cover's remove dialog stayed a visible, usable window through $held s of sweeps ($evidence)"
    }

    companion object {
        private const val BACKGROUND_WAIT = 8_000L

        /** Cover checks: the settle time under the cover (many 100 ms sweeps), the emoji search bounds, the dialog hold. */
        private const val COVER_SETTLE_MILLIS = 1_500L
        private const val EMOJI_SCROLLS = 8
        private const val EMOJI_TRIES_PER_PAGE = 3
        private const val REMOVE_DIALOG_HOLD_MILLIS = 3_000L
        private val APP_LOCK_TIMEOUTS_MS = longArrayOf(0L, 60_000L, 300_000L, 900_000L, 3_600_000L)

        /** The card gallery activity (realrun source set; not in any other build type). */
        private const val CARD_GALLERY = "org.ramflux.android.cardgallery.CardGalleryActivity"
        private const val GALLERY_PAGES = 14
        private const val DARK_PAGES = 5
        private const val RUN_RETAP_WAIT = 4_000L

        /** The languages the MLS walk runs in; the gallery gets the tag in its intent. */
        private val MLS_WALK_LOCALES = listOf("en", "zh-CN")

        /** Flow 22: the code form's escalating waits after failures 5 to 9 (core's throttle), the attempts and the reading slack. */
        private val EXHAUST_WAITS_SECS = longArrayOf(30, 60, 120, 240, 480)
        private const val EXHAUST_ATTEMPTS = 10
        private const val WAIT_FROM_ATTEMPT = 5
        private const val WAIT_READ_SLACK_SECS = 25L
        private const val WAIT_END_SLACK_SECS = 90L
        private const val WAIT_EARLY_SLACK_SECS = 5L

        /** Taps on the cover's Unlock while the form stays unanswered (a lost tap), and how long one answer may take. */
        private const val UNLOCK_TAPS = 3

        /** The short id line as `shortAccountId` defines it (up to eight characters, grouped `xxxx xxxx`). */
        private val SHORT_ID_LINE = Regex("""^(\S{1,4}|\S{4} \S{1,4})$""")
        private const val UNLOCK_ANSWER_MILLIS = 8_000L
        private const val PHRASE_WORDS = 24
        private const val CODE_DIGITS = 6

        /** Flow 20's phase in [RunState]: steps 7 and 8 wait for a new app process; the notes of the steps passed so far. */
        private const val APP_LOCK_PHASE = "app-lock-phase"
        private const val APP_LOCK_NOTES = "app-lock-notes"
        private const val APP_LOCK_LOCKED = "locked"
        private const val APP_LOCK_OFF = "off"

        /** Flow 23's phase in [RunState] (the cold starts wait for a new app process), its notes and account names. */
        private const val F23_PHASE = "f23-phase"
        private const val F23_NOTES = "f23-notes"
        private const val F23_NAME_A = "f23-name-a"
        private const val F23_NAME_B = "f23-name-b"
        private const val F23_SHORT_B = "f23-short-b"
        private const val F23_COLD_ONE_HELD = "cold-one-held"
        private const val F23_COLD_BOTH_HELD = "cold-both-held"

        /** Flow 24's phase in [RunState] (the cold start waits for a new app process), the account name and the notes so far. */
        private const val F24_PHASE = "f24-phase"
        private const val F24_NAME = "f24-name"
        private const val F24_NOTES = "f24-notes"
        private const val F24_COLD = "cold"
        private const val F24_ROW_SETTINGS = "24a-app-lock-off"
        private const val F24_ROW_HOME = "24b-home-wait"
        private const val F24_ROW_RECENTS = "24c-recents"
        private const val F24_ROW_COLD = "24d-cold-start"
        private const val F24_ROW_SCREEN = "24e-screen-off"
        private const val F24_ROW_REMOVE = "24f-remove-account"
        private const val HOME_WAIT_MILLIS = 90_000L
        private const val HOME_WAIT_CAP_MILLIS = 600_000L
        private const val RECENTS_HOLD_MILLIS = 3_000L
        private const val F24_SETTLE_MILLIS = 3_000L
        private const val F24_SCREEN_OFF_MILLIS = 5_000L
        private val F24_LOCK_TAGS = listOf(
            "app-lock-code", "app-lock-retry", "app-lock-exhausted", "app-lock-wait", "app-lock-unlock", "unlock-code",
            "startup-unlock-header", "startup-details-header", "startup-info-header", "unlock-account-name", "shell-locked"
        )

        /** [ThrowawayCodes] names of flow 23's two accounts. */
        private const val F23_CODE_A = "f23-a"
        private const val F23_CODE_B = "f23-b"

        /** An account exists on this install when flow 01 saved its code (flows run in separate processes). */
        private val accountReady get() = RunCode.exists()

        /**
         * Why a flow that needs the run's account is BLOCKED: flow f01 creates it and keeps its code and display name in
         * the app's run state, which lives as long as the install. Run f01 first, in the same invocation or in an earlier
         * one on the same install (no reinstall in between).
         */
        private const val NO_ACCOUNT = "no account on this install: flow f01 must run first, in this invocation " +
            "(--tests \"f01 ...\") or an earlier one on the same install (--no-install)"

        /** Flows run in this process so far; am instrument starts a new app process per invocation. */
        private var flowsInProcess = 0
        private var coldProcess = false

        /** True while a screen with recovery words is shown: no screenshot is taken, not even of a failure. */
        private var secretScreen = false

        @JvmStatic @AfterClass
        fun erase() {
            RealRunProbe.erase()
        }
    }
}

/** Size of the phone's large upload in the media flow (megabytes) and how long a paused upload must hold. */
private const val LARGE_MB = 120
private const val PAUSE_HOLD_MS = 5_000L

/** How long alice is watched for a message the phone deleted while sending. */
private const val CANCEL_WATCH_MS = 30_000L

/** How long a paused upload's percent must hold before a delete counts as racing nothing. */
private const val PAUSE_STABLE_MS = 3_000L

/** The peer harness makes files of at most 4 MiB. */
private const val PEER_FILE_BYTES = 4 * 1024 * 1024
