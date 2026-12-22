// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC
// Evidence tool for UI review, not a check: records the MLS gallery states; runs only with -Pramflux.mlsGalleryShots=true.

package org.ramflux.android.mlsgallery

import android.content.Intent
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import java.io.File
import java.time.Duration
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The MLS admin states (common walk list W3-1 to W3-19) captured on the JVM: the same steps as the phone walk (`MlsGroupWalk`) over
 * the realrun MLS gallery, with time advanced by the test instead of waited for. One capture per state, named
 * `<walk>-<state>-<theme>-<locale>.png` under `build/outputs/roborazzi/mls-m3/`, and one line per capture in `checks.txt` listing
 * clipped texts and texts laid out one character per line, for review. Realrun build only, and excluded from every test task
 * unless the property is set: `CI=true ./gradlew :app:testRealrunUnitTest -Pramflux.mlsGalleryShots=true
 * --tests '*MlsGalleryScreenshotTest*'`. It holds real sleeps (the paced walk), so it never joins an aggregate run.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalRoborazziApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class MlsGalleryScreenshotTest(private val walk: String, private val locale: String, private val dark: Boolean) {
    @get:Rule val compose = createEmptyComposeRule()

    private lateinit var scenario: ActivityScenario<MlsGalleryActivity>
    private val theme = if (dark) "dark" else "light"
    private val out = File("build/outputs/roborazzi/mls-m3")

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}-{2}")
        fun cases(): List<Array<Any>> = buildList {
            for (walk in WALKS) for (locale in listOf("en", "zh-CN")) for (dark in listOf(false, true)) add(arrayOf(walk, locale, dark))
        }

        private val WALKS = listOf(
            "w3-01", "w3-02", "w3-03", "w3-04", "w3-05", "w3-06", "w3-07", "w3-08", "w3-09", "w3-10", "w3-11", "w3-12", "w3-13",
            "w3-14", "w3-15", "w3-16", "w3-17", "w3-18", "w3-19"
        )
        const val STEP = 100L
        const val STEP_WAIT = 15_000L
        const val LONG_WAIT = 30_000L
        const val FLIGHT_WAIT = 6_000L
        const val EVENT_WAIT = 15_000L
        const val SETTLE = 600L
        const val FLIGHT = 400L

        // A save shows "Saving…" until its reply or event, one second in: the capture is taken well before that.
        const val SAVING = 100L
        const val EVENT_SETTLE = 2_500L
        const val PUSH_REPLY = 1_500L
        const val WARNING_SETTLE = 900L
        const val STALE_REPLY = 4_500L
        const val LOCK_LATER_WAIT = 20_000L
        const val ABSENT_WAIT = 1_500L
        const val PACED_WAIT = 5_500L

        // The bound of a committed member action (30 s) and a little more.
        const val PENDING_BOUND_WAIT = 31_000L
        const val HOME_BACKS = 6
        const val MAX_SWIPES = 60
        const val NAME_TOO_LONG = 65
        const val ACTIVE_STEPS = 9
        const val DRAFT_NAME = "Typed before the lock"
        const val TYPED_LINK = "rfinv-typed-before-lock"
    }

    @Test fun states() {
        out.mkdirs()
        val intent = Intent(ApplicationProvider.getApplicationContext(), MlsGalleryActivity::class.java)
            .putExtra(MlsGalleryActivity.EXTRA_LOCALE, locale)
            .putExtra(MlsGalleryActivity.EXTRA_DARK, dark)
        scenario = ActivityScenario.launch(intent)
        need("mls-gallery")
        when (walk) {
            "w3-01" -> w31()
            "w3-02" -> w32()
            "w3-03" -> w33()
            "w3-04" -> w34()
            "w3-05" -> w35()
            "w3-06" -> w36()
            "w3-07" -> w37()
            "w3-08" -> w38()
            "w3-09" -> w39()
            "w3-10" -> w310()
            "w3-11" -> w311()
            "w3-12" -> w312()
            "w3-13" -> w313()
            "w3-14" -> w314()
            "w3-16" -> w316()
            "w3-17" -> w317()
            "w3-18" -> w318()
            "w3-19" -> w319()
            else -> w315()
        }
    }

    @After fun close() {
        if (::scenario.isInitialized) scenario.close()
    }

    // ---- time and nodes ---------------------------------------------------------------------------------------------

    /** Moves the scripted time (main looper) and the frame clock forward by [ms], in steps. */
    private fun advance(ms: Long) {
        var left = ms
        while (left > 0) {
            val step = minOf(STEP, left)
            compose.mainClock.advanceTimeBy(step)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
            left -= step
        }
        compose.waitForIdle()
    }

    /**
     * Lets wall-clock time pass as well as scripted time: a paced refusal and its fixture compare against the time of day, so its end
     * needs [ms] of both.
     */
    private fun realWait(ms: Long) {
        Thread.sleep(ms)
        advance(ms)
    }

    // The unmerged tree: a compact kit button carries its tag on the drawn frame inside its click target.
    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private var last = "start"

    private fun fail(message: String): Nothing {
        // The screen at the failure, for the report.
        runCatching { captureScreenRoboImage(File(out, "failed-$walk-$theme-$locale.png").path) }
        val tags = runCatching {
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.TestTag), useUnmergedTree = true)
                .fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag] }
        }.getOrDefault(emptyList())
        throw AssertionError("$walk ($locale, $theme) after $last: $message; tags on screen: ${tags.joinToString(",")}")
    }

    private fun eventually(wait: Long, check: () -> Boolean): Boolean {
        var waited = 0L
        compose.waitForIdle()
        while (!check()) {
            if (waited >= wait) return false
            advance(STEP)
            waited += STEP
        }
        return true
    }

    private fun need(tag: String, wait: Long = STEP_WAIT) {
        if (!eventually(wait) { exists(tag) }) fail("'$tag' did not appear within ${wait / 1000} s")
    }

    private fun appears(tag: String, wait: Long = STEP_WAIT) = need(tag, wait)

    private fun absent(tag: String, wait: Long = ABSENT_WAIT) {
        if (!eventually(wait) { !exists(tag) }) fail("'$tag' is on screen but must not be")
    }

    private fun gone(tag: String, wait: Long = STEP_WAIT) {
        if (!eventually(wait) { !exists(tag) }) fail("'$tag' did not go within ${wait / 1000} s")
    }

    /**
     * Taps [tag]: scrolled into view where a scrollable parent allows it, then clicked through its click action, so a control below
     * the window of the (non-scrolling) gallery menu is reached as the taller phone screen reaches it.
     */
    private fun tap(tag: String) {
        need(tag)
        val node = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).onFirst()
        runCatching { node.performScrollTo() }
        val clickable = node.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick) != null
        val inner = compose.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
        when {
            clickable -> node.performSemanticsAction(SemanticsActions.OnClick)
            // A bar whose action is a clickable text inside it (the tip bar's "Try again").
            inner.fetchSemanticsNodes().isNotEmpty() -> inner.onFirst().performSemanticsAction(SemanticsActions.OnClick)
            else -> node.performClick()
        }
        advance(STEP)
    }

    /** The editable node of the field tagged [tag] (the tag may sit on the field's frame). */
    private fun field(tag: String) =
        compose.onAllNodes(hasSetTextAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag))), useUnmergedTree = true).onFirst()

    private fun fill(tag: String, text: String) {
        need(tag)
        field(tag).performTextReplacement(text)
        advance(STEP)
    }

    private fun fieldText(tag: String): String = field(tag).fetchSemanticsNode().config
        .getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun back() {
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        advance(SETTLE)
    }

    private fun home() {
        repeat(HOME_BACKS) {
            if (exists("mls-gallery")) return
            back()
        }
        if (!exists("mls-gallery")) fail("the gallery list did not come back")
    }

    private fun menu() {
        repeat(HOME_BACKS) {
            if (exists("mls-group-view-chat")) return
            back()
        }
        if (!exists("mls-group-view-chat")) fail("the fixture menu did not come back")
    }

    /** The largest scrollable container on screen. */
    private fun mainList(): SemanticsNodeInteraction? {
        val lists = compose.onAllNodes(hasScrollAction())
        val nodes = lists.fetchSemanticsNodes()
        if (nodes.isEmpty()) return null
        val index = nodes.indices.maxBy { nodes[it].size.width.toLong() * nodes[it].size.height }
        return lists[index]
    }

    /**
     * Brings [tag] into the composition: swipes the main list towards its start, then towards its end, looking in the unmerged tree
     * after each swipe (a tag inside a click target is not matched by a scroll-to-node search), then tries every container's
     * scroll-to-node search.
     */
    private fun findInList(tag: String) {
        if (exists(tag)) return
        for (towardsStart in listOf(true, false)) {
            repeat(MAX_SWIPES / 2) {
                val list = mainList() ?: return@repeat
                list.performTouchInput { if (towardsStart) swipeDown() else swipeUp() }
                advance(SETTLE)
                if (exists(tag)) return
            }
        }
        val lists = compose.onAllNodes(hasScrollAction())
        val count = lists.fetchSemanticsNodes().size
        for (i in 0 until count) {
            if (runCatching { lists[i].performScrollToNode(hasTestTag(tag)) }.isSuccess) {
                advance(SETTLE)
                if (exists(tag)) return
            }
        }
        fail("'$tag' is not in any list")
    }

    /** Swipes the first scrollable container up until [tag] is composed (the end of a paged list). */
    private fun swipeUntil(tag: String) {
        repeat(MAX_SWIPES) {
            if (exists(tag)) return
            compose.onAllNodes(hasScrollAction()).onFirst().performTouchInput { swipeUp() }
            advance(SETTLE)
        }
        if (!exists(tag)) fail("'$tag' did not come into view after $MAX_SWIPES swipes")
    }

    private fun openFixture(id: String) {
        home()
        findInList("mls-group-fixture-$id")
        tap("mls-group-fixture-$id")
        need("mls-group-view-chat")
    }

    private fun openView(view: String) {
        need("mls-group-view-chat")
        tap("mls-group-view-$view")
    }

    private fun openFromList(groupId: String) {
        openView("list")
        findInList("mls-group-row-$groupId")
        tap("mls-group-row-$groupId")
    }

    /** One capture of the whole screen (sheets and dialogs included) plus its text checks. */
    private fun shot(walk: String, state: String) {
        advance(SETTLE)
        val name = "$walk-$state-$theme-$locale"
        last = state
        captureScreenRoboImage(File(out, "$name.png").path)
        val clipped = texts { layout -> clipped(layout) }
        val narrow = texts { layout -> narrow(layout) }
        val line = buildString {
            append(name)
            append(" | clipped: ").append(clipped.ifEmpty { listOf("none") }.joinToString("; "))
            append(" | one-per-line: ").append(narrow.ifEmpty { listOf("none") }.joinToString("; "))
        }
        synchronized(MlsGalleryScreenshotTest::class.java) { File(out, "checks.txt").appendText(line + "\n") }
    }

    private fun texts(test: (TextLayoutResult) -> Boolean): List<String> =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
            .fetchSemanticsNodes().mapNotNull { node ->
                val layouts = mutableListOf<TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
                if (layouts.any(test)) node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text } ?: "<text>" else null
            }

    private fun clipped(layout: TextLayoutResult): Boolean {
        val paragraph = layout.multiParagraph
        return paragraph.didExceedMaxLines || paragraph.height - layout.size.height > 1f ||
            (0 until layout.lineCount).any { layout.isLineEllipsized(it) }
    }

    /** Three or more lines that hold at most one character each: a column squeezed to one character wide. */
    private fun narrow(layout: TextLayoutResult): Boolean {
        if (layout.lineCount < 3) return false
        val short = (0 until layout.lineCount).count { line ->
            layout.getLineEnd(line, visibleEnd = true) - layout.getLineStart(line) <= 1
        }
        return short >= layout.lineCount - 1
    }

    // ---- W3-1 to W3-6 -----------------------------------------------------------------------------------------------

    private fun w31() {
        openFixture("F3-1")
        openView("info")
        need("mls-requests-entry")
        shot("w3-01", "a-info-requests-entry")
        tap("mls-requests-entry")
        need("mls-request-row-0")
        shot("w3-01", "b-requests-list")
        tap("mls-request-approve-0")
        need("mls-confirm-primary")
        shot("w3-01", "c-approve-confirm-named")
        tap("mls-confirm-primary")
        appears("mls-request-phase-0", FLIGHT_WAIT)
        shot("w3-01", "d-approve-in-flight")
        gone("mls-request-phase-0", EVENT_WAIT)
        shot("w3-01", "e-approved-row-gone")
        tap("mls-request-approve-0")
        tap("mls-confirm-primary")
        appears("mls-requests-gone", FLIGHT_WAIT)
        shot("w3-01", "f-request-not-found")
        tap("mls-request-decline-0")
        need("mls-confirm-primary")
        shot("w3-01", "g-decline-confirm")
        tap("mls-confirm-primary")
        appears("mls-request-phase-0", FLIGHT_WAIT)
        shot("w3-01", "h-declining")
        gone("mls-request-phase-0", EVENT_WAIT)
        absent("mls-requests-gone")
        shot("w3-01", "i-declined-notice-cleared")
        tap("mls-request-approve-0")
        tap("mls-confirm-primary")
        appears("mls-request-error-0", FLIGHT_WAIT)
        // Dana's row says why; the page line says why every other Approve is greyed too.
        appears("mls-requests-paced")
        shot("w3-01", "j-paced")
        realWait(PACED_WAIT)
        gone("mls-request-error-0", EVENT_WAIT)
        absent("mls-requests-paced")
        shot("w3-01", "k-paced-over")
        tap("mls-request-approve-1")
        tap("mls-confirm-primary")
        appears("mls-requests-busy", FLIGHT_WAIT)
        shot("w3-01", "l-busy-other-rows-disabled")
        gone("mls-requests-busy", EVENT_WAIT)
        tap("mls-request-approve-1")
        need("mls-confirm-primary")
        appears("mls-requests-confirm-agent-note")
        shot("w3-01", "m-approve-confirm-agent")
        tap("mls-confirm-cancel")
        gone("mls-requests-confirm")
        tap("mls-request-approve-2")
        need("mls-confirm-primary")
        shot("w3-01", "n-approve-confirm-unnamed")
        tap("mls-confirm-cancel")
        gone("mls-requests-confirm")
        shot("w3-01", "o-requests-fay-and-expiry")
    }

    private fun w32() {
        openFixture("F3-2")
        openView("info")
        need("mls-requests-entry")
        shot("w3-02", "a-info-more-than-200")
        tap("mls-requests-entry")
        need("mls-request-row-0")
        shot("w3-02", "b-first-page")
        swipeUntil("mls-requests-retry")
        shot("w3-02", "c-page-error-last-row")
        tap("mls-requests-retry")
        gone("mls-requests-retry", EVENT_WAIT)
        swipeUntil("mls-request-row-229")
        shot("w3-02", "d-second-page-end")
    }

    private fun w33() {
        openFixture("F3-3")
        openView("members")
        need("mls-member-menu-1")
        shot("w3-03", "a-members-owner")
        tap("mls-member-menu-2")
        need("mls-member-action-make_admin")
        shot("w3-03", "b-menu-member-row")
        tap("mls-member-action-make_admin")
        need("mls-confirm-primary")
        shot("w3-03", "c-make-admin-confirm")
        tap("mls-confirm-primary")
        appears("mls-member-menu-2", EVENT_WAIT)
        shot("w3-03", "d-role-done-event-first")
        tap("mls-member-menu-1")
        need("mls-member-action-make_member")
        shot("w3-03", "e-menu-admin-row")
        tap("mls-member-action-make_member")
        need("mls-confirm-primary")
        shot("w3-03", "f-demote-confirm")
        tap("mls-confirm-cancel")
        gone("mls-member-confirm")
        tap("mls-member-menu-3")
        tap("mls-member-action-remove")
        need("mls-confirm-primary")
        shot("w3-03", "g-remove-confirm")
        tap("mls-confirm-primary")
        gone("mls-member-menu-3", FLIGHT_WAIT)
        shot("w3-03", "h-remove-updating")
        appears("mls-member-menu-3", EVENT_WAIT)
        shot("w3-03", "i-remove-done")
        tap("mls-member-menu-3")
        tap("mls-member-action-ban")
        need("mls-confirm-primary")
        shot("w3-03", "j-ban-confirm")
        tap("mls-confirm-primary")
        gone("mls-member-menu-3", FLIGHT_WAIT)
        appears("mls-member-menu-3", EVENT_WAIT)
        shot("w3-03", "k-ban-done")
    }

    private fun w34() {
        openFixture("F3-4")
        openView("members")
        need("mls-member-menu-3")
        shot("w3-04", "a-members-admin")
        tap("mls-member-menu-3")
        need("mls-member-action-remove")
        absent("mls-member-action-make_admin")
        shot("w3-04", "b-menu-remove-ban-only")
        tap("mls-member-action-remove")
        need("mls-confirm-primary")
        shot("w3-04", "c-remove-confirm")
        tap("mls-confirm-primary")
        appears("mls-member-action-error", EVENT_WAIT)
        shot("w3-04", "d-not-admin-text")
        gone("mls-member-menu-3", EVENT_WAIT)
        shot("w3-04", "e-after-reread-no-menus")
    }

    private fun w35() {
        openFixture("F3-5")
        openView("members")
        need("mls-member-menu-3")
        tap("mls-member-menu-3")
        tap("mls-member-action-remove")
        need("mls-confirm-primary")
        tap("mls-confirm-primary")
        tap("mls-member-menu-4")
        appears("mls-member-menu-busy", FLIGHT_WAIT)
        shot("w3-05", "a-busy-member-menu")
        back()
        gone("mls-member-menu")
        shot("w3-05", "b-busy-list-updating-row")
    }

    private fun w36() {
        openFixture("F3-6")
        openView("settings")
        need("mls-settings-name")
        shot("w3-06", "a-settings")
        fill("mls-settings-name", "x".repeat(NAME_TOO_LONG))
        shot("w3-06", "b-name-too-long")
        fill("mls-settings-name", "Design team")
        tap("mls-settings-save")
        advance(SAVING)
        shot("w3-06", "c-name-saving-old-name-stays")
        advance(EVENT_SETTLE)
        shot("w3-06", "d-renamed")
        tap("mls-settings-approval")
        need("mls-settings-confirm")
        shot("w3-06", "e-approval-off-confirm")
        tap("mls-confirm-primary")
        advance(SAVING)
        shot("w3-06", "f-approval-saving")
        advance(EVENT_SETTLE)
        shot("w3-06", "g-approval-off-done")
        tap("mls-settings-approval")
        advance(SAVING)
        shot("w3-06", "h-approval-on-saving")
        advance(EVENT_SETTLE)
        shot("w3-06", "i-approval-on-done")
        back()
        openView("info")
        findInList("mls-push-all")
        shot("w3-06", "j-push-picker")
        tap("mls-push-all")
        advance(SAVING)
        shot("w3-06", "k-push-saving-current-looks-selected")
        advance(PUSH_REPLY)
        shot("w3-06", "l-push-all-done")
        findInList("mls-push-none")
        tap("mls-push-none")
        appears("mls-push-failed", EVENT_WAIT)
        shot("w3-06", "m-push-failed-old-value-kept")
    }

    // ---- W3-7 to W3-15 ----------------------------------------------------------------------------------------------

    private fun w37() {
        openFixture("F3-7")
        openView("chat")
        appears("mls-catchup-banner", LONG_WAIT)
        shot("w3-07", "a-running")
        tap("mls-catchup-skip")
        need("mls-skip-dialog")
        shot("w3-07", "b-skip-dialog")
        tap("mls-skip-cancel")
        gone("mls-skip-dialog")
        shot("w3-07", "c-keep-catching-up")
        tap("mls-catchup-skip")
        need("mls-skip-confirm")
        tap("mls-skip-confirm")
        advance(FLIGHT)
        shot("w3-07", "d-skipping")
        advance(SETTLE)
        shot("w3-07", "e-rejoining-after-skip")
        gone("mls-catchup-banner", LONG_WAIT)
        shot("w3-07", "f-idle-after-skip")
        back()
        openFromList("g-latecatch")
        appears("mls-catchup-banner", LONG_WAIT)
        shot("w3-07", "g-late-running")
        tap("mls-catchup-skip")
        need("mls-skip-confirm")
        tap("mls-skip-confirm")
        gone("mls-catchup-banner", EVENT_WAIT)
        shot("w3-07", "h-late-idle-event-first")
        advance(EVENT_SETTLE)
        absent("mls-catchup-banner")
        shot("w3-07", "i-late-reply-changes-nothing")
        back()
        openFromList("g-catch0")
        appears("mls-catchup-banner", LONG_WAIT)
        shot("w3-07", "j-indeterminate")
    }

    private fun w38() {
        openFixture("F3-8")
        openView("chat")
        need("mls-f38-next", LONG_WAIT)
        val steps = listOf(
            "fork_alarm", "rejoin_pruned", "rejoin_gate_rejected", "rejoin_apply_failed", "rejoin_welcome_expired", "rejoin_state_lost",
            "rejoin_unknown_reason", "undecryptable", "admission_needs_online", "host_unusual", "head_commit_rejected", "unknown_code"
        )
        steps.forEachIndexed { index, name ->
            tap("mls-f38-next")
            advance(WARNING_SETTLE)
            shot("w3-08", "%02d-%s".format(index + 1, name))
            if (name == "head_commit_rejected") {
                tap("mls-warning-action-head_commit_rejected")
                need("mls-void-dialog")
                shot("w3-08", "%02d-head-rejected-undo-confirm".format(index + 1))
                tap("mls-void-cancel")
                gone("mls-void-dialog")
            }
            tap("mls-f38-clear")
            advance(SETTLE)
        }
        repeat(ACTIVE_STEPS) {
            tap("mls-f38-next")
            advance(SETTLE)
        }
        appears("mls-warning-more", EVENT_WAIT)
        shot("w3-08", "13-three-active-two-shown-plus-more")
        tap("mls-warning-more")
        need("mls-warning-fork_alarm")
        shot("w3-08", "14-info-every-warning-rows")
        back()
        openView("chat")
        need("mls-warning-hide-undecryptable")
        tap("mls-warning-hide-undecryptable")
        shot("w3-08", "15-undecryptable-hidden-admission-shown")
        home()
        openFixture("F3-8")
        openView("chat")
        need("mls-f38-stale", LONG_WAIT)
        tap("mls-f38-stale")
        appears("mls-warning-fork_alarm", FLIGHT_WAIT)
        shot("w3-08", "16-stale-step-fork-set")
        gone("mls-warning-fork_alarm", EVENT_WAIT)
        advance(STALE_REPLY)
        absent("mls-warning-fork_alarm")
        shot("w3-08", "17-after-stale-read-fork-not-back")
    }

    private fun w39() {
        openFixture("F3-9")
        openView("chat")
        appears("chat-timeline", LONG_WAIT)
        absent("mls-quota-line")
        shot("w3-09", "a-design-no-post-quota-line")
        back()
        openView("info")
        need("mls-info-approval", LONG_WAIT)
        absent("mls-info-commit-quota")
        shot("w3-09", "b-design-no-commit-quota-info")
        back()
        openFromList("g-neighbours")
        appears("chat-timeline", LONG_WAIT)
        absent("mls-quota-line")
        shot("w3-09", "c-neighbours-no-first-day-line")
        back()
        openView("info")
        need("mls-info-privacy-delay", LONG_WAIT)
        absent("mls-info-commit-quota")
        shot("w3-09", "d-neighbours-privacy-row")
        back()
        openFromList("g-large")
        appears("mls-privacy-eta", LONG_WAIT)
        absent("mls-quota-line")
        shot("w3-09", "e-scale-eta-time-of-day-no-quota-line")
    }

    private fun w310() {
        openFixture("F3-10")
        openView("chat")
        appears("mls-void-250", LONG_WAIT)
        shot("w3-10", "a-head-commit-row")
        tap("mls-void-250")
        need("mls-void-action")
        shot("w3-10", "b-undo-entry")
        tap("mls-void-action")
        need("mls-void-dialog")
        shot("w3-10", "c-undo-confirm")
        tap("mls-void-confirm")
        appears("mls-void-undoing", FLIGHT_WAIT)
        shot("w3-10", "d-undoing")
        appears("mls-undone-250", EVENT_WAIT)
        shot("w3-10", "e-undone-mark-and-void-line")
        back()
        openFromList("g-stale")
        appears("mls-void-250", LONG_WAIT)
        tap("mls-void-250")
        need("mls-void-action")
        tap("mls-void-action")
        need("mls-void-dialog")
        tap("mls-void-confirm")
        appears("mls-notice", EVENT_WAIT)
        shot("w3-10", "f-not-head-text")
    }

    private fun w311() {
        openFixture("F3-11")
        openView("members")
        need("mls-member-menu-3")
        tap("mls-member-menu-3")
        tap("mls-member-action-remove")
        need("mls-confirm-primary")
        tap("mls-confirm-primary")
        advance(FLIGHT)
        shot("w3-11", "a-removing-in-flight")
        gone("mls-member-menu-4", EVENT_WAIT)
        appears("mls-removal-notice", EVENT_WAIT)
        shot("w3-11", "b-removed-read-only-members")
        advance(EVENT_SETTLE)
        shot("w3-11", "c-late-reply-changes-nothing")
        back()
        openView("chat")
        appears("mls-readonly", EVENT_WAIT)
        appears("mls-history-unavailable", EVENT_WAIT)
        shot("w3-11", "d-chat-read-only-footer")
        back()
        openView("info")
        appears("mls-removal-notice", EVENT_WAIT)
        absent("mls-info-leave")
        shot("w3-11", "e-removed-info-no-leave")
    }

    private fun w312() {
        openFixture("F3-12")
        openView("requests")
        need("mls-request-row-0")
        tap("mls-request-approve-0")
        need("mls-requests-confirm")
        shot("w3-12", "a-confirm-open-before-lock")
        tap("mls-f312-lock")
        need("mls-group-view-chat", EVENT_WAIT)
        absent("mls-requests-confirm")
        shot("w3-12", "b-locked-everything-closed")
        tap("mls-f312-unlock")
        openView("requests")
        need("mls-request-row-0", EVENT_WAIT)
        absent("mls-requests-confirm")
        absent("mls-requests-approval-off")
        shot("w3-12", "c-reopened-nothing-survives")
        tap("mls-request-approve-0")
        tap("mls-confirm-primary")
        advance(FLIGHT)
        tap("mls-f312-lock")
        need("mls-group-view-chat", EVENT_WAIT)
        shot("w3-12", "d-locked-during-approve")
        tap("mls-f312-unlock")
        openView("requests")
        need("mls-request-row-0", EVENT_WAIT)
        advance(EVENT_SETTLE)
        absent("mls-request-phase-0")
        shot("w3-12", "e-late-reply-dropped")
        menu()
        openView("invites")
        tap("mls-invite-new")
        appears("mls-invite-link", EVENT_WAIT)
        appears("mls-invite-qr")
        shot("w3-12", "f-invite-link-before-lock")
        tap("mls-f312-lock")
        need("mls-group-view-chat", EVENT_WAIT)
        absent("mls-invite-link")
        absent("mls-invite-qr")
        shot("w3-12", "g-invite-closed-by-lock")
        tap("mls-f312-unlock")
        openView("invites")
        need("mls-invite-new", EVENT_WAIT)
        absent("mls-invite-revoke-confirm")
        shot("w3-12", "h-invite-reopened")
        menu()
        openView("settings")
        need("mls-settings-name")
        fill("mls-settings-name", DRAFT_NAME)
        tap("mls-settings-approval")
        need("mls-settings-confirm")
        shot("w3-12", "i-settings-draft-and-confirm-before-lock")
        tap("mls-f312-lock")
        need("mls-group-view-chat", EVENT_WAIT)
        absent("mls-settings-confirm")
        shot("w3-12", "j-settings-closed-by-lock")
        tap("mls-f312-unlock")
        openView("settings")
        need("mls-settings-name", EVENT_WAIT)
        absent("mls-settings-confirm")
        if (fieldText("mls-settings-name") == DRAFT_NAME) fail("the typed name survived the lock")
        shot("w3-12", "k-settings-reopened-no-draft")
        menu()
        openView("members")
        need("mls-member-menu-2")
        tap("mls-member-menu-2")
        tap("mls-member-action-remove")
        need("mls-member-confirm")
        shot("w3-12", "l-member-confirm-before-lock")
        tap("mls-f312-lock")
        need("mls-group-view-chat", EVENT_WAIT)
        absent("mls-member-confirm")
        shot("w3-12", "m-members-closed-by-lock")
        tap("mls-f312-unlock")
        openView("members")
        need("mls-member-menu-2", EVENT_WAIT)
        absent("mls-member-confirm")
        absent("mls-member-menu")
        shot("w3-12", "n-members-reopened")
        menu()
        openView("list")
        need("mls-join-open")
        tap("mls-f312-lock-later")
        tap("mls-join-open")
        need("mls-join-field")
        fill("mls-join-field", TYPED_LINK)
        shot("w3-12", "o-join-link-typed-before-lock")
        gone("mls-join-sheet", LOCK_LATER_WAIT)
        shot("w3-12", "p-join-closed-by-lock")
        tap("mls-f312-unlock")
        tap("mls-join-open")
        need("mls-join-field")
        if (fieldText("mls-join-field") == TYPED_LINK) fail("the typed link survived the lock")
        shot("w3-12", "q-join-reopened-empty")
        tap("mls-join-cancel")
        gone("mls-join-sheet")
    }

    private fun w313() {
        openFixture("F3-13")
        openView("chat")
        appears("mls-warning-admission_needs_online", LONG_WAIT)
        appears("mls-hint-invite")
        shot("w3-13", "a-chat-admission-banner")
        back()
        openView("info")
        findInList("mls-hint-invite")
        shot("w3-13", "b-info-admission-row")
        tap("mls-hint-invite")
        need("mls-invite-note", EVENT_WAIT)
        shot("w3-13", "c-invite-panel-approval-off-note")
    }

    private fun w314() {
        openFixture("F3-14")
        openView("requests")
        appears("mls-requests-retry", LONG_WAIT)
        shot("w3-14", "a-requests-unavailable")
        back()
        openView("settings")
        need("mls-settings-name")
        fill("mls-settings-name", "Design team")
        tap("mls-settings-save")
        appears("mls-settings-error", EVENT_WAIT)
        shot("w3-14", "b-settings-unavailable")
        back()
        openView("info")
        findInList("mls-push-all")
        tap("mls-push-all")
        appears("mls-push-failed", EVENT_WAIT)
        shot("w3-14", "c-push-unavailable")
        back()
        openView("members")
        need("mls-member-menu-2")
        tap("mls-member-menu-2")
        tap("mls-member-action-make_admin")
        need("mls-confirm-primary")
        tap("mls-confirm-primary")
        appears("mls-member-action-error", EVENT_WAIT)
        shot("w3-14", "d-member-action-unavailable")
    }

    private fun w315() {
        openFixture("F3-1")
        openView("invites")
        need("mls-invite-days")
        need("mls-invite-note")
        shot("w3-15", "a-invite-presets-approval-on-note")
    }

    /** Removed from the group, then joined again: the member list and the info come back. */
    private fun w316() {
        openFixture("F3-15")
        openView("members")
        need("mls-member-menu-3")
        shot("w3-16", "a-members-before-removal")
        back()
        tap("mls-f315-remove")
        advance(EVENT_SETTLE)
        openView("members")
        appears("mls-removal-notice", EVENT_WAIT)
        absent("mls-members-search")
        absent("mls-member-menu-3")
        shot("w3-16", "b-removed-notice-no-rows")
        back()
        openView("info")
        appears("mls-removal-notice", EVENT_WAIT)
        absent("mls-info-members")
        shot("w3-16", "c-removed-info-name-and-notice")
        back()
        tap("mls-f315-join")
        advance(EVENT_SETTLE)
        openView("members")
        need("mls-member-menu-3", EVENT_WAIT)
        absent("mls-removal-notice")
        shot("w3-16", "d-joined-again-list-back")
        back()
        openView("info")
        need("mls-info-members-entry", EVENT_WAIT)
        absent("mls-removal-notice")
        shot("w3-16", "e-joined-again-info")
    }

    /**
     * A removal is committed but its event never comes: at the bound the row is free again and the sent notice names Dana. Her
     * menu keeps the notice; its "Refresh" reads the member list once and the notice goes with the tap.
     */
    private fun w317() {
        openFixture("F3-16")
        openView("members")
        need("mls-member-menu-3")
        tap("mls-member-menu-3")
        tap("mls-member-action-remove")
        need("mls-confirm-primary")
        tap("mls-confirm-primary")
        gone("mls-member-menu-3", FLIGHT_WAIT)
        shot("w3-17", "a-remove-updating")
        advance(PENDING_BOUND_WAIT)
        appears("mls-member-sent-not-shown", EVENT_WAIT)
        need("mls-member-menu-3")
        absent("mls-member-done")
        shot("w3-17", "b-sent-not-shown-row-free")
        tap("mls-member-menu-3")
        need("mls-member-action-remove")
        need("mls-member-sent-not-shown")
        shot("w3-17", "c-same-person-menu-keeps-the-notice")
        back()
        gone("mls-member-menu")
        tap("mls-member-sent-not-shown")
        gone("mls-member-sent-not-shown")
        need("mls-member-menu-3", EVENT_WAIT)
        shot("w3-17", "d-refresh-read-once-notice-gone")
    }

    /** The membership check of a group not in the list fails: the members and invite screens show the failure with "Try again". */
    private fun w318() {
        openFixture("F3-17")
        openView("members")
        appears("mls-members-error", EVENT_WAIT)
        absent("mls-member-row")
        shot("w3-18", "a-members-check-failed-try-again")
        tap("mls-members-retry")
        appears("mls-members-error", EVENT_WAIT)
        shot("w3-18", "b-members-try-again-failed-again")
        back()
        openView("invites")
        appears("mls-invite-retry", EVENT_WAIT)
        absent("mls-invite-none")
        shot("w3-18", "c-invites-check-failed-not-no-links")
    }

    /** A group this account is not a member of, with no message in memory: the chat says why its body is empty. */
    private fun w319() {
        openFixture("F3-18")
        openView("chat")
        appears("mls-history-unavailable", EVENT_WAIT)
        appears("mls-readonly", EVENT_WAIT)
        shot("w3-19", "a-not-member-chat-line")
    }
}
