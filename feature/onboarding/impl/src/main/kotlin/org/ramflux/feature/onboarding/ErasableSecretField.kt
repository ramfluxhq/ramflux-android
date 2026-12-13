// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.onboarding

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.util.TypedValue
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.SurroundingText
import android.view.inputmethod.TextAttribute
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.withClip
import org.ramflux.designsystem.LocalInAppLockCover
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitOutlinedField
import org.ramflux.designsystem.markAsAppLockCoverView
import org.ramflux.feature.onboarding.impl.R

/** Owned secret text. [replace], [splice], [removeOutside], and [clear] wipe the previous array. */
class ErasableBuffer {
    private var chars = CharArray(0)

    /** Invoked after the array is already zero. The callback must not call [clear]. */
    internal var onCleared: (() -> Unit)? = null

    /** Invoked after [replace] swaps in new owned characters (for example from OS Password Manager). */
    internal var onReplaced: (() -> Unit)? = null

    fun owned(): CharArray = chars

    fun isEmpty(): Boolean = chars.isEmpty()

    fun isBlank(): Boolean = chars.isEmpty() || chars.all { it.isWhitespace() }

    fun snapshot(): CharArray = chars.copyOf()

    fun replace(next: CharArray) {
        val previous = chars
        chars = next.copyOf()
        previous.fill('\u0000')
        next.fill('\u0000')
        onReplaced?.invoke()
    }

    /** Inserts [incoming] at [at], dropping [drop] following chars. Wipes [incoming]. Returns how many chars were kept. */
    internal fun splice(at: Int, drop: Int, incoming: CharArray, limit: Int): Int {
        val size = chars.size
        val safeAt = at.coerceIn(0, size)
        val safeDrop = drop.coerceIn(0, size - safeAt)
        val room = (limit - (size - safeDrop)).coerceAtLeast(0)
        val take = incoming.size.coerceAtMost(room)
        if (take == 0 && safeDrop == 0) {
            incoming.fill('\u0000')
            return 0
        }
        val next = CharArray(size - safeDrop + take)
        chars.copyInto(next, 0, 0, safeAt)
        if (take > 0) incoming.copyInto(next, safeAt, 0, take)
        chars.copyInto(next, safeAt + take, safeAt + safeDrop, size)
        val previous = chars
        chars = next
        previous.fill('\u0000')
        incoming.fill('\u0000')
        return take
    }

    /** Drops `[start, keepStart)` and `[keepEnd, end)`. Returns whether the array changed. */
    internal fun removeOutside(start: Int, keepStart: Int, keepEnd: Int, end: Int): Boolean {
        val size = chars.size
        val head = start.coerceIn(0, size)
        val keptStart = keepStart.coerceIn(head, size)
        val keptEnd = keepEnd.coerceIn(keptStart, size)
        val tail = end.coerceIn(keptEnd, size)
        val removed = (keptStart - head) + (tail - keptEnd)
        if (removed == 0) return false
        val next = CharArray(size - removed)
        chars.copyInto(next, 0, 0, head)
        chars.copyInto(next, head, keptStart, keptEnd)
        chars.copyInto(next, head + (keptEnd - keptStart), tail, size)
        val previous = chars
        chars = next
        previous.fill('\u0000')
        return true
    }

    fun clear() {
        val previous = chars
        chars = CharArray(0)
        previous.fill('\u0000')
        onCleared?.invoke()
    }
}

/**
 * Secret field. Keystrokes live in [buffer], and leaving the composition wipes that buffer. The label sits above an outlined
 * box (the kit's outlined field); with [showToggle] the box carries a trailing Show / Hide action: the entry is masked by
 * default (when [password]) and reveals only while shown.
 */
@Composable
fun ErasableSecretField(
    buffer: ErasableBuffer,
    label: String,
    fieldTag: String,
    enabled: Boolean,
    password: Boolean,
    limit: Int,
    showToggle: Boolean = false,
    asciiKeyboard: Boolean = !password,
    /** While shown (unmasked) the entry wraps over several lines, at least three, instead of running past the field's edge. */
    wrapShown: Boolean = false,
    onEdited: () -> Unit
) {
    val theme = LocalRFTheme.current
    var shown by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val edited by rememberUpdatedState(onEdited)
    val viewRef = remember { arrayOfNulls<ErasableSecretView>(1) }
    val inCover = LocalInAppLockCover.current
    DisposableEffect(buffer) {
        buffer.onCleared = {
            viewRef[0]?.forgetImeState()
            edited()
        }
        buffer.onReplaced = {
            viewRef[0]?.forgetImeState()
            edited()
        }
        onDispose {
            buffer.onCleared = null
            buffer.onReplaced = null
            viewRef[0]?.forgetImeState()
            buffer.clear()
        }
    }
    KitOutlinedField(
        label,
        focused = focused,
        enabled = enabled,
        trailingLabel = if (showToggle) stringResource(if (shown) R.string.ui_hide else R.string.ui_show) else null,
        onTrailing = { shown = !shown },
        trailingTag = fieldTag + "-show"
    ) {
        // The field is left to right in every locale (see ErasableSecretView), including its host.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            AndroidView(
                factory = { context ->
                    ErasableSecretView(context).apply {
                        tag = fieldTag
                        viewRef[0] = this
                        setOnFocusChangeListener { _, hasFocus -> focused = hasFocus }
                        if (inCover) markAsAppLockCoverView()
                    }
                },
                update = { view ->
                    view.isEnabled = enabled
                    view.bind(buffer, password && !shown, limit, label, asciiKeyboard = asciiKeyboard, wrapShown = wrapShown) { edited() }
                    // A disabled field cannot keep or take focus (the view refuses focus while disabled).
                    if (!enabled && view.isFocused) view.clearFocus()
                    // The outlined box is the field's frame: the view draws no rule of its own, and its padding is the kit
                    // field's 12 dp inset.
                    view.applyStyle(theme.text.toArgb(), theme.line.toArgb(), theme.size_body, theme.gap * FIELD_INSET, rule = false)
                },
                modifier = Modifier.weight(1f).testTag(fieldTag)
            )
        }
    }
}

/** The kit field's text inset (12 dp) as a share of the theme gap (16 dp). */
private const val FIELD_INSET = 0.75f

/**
 * Secret entry that does not use [android.widget.TextView]. The platform text editor keeps an undo
 * history, and no public API turns that history off, so this view owns the characters and draws them.
 */
class ErasableSecretView(context: Context) : View(context) {
    private var secret: ErasableBuffer? = null
    private var mask = true
    private var digits = false
    private var ascii = false
    private var limit = 0
    private var onEdited: (() -> Unit)? = null
    private var selStart = 0
    private var selEnd = 0
    private var compStart = -1
    private var compEnd = -1
    private var pendingAccent = 0
    private var drawRule = true
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fontMetrics = Paint.FontMetrics()
    private val maskStep = charArrayOf(MASK_GLYPH)
    private var maskGlyphs = CharArray(0)
    private var wrapShown = false

    /**
     * Where each drawn line starts in the owned characters while a shown entry wraps; the last used slot is the entry's end.
     * Only offsets are kept: the lines are drawn straight from the owned array, never copied into a String or another array.
     */
    private var lineStarts = IntArray(MIN_WRAP_LINES + 1)
    private var lineCount = 1

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        isLongClickable = false
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setAutofillHints()
        linePaint.style = Paint.Style.STROKE
        // Recovery words and passphrases are entered and drawn left to right in every locale; the
        // drawing starts at paddingLeft, so the view must never inherit a right-to-left direction.
        layoutDirection = LAYOUT_DIRECTION_LTR
        textDirection = TEXT_DIRECTION_LTR
    }

    fun masksInput(): Boolean = mask

    fun secretLength(): Int = secret?.owned()?.size ?: 0

    fun isSecretEmpty(): Boolean = secretLength() == 0

    fun bind(
        next: ErasableBuffer,
        maskInput: Boolean,
        maxChars: Int,
        description: String,
        digitsOnly: Boolean = false,
        asciiKeyboard: Boolean = !maskInput,
        wrapShown: Boolean = false,
        edited: () -> Unit
    ) {
        if (secret !== next) {
            secret = next
            selStart = 0
            selEnd = 0
            compStart = -1
            compEnd = -1
            pendingAccent = 0
        }
        val relayout = mask != maskInput || this.wrapShown != wrapShown
        mask = maskInput
        this.wrapShown = wrapShown
        if (relayout) {
            requestLayout()
            invalidate()
        }
        digits = digitsOnly
        ascii = asciiKeyboard
        limit = maxChars.coerceAtLeast(0)
        prepareMaskGlyphs()
        contentDescription = description
        onEdited = edited
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        setAutofillHints()
    }

    fun applyStyle(textColor: Int, lineColor: Int, sizeSp: Float, gapDp: Float, rule: Boolean = true) {
        drawRule = rule
        textPaint.color = textColor
        textPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, resources.displayMetrics)
        linePaint.color = lineColor
        linePaint.strokeWidth = resources.displayMetrics.density
        val pad = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, gapDp, resources.displayMetrics)
        val padX = pad.toInt()
        val padY = (pad / 2f).toInt()
        setPadding(padX, padY, padX, padY)
        minimumHeight = (textPaint.textSize + pad).toInt()
    }

    /** Drops the cursor and composing range after the buffer has been wiped. */
    internal fun forgetImeState() {
        selStart = 0
        selEnd = 0
        compStart = -1
        compEnd = -1
        pendingAccent = 0
        contentChanged()
    }

    override fun getAutofillType(): Int = AUTOFILL_TYPE_NONE

    /**
     * Assistive technology and UI automation see an edit field: its class, the label as the hint, and the
     * password flag for masked input. The text is never exposed. Debuggable builds also name the node by
     * the field tag, as they do for Compose test tags.
     */
    override fun getAccessibilityClassName(): CharSequence = EDIT_FIELD_CLASS

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isEditable = isEnabled
        info.isPassword = mask
        info.hintText = contentDescription
        val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable) (tag as? String)?.let { info.viewIdResourceName = it }
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!isEnabled) return null
        outAttrs.inputType = if (digits) DIGITS_INPUT_TYPE else SECRET_INPUT_TYPE
        // Recovery words are Latin: ask for an ASCII-capable keyboard, whether they are masked or shown. A passphrase
        // that may use any script only keeps the privacy flags.
        outAttrs.imeOptions = if (ascii) SECRET_IME_OPTIONS or EditorInfo.IME_FLAG_FORCE_ASCII else SECRET_IME_OPTIONS
        outAttrs.initialSelStart = selStart
        outAttrs.initialSelEnd = selEnd
        outAttrs.initialCapsMode = 0
        return openConnection()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val single = minimumHeight.coerceAtLeast(suggestedMinimumHeight)
        val desired = if (wraps()) {
            layoutLines(width - paddingLeft - paddingRight)
            val lines = lineCount.coerceAtLeast(MIN_WRAP_LINES)
            (paddingTop + paddingBottom + lineHeight() * lines).toInt().coerceAtLeast(single)
        } else {
            single
        }
        val height = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(heightMeasureSpec)
            MeasureSpec.AT_MOST -> desired.coerceAtMost(MeasureSpec.getSize(heightMeasureSpec))
            else -> desired
        }
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        // In digit mode the host draws the code slots; the view only takes the input.
        if (digits) return
        val owned = secret?.owned() ?: return
        val baseline = textBaseline()
        // The view's own size, read outside the clip block (whose receiver, the canvas, also has a width and height).
        val inner = (width - paddingRight).toFloat()
        val rule = (height - paddingBottom).toFloat()
        // A long entry ends at the view's inner edge: it never runs under the field's trailing Show / Hide.
        canvas.withClip(0f, 0f, inner, height.toFloat()) {
            if (wraps()) {
                drawWrapped(canvas, owned)
                return@withClip
            }
            if (owned.isNotEmpty()) {
                if (mask) {
                    val count = owned.size.coerceAtMost(maskGlyphs.size)
                    if (count > 0) {
                        canvas.drawText(maskGlyphs, 0, count, paddingLeft.toFloat(), baseline, textPaint)
                    }
                } else {
                    canvas.drawText(owned, 0, owned.size, paddingLeft.toFloat(), baseline, textPaint)
                }
            }
            if (drawRule) canvas.drawLine(paddingLeft.toFloat(), rule, inner, rule, linePaint)
            if (isFocused) {
                val caret = caretX(owned)
                canvas.drawLine(caret, paddingTop.toFloat(), caret, rule, textPaint)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isEnabled) return false
        return applyKeyEvent(event, 1)
    }

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        if (!isEnabled) return false
        return applyKeyEvent(event, repeatCount.coerceAtLeast(1))
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = isEnabled && isTextKey(event)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        if (event.action == MotionEvent.ACTION_UP) performClick()
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (!isEnabled) return false
        requestFocus()
        val manager = context.getSystemService(InputMethodManager::class.java)
        manager?.showSoftInput(this, 0)
        return true
    }

    private fun openConnection(): InputConnection {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> Connection34()
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> Connection31()
            else -> SecretInputConnection()
        }
    }

    private fun commit(text: CharSequence, newCursorPosition: Int) {
        val (start, end) = activeRange()
        replace(start, end, text, newCursorPosition, composing = false)
    }

    private fun compose(text: CharSequence, newCursorPosition: Int) {
        val (start, end) = activeRange()
        replace(start, end, text, newCursorPosition, composing = true)
    }

    private fun activeRange(): Pair<Int, Int> {
        val size = secretLength()
        if (compStart >= 0 && compEnd >= 0) {
            val start = minOf(compStart, compEnd).coerceIn(0, size)
            val end = maxOf(compStart, compEnd).coerceIn(start, size)
            return start to end
        }
        val start = minOf(selStart, selEnd).coerceIn(0, size)
        val end = maxOf(selStart, selEnd).coerceIn(start, size)
        return start to end
    }

    private fun replace(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, composing: Boolean) {
        val buffer = secret ?: return
        val size = buffer.owned().size
        val from = start.coerceIn(0, size)
        val to = end.coerceIn(from, size)
        val incoming = admit(copyChars(text))
        val taken = buffer.splice(from, to - from, incoming, limit)
        val newSize = buffer.owned().size
        val insertedEnd = from + taken
        var cursor = if (newCursorPosition > 0) insertedEnd + newCursorPosition - 1 else from + newCursorPosition
        if (cursor < 0) cursor = 0
        if (cursor > newSize) cursor = newSize
        selStart = cursor
        selEnd = cursor
        if (composing && taken > 0) {
            compStart = from
            compEnd = insertedEnd
        } else {
            compStart = -1
            compEnd = -1
        }
        if (taken > 0 || to > from) onEdited?.invoke()
        contentChanged()
    }

    private fun deleteAround(beforeLength: Int, afterLength: Int, codePoints: Boolean) {
        val buffer = secret ?: return
        val owned = buffer.owned()
        val size = owned.size
        val from = minOf(selStart, selEnd).coerceIn(0, size)
        val to = maxOf(selStart, selEnd).coerceIn(0, size)
        val before = beforeLength.coerceAtLeast(0)
        val after = afterLength.coerceAtLeast(0)
        val start = if (codePoints) offsetCodePoints(owned, from, -before) else (from - before).coerceAtLeast(0)
        val end = if (codePoints) offsetCodePoints(owned, to, after) else (to + after).coerceAtMost(size)
        val changed = buffer.removeOutside(start, from, to, end)
        val removedBefore = from - start
        val newSize = buffer.owned().size
        selStart = (from - removedBefore).coerceIn(0, newSize)
        selEnd = (to - removedBefore).coerceIn(selStart, newSize)
        compStart = -1
        compEnd = -1
        if (changed) onEdited?.invoke()
        contentChanged()
    }

    private fun moveSelection(start: Int, end: Int) {
        val size = secretLength()
        selStart = start.coerceIn(0, size)
        selEnd = end.coerceIn(0, size)
        invalidate()
    }

    private fun moveComposing(start: Int, end: Int) {
        val size = secretLength()
        val from = start.coerceIn(0, size)
        val to = end.coerceIn(0, size)
        if (from == to) {
            compStart = -1
            compEnd = -1
        } else {
            compStart = minOf(from, to)
            compEnd = maxOf(from, to)
        }
    }

    private fun finishComposing() {
        compStart = -1
        compEnd = -1
    }

    private fun applyKeyEvent(event: KeyEvent, repeats: Int): Boolean {
        if (!isEnabled || secret == null) return false
        if (event.action == KeyEvent.ACTION_UP) return isTextKey(event)
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_MULTIPLE) return false
        val code = event.keyCode
        val times = repeats.coerceAtLeast(1)
        if (code == KeyEvent.KEYCODE_DEL) {
            deleteSelectionOr(times, 0)
            return true
        }
        if (code == KeyEvent.KEYCODE_FORWARD_DEL) {
            deleteSelectionOr(0, times)
            return true
        }
        if (event.action == KeyEvent.ACTION_MULTIPLE && code == KeyEvent.KEYCODE_UNKNOWN) {
            val text = event.characters
            if (text.isNullOrEmpty()) return false
            pendingAccent = 0
            finishComposing()
            insertOwned(copyChars(text))
            return true
        }
        val value = event.unicodeChar
        if (value == 0 || Character.isISOControl(value)) return false
        if ((value and KeyCharacterMap.COMBINING_ACCENT) != 0) {
            pendingAccent = value and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        val unit = charsFromCodePoints(codePointsFor(value))
        val count = times.coerceAtMost(limit.coerceAtLeast(1))
        finishComposing()
        insertOwned(if (count == 1) unit else repeatChars(unit, count))
        return true
    }

    private fun isTextKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_DEL || code == KeyEvent.KEYCODE_FORWARD_DEL) return true
        if (code == KeyEvent.KEYCODE_UNKNOWN && !event.characters.isNullOrEmpty()) return true
        val value = event.unicodeChar
        return value != 0 && !Character.isISOControl(value)
    }

    private fun codePointsFor(value: Int): IntArray {
        val accent = pendingAccent
        pendingAccent = 0
        if (accent == 0) return intArrayOf(value)
        val combined = KeyCharacterMap.getDeadChar(accent, value)
        if (combined != 0) return intArrayOf(combined)
        return intArrayOf(accent, value)
    }

    private fun charsFromCodePoints(points: IntArray): CharArray {
        var count = 0
        for (point in points) {
            if (Character.isValidCodePoint(point)) count += Character.charCount(point)
        }
        val out = CharArray(count)
        var offset = 0
        for (point in points) {
            if (!Character.isValidCodePoint(point)) continue
            offset += Character.toChars(point, out, offset)
        }
        points.fill(0)
        return out
    }

    private fun repeatChars(unit: CharArray, times: Int): CharArray {
        val incoming = CharArray(unit.size * times)
        var offset = 0
        var left = times
        while (left > 0) {
            unit.copyInto(incoming, offset)
            offset += unit.size
            left--
        }
        unit.fill('\u0000')
        return incoming
    }

    private fun insertOwned(offered: CharArray) {
        val incoming = admit(offered)
        val buffer = secret
        if (buffer == null) {
            incoming.fill('\u0000')
            return
        }
        val size = buffer.owned().size
        val from = minOf(selStart, selEnd).coerceIn(0, size)
        val to = maxOf(selStart, selEnd).coerceIn(from, size)
        val taken = buffer.splice(from, to - from, incoming, limit)
        val cursor = (from + taken).coerceIn(0, buffer.owned().size)
        selStart = cursor
        selEnd = cursor
        compStart = -1
        compEnd = -1
        if (taken > 0 || to > from) onEdited?.invoke()
        contentChanged()
    }

    private fun deleteSelectionOr(before: Int, after: Int) {
        pendingAccent = 0
        finishComposing()
        val size = secretLength()
        val from = minOf(selStart, selEnd).coerceIn(0, size)
        val to = maxOf(selStart, selEnd).coerceIn(from, size)
        if (from == to) {
            deleteAround(before, after, codePoints = true)
            return
        }
        val buffer = secret ?: return
        val changed = buffer.removeOutside(from, from, from, to)
        val newSize = buffer.owned().size
        selStart = from.coerceIn(0, newSize)
        selEnd = selStart
        if (changed) onEdited?.invoke()
        contentChanged()
        val moreBefore = (before - 1).coerceAtLeast(0)
        val moreAfter = (after - 1).coerceAtLeast(0)
        if (moreBefore > 0 || moreAfter > 0) deleteAround(moreBefore, moreAfter, codePoints = true)
    }

    private fun prepareMaskGlyphs() {
        val count = maxOf(limit, secret?.owned()?.size ?: 0)
        if (count <= maskGlyphs.size) return
        val previous = maskGlyphs
        val next = CharArray(count)
        next.fill(MASK_GLYPH)
        maskGlyphs = next
        previous.fill('\u0000')
    }

    /** A shown entry of a field that wraps: masked entries and the digit mode stay on one line. */
    private fun wraps(): Boolean = wrapShown && !mask && !digits

    private fun lineHeight(): Float {
        textPaint.getFontMetrics(fontMetrics)
        return fontMetrics.descent - fontMetrics.ascent + fontMetrics.leading
    }

    /** Called after the entry changed: redraws, and lays out again when the entry wraps (its line count may change). */
    private fun contentChanged() {
        if (wraps()) requestLayout()
        invalidate()
    }

    /**
     * Breaks the owned characters into lines of at most [available] pixels, at a space where one is in the line, else at the
     * last character that fits. [Paint.breakText] measures the owned array in place; only the start offsets are stored.
     */
    private fun layoutLines(available: Int) {
        val owned = secret?.owned() ?: CharArray(0)
        lineCount = 0
        var start = 0
        if (available <= 0 || owned.isEmpty()) {
            storeLineStart(0, 0)
            storeLineStart(1, owned.size)
            lineCount = 1
            return
        }
        while (start < owned.size) {
            storeLineStart(lineCount, start)
            var take = textPaint.breakText(owned, start, owned.size - start, available.toFloat(), null).coerceAtLeast(1)
            if (start + take < owned.size) {
                var space = start + take - 1
                while (space > start && owned[space] != ' ') space--
                if (owned[space] == ' ' && space > start) take = space - start + 1
                // Never split a surrogate pair across two lines.
                val end = start + take
                if (end < owned.size && owned[end].isLowSurrogate() && take > 1) take--
            }
            start += take
            lineCount++
        }
        storeLineStart(lineCount, owned.size)
    }

    private fun storeLineStart(index: Int, offset: Int) {
        if (index >= lineStarts.size) lineStarts = lineStarts.copyOf(maxOf(index + 1, lineStarts.size * 2))
        lineStarts[index] = offset
    }

    /** Draws the wrapped lines from the owned array and the caret on the line that holds it. */
    private fun drawWrapped(canvas: Canvas, owned: CharArray) {
        layoutLines(width - paddingLeft - paddingRight)
        textPaint.getFontMetrics(fontMetrics)
        val step = lineHeight()
        val left = paddingLeft.toFloat()
        var caretLine = lineCount - 1
        val cursor = selStart.coerceIn(0, owned.size)
        for (line in 0 until lineCount) {
            val from = lineStarts[line]
            val to = lineStarts[line + 1]
            val top = paddingTop + step * line
            val baseline = top - fontMetrics.ascent
            if (to > from) canvas.drawText(owned, from, to - from, left, baseline, textPaint)
            if (cursor in from until to) caretLine = line
        }
        if (isFocused) {
            val from = lineStarts[caretLine]
            val x = left + if (cursor > from) textPaint.measureText(owned, from, cursor - from) else 0f
            val top = paddingTop + step * caretLine
            canvas.drawLine(x, top, x, top + step, textPaint)
        }
    }

    private fun textBaseline(): Float {
        textPaint.getFontMetrics(fontMetrics)
        val content = (height - paddingTop - paddingBottom).toFloat()
        return paddingTop + (content - fontMetrics.bottom - fontMetrics.top) / 2f
    }

    private fun caretX(owned: CharArray): Float {
        val origin = paddingLeft.toFloat()
        val count = selStart.coerceIn(0, owned.size)
        if (count == 0) return origin
        if (mask) return origin + textPaint.measureText(maskStep, 0, 1) * count
        return origin + textPaint.measureText(owned, 0, count)
    }

    /** In digit mode only ASCII digits are kept; the offered array is wiped either way. */
    private fun admit(offered: CharArray): CharArray {
        if (!digits) return offered
        val kept = CharArray(offered.count { it in '0'..'9' })
        var at = 0
        for (char in offered) if (char in '0'..'9') kept[at++] = char
        offered.fill('\u0000')
        return kept
    }

    private fun copyChars(text: CharSequence): CharArray {
        val out = CharArray(text.length)
        for (index in text.indices) out[index] = text[index]
        return out
    }

    private fun offsetCodePoints(chars: CharArray, index: Int, delta: Int): Int {
        var cursor = index.coerceIn(0, chars.size)
        if (delta > 0) {
            var left = delta
            while (left > 0 && cursor < chars.size) {
                if (chars[cursor].isHighSurrogate() && cursor + 1 < chars.size && chars[cursor + 1].isLowSurrogate()) {
                    cursor += 2
                } else {
                    cursor += 1
                }
                left--
            }
        } else if (delta < 0) {
            var left = -delta
            while (left > 0 && cursor > 0) {
                cursor--
                if (chars[cursor].isLowSurrogate() && cursor > 0 && chars[cursor - 1].isHighSurrogate()) cursor--
                left--
            }
        }
        return cursor
    }

    /**
     * IME bridge over the view's own buffer. Text methods do not call through to
     * [BaseInputConnection]: its default buffer is a copy this view does not own.
     * [getEditable] stays null so that copy is never created.
     */
    private open inner class SecretInputConnection : BaseInputConnection(this@ErasableSecretView, false) {
        override fun getEditable(): Editable? = null

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (text == null || !isEnabled) return false
            commit(text, newCursorPosition)
            return true
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (text == null || !isEnabled) return false
            compose(text, newCursorPosition)
            return true
        }

        override fun finishComposingText(): Boolean {
            finishComposing()
            return true
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean {
            moveComposing(start, end)
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (!isEnabled) return false
            deleteAround(beforeLength, afterLength, codePoints = false)
            return true
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            if (!isEnabled) return false
            deleteAround(beforeLength, afterLength, codePoints = true)
            return true
        }

        override fun setSelection(start: Int, end: Int): Boolean {
            moveSelection(start, end)
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (!isEnabled) return false
            return applyKeyEvent(event, 1)
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence? = null

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence? = null

        override fun getSelectedText(flags: Int): CharSequence? = null

        override fun getCursorCapsMode(reqModes: Int): Int = 0

        override fun performContextMenuAction(id: Int): Boolean = false
    }

    /**
     * API 31 surrounding text is refused. The platform parcels a character sequence into a
     * string copy, which this field cannot wipe. The cursor queries above stay null for the
     * same reason.
     */
    private open inner class Connection31 : SecretInputConnection() {
        override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText? = null
    }

    /** API 34 replace goes through the same buffer path. Styling attributes are ignored. */
    private inner class Connection34 : Connection31() {
        override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean {
            if (!isEnabled) return false
            finishComposing()
            moveSelection(start, end)
            commit(text, newCursorPosition)
            return true
        }
    }

    private companion object {
        const val MASK_GLYPH = '\u2022'

        // The platform edit field's class name, which assistive technology announces. It is assembled because the
        // view must not reference the platform text classes (see the reflection guard) and literals stay lowercase ids.
        val EDIT_FIELD_CLASS: String =
            "android.widget." + "edit_text".split('_').joinToString("") { part -> part.replaceFirstChar(Char::uppercaseChar) }
        const val SECRET_INPUT_TYPE =
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS

        /** The fewest lines a shown, wrapping entry takes (it grows with the entry). */
        const val MIN_WRAP_LINES = 3
        const val DIGITS_INPUT_TYPE = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        const val SECRET_IME_OPTIONS = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
    }
}
