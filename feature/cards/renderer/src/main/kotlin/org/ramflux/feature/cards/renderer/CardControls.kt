// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.cards.renderer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.ramflux.data.cards.CardEvent
import org.ramflux.data.cards.CardNode
import org.ramflux.designsystem.AppLockGatedWindow
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitCheckbox
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitSearchField
import org.ramflux.designsystem.kit.KitSwitch
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.KitTextField
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.kit.shapeOf

/** The text of a Button: its first Text child. */
private fun buttonLabel(node: CardNode, ctx: CardContext): String =
    node.children.firstNotNullOfOrNull { child -> ctx.tree.nodes[child]?.attrs?.str("text") }.orEmpty().let { trusted(it) }

/** Maps a Button `variant` (`primary`, `borderless`, `danger`, `default`) to [KitButtonKind]. */
internal fun buttonKindForVariant(variant: String?): KitButtonKind = when (variant) {
    "primary" -> KitButtonKind.Primary
    "borderless" -> KitButtonKind.Text
    "danger" -> KitButtonKind.Destructive
    else -> KitButtonKind.Secondary
}

/** Button (spec 4.9): activation is one event; the submit is the host's next call after `pending_submit`. */
@Composable
internal fun CardButton(node: CardNode, ctx: CardContext) {
    val kind = buttonKindForVariant(node.attrs.str("variant"))
    val enabled = ctx.live && node.attrs.bool("disabled") != true
    val busy = ctx.submitting && ctx.pressed.value == node.key
    val label = if (busy) stringResource(R.string.card_submitting) else buttonLabel(node, ctx)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        KitButton(
            label = label,
            onClick = {
                ctx.pressed.value = node.key
                ctx.event(node.key, CardEvent.Activate)
            },
            kind = kind,
            enabled = enabled,
            loading = busy
        )
        node.attrs.firstError()?.let { KitMeta(it) }
    }
}

/** Changes each time an event of the control at [key] came back stale or never reached the runtime; 0 when none did. */
internal fun staleSeqOf(ctx: CardContext, key: String): Long = if (ctx.input.staleKey == key) ctx.input.staleSeq else 0L

/** TextField (spec 4.10): the shown value is kept while typing; each change is one `input` event. */
@Composable
internal fun CardTextField(node: CardNode, ctx: CardContext) {
    val key = node.key
    val treeValue = node.attrs.str("value").orEmpty()
    val staleSeq = staleSeqOf(ctx, key)
    val staleHere = staleSeq > 0
    var draft by remember(key, staleSeq) { mutableStateOf(treeValue) }
    // An echo of a value this field sent is the own change coming back: the visible text stays as typed.
    val sent = remember(key, staleSeq) { UnechoedValues() }
    LaunchedEffect(treeValue) {
        if (sent.onTreeValue(treeValue)) draft = treeValue
    }
    var focused by remember(key) { mutableStateOf(false) }
    var touched by remember(key) { mutableStateOf(false) }
    val enabled = ctx.live && node.attrs.bool("disabled") != true
    val variant = node.attrs.str("variant")
    val number = variant == "number"
    val longText = variant == "longText"
    val placeholder = node.attrs.str("placeholder")?.let(::trusted).orEmpty()
    val error = when {
        staleHere -> stringResource(R.string.card_stale_value)
        else -> node.attrs.firstError()
    }
    KitTextField(
        value = draft,
        onValue = { value ->
            if (enabled) {
                draft = value
                sent.sent(value)
                ctx.event(key, CardEvent.Input(fieldValue(value, number)))
            }
        },
        label = trusted(node.attrs.str("label").orEmpty()),
        modifier = Modifier.fillMaxWidth().onFocusChanged { state ->
            if (focused && !state.hasFocus) touched = true
            focused = state.hasFocus
        },
        placeholder = placeholder,
        error = error?.takeIf { touched || staleHere },
        enabled = enabled,
        singleLine = !longText,
        minLines = if (longText) LONG_TEXT_MIN_LINES else 1,
        keyboardType = if (number) KeyboardType.Decimal else null
    )
}

/**
 * Values a text field sent that the tree has not echoed yet, oldest first. Echoes that never come (the card was
 * suspended) are bounded by [limit], so the list cannot grow without bound.
 */
internal class UnechoedValues(private val limit: Int = 64) {
    private val values = ArrayList<String>()

    fun sent(value: String) {
        values.add(value)
        if (values.size > limit) values.removeAt(0)
    }

    /** True when [treeValue] replaces the visible text: it is not an echo of a value sent here. */
    fun onTreeValue(treeValue: String): Boolean {
        val echo = values.indexOf(treeValue)
        if (echo >= 0) {
            values.subList(0, echo + 1).clear()
            return false
        }
        values.clear()
        return true
    }
}

private fun fieldValue(value: String, number: Boolean): JsonPrimitive {
    if (!number) return JsonPrimitive(value)
    value.toLongOrNull()?.let { return JsonPrimitive(it) }
    value.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return JsonPrimitive(it) }
    return JsonPrimitive(value)
}

/** True when a CheckBox node requests the `toggle` switch presentation. */
internal fun isToggleCheckBox(variant: String?): Boolean = variant == "toggle"

/** CheckBox (spec 4.11): checkbox or toggle switch; the state is sent as a boolean `input`. */
@Composable
internal fun CardCheckBox(node: CardNode, ctx: CardContext) {
    val theme = LocalRFTheme.current
    val key = node.key
    val treeChecked = node.attrs.bool("value") == true
    val staleSeq = staleSeqOf(ctx, key)
    var checked by remember(key, treeChecked, staleSeq) { mutableStateOf(treeChecked) }
    val enabled = ctx.live && node.attrs.bool("disabled") != true
    val label = trusted(node.attrs.str("label").orEmpty())
    val toggle = isToggleCheckBox(node.attrs.str("variant"))
    val onToggle: (Boolean) -> Unit = { value ->
        if (enabled) {
            checked = value
            ctx.event(key, CardEvent.Input(JsonPrimitive(value)))
        }
    }
    Column(Modifier.fillMaxWidth()) {
        if (toggle) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (label.isNotEmpty()) {
                    KitText(
                        label,
                        Modifier.weight(1f),
                        style = kitStyle(theme.size_body, FontWeight.Normal, theme.text, 1.448f)
                    )
                }
                KitSwitch(
                    checked = checked,
                    onChecked = onToggle,
                    enabled = enabled,
                    label = label
                )
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                KitCheckbox(
                    checked = checked,
                    onChecked = onToggle,
                    enabled = enabled,
                    label = label
                )
                if (label.isNotEmpty()) {
                    KitText(
                        label,
                        Modifier.weight(1f),
                        style = kitStyle(theme.size_body, FontWeight.Normal, theme.text, 1.448f)
                    )
                }
            }
        }
        node.attrs.firstError()?.let { KitMeta(it) }
    }
}

/** ChoicePicker (spec 4.12): checkbox rows, radio rows (mutually exclusive) or chips. The value is sent as the same JSON shape. */
@Composable
internal fun CardChoicePicker(node: CardNode, ctx: CardContext) {
    val theme = LocalRFTheme.current
    val key = node.key
    val options = node.attrs.arr("options")?.mapNotNull { it as? JsonObject }.orEmpty()
    val exclusive = node.attrs.str("variant") == "mutuallyExclusive"
    val treeValues = selectedValues(node.attrs["value"])
    val staleSeq = staleSeqOf(ctx, key)
    var selected by remember(key, treeValues, staleSeq) { mutableStateOf(treeValues) }
    val enabled = ctx.live && node.attrs.bool("disabled") != true
    val filterable = node.attrs.bool("filterable") == true || options.size > CHOICE_FILTER_THRESHOLD
    var filterQuery by remember(key) { mutableStateOf("") }
    val visibleOptions = remember(options, filterQuery) {
        val q = filterQuery.trim()
        if (q.isEmpty()) {
            options
        } else {
            options.filter { opt ->
                opt.str("label").orEmpty().contains(q, ignoreCase = true) ||
                    opt.str("description").orEmpty().contains(q, ignoreCase = true)
            }
        }
    }
    fun choose(value: String) {
        if (!enabled) return
        val next = when {
            exclusive -> setOf(value)
            value in selected -> selected - value
            else -> selected + value
        }
        selected = next
        val ordered = options.mapNotNull { it.str("value") }.filter { it in next }
        val payload: JsonElement = if (exclusive) {
            JsonPrimitive(
                ordered.firstOrNull().orEmpty()
            )
        } else {
            JsonArray(ordered.map { JsonPrimitive(it) })
        }
        ctx.event(key, CardEvent.Input(payload))
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        node.attrs.str(
            "label"
        )?.let { KitText(trusted(it), style = kitStyle(theme.size_secondary, FontWeight.SemiBold, theme.secondary, 1.448f)) }
        if (filterable) {
            KitSearchField(
                value = filterQuery,
                onValue = { filterQuery = it },
                placeholder = stringResource(R.string.card_choice_filter_placeholder),
                enabled = enabled
            )
        }
        if (node.attrs.str("displayStyle") == "chips") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                visibleOptions.forEach { option ->
                    val value = option.str("value").orEmpty()
                    val optVariant = choiceOptionVariant(option.str("variant"))
                    val labelColor = when (optVariant) {
                        ChoiceOptionVariant.Danger -> theme.danger
                        ChoiceOptionVariant.Primary -> theme.primary
                        ChoiceOptionVariant.Default -> theme.text
                    }
                    val labelWeight = when (optVariant) {
                        ChoiceOptionVariant.Primary -> FontWeight.SemiBold
                        ChoiceOptionVariant.Danger -> FontWeight.Medium
                        ChoiceOptionVariant.Default -> FontWeight.Normal
                    }
                    val desc = option.str("description")?.let(::trusted)?.takeIf { it.isNotEmpty() }
                    FilterChip(
                        selected = value in selected,
                        onClick = { choose(value) },
                        enabled = enabled,
                        label = {
                            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text(
                                    trusted(option.str("label").orEmpty()),
                                    color = labelColor,
                                    fontWeight = labelWeight
                                )
                                if (desc != null) {
                                    KitMeta(desc)
                                }
                            }
                        }
                    )
                }
            }
        } else {
            visibleOptions.forEach { option ->
                val value = option.str("value").orEmpty()
                val on = value in selected
                val optVariant = choiceOptionVariant(option.str("variant"))
                val labelColor = when (optVariant) {
                    ChoiceOptionVariant.Danger -> theme.danger
                    ChoiceOptionVariant.Primary -> theme.primary
                    ChoiceOptionVariant.Default -> theme.text
                }
                val labelWeight = when (optVariant) {
                    ChoiceOptionVariant.Primary -> FontWeight.SemiBold
                    ChoiceOptionVariant.Danger -> FontWeight.Medium
                    ChoiceOptionVariant.Default -> FontWeight.Normal
                }
                val desc = option.str("description")?.let(::trusted)?.takeIf { it.isNotEmpty() }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 36.dp)
                        .clickable(enabled = enabled, role = if (exclusive) Role.RadioButton else Role.Checkbox) { choose(value) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (exclusive) {
                        RadioButton(
                            selected = on,
                            onClick = null,
                            enabled = enabled
                        )
                    } else {
                        Checkbox(checked = on, onCheckedChange = null, enabled = enabled)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        KitText(
                            trusted(option.str("label").orEmpty()),
                            style = kitStyle(theme.size_body, labelWeight, labelColor, 1.448f)
                        )
                        if (desc != null) {
                            KitText(
                                desc,
                                style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, 1.35f)
                            )
                        }
                    }
                }
            }
        }
        node.attrs.firstError()?.let { KitMeta(it) }
    }
}

/** Display hint for one ChoicePicker option (`default`, `primary`, `danger`). */
internal enum class ChoiceOptionVariant { Default, Primary, Danger }

internal fun choiceOptionVariant(variant: String?): ChoiceOptionVariant = when (variant) {
    "primary" -> ChoiceOptionVariant.Primary
    "danger" -> ChoiceOptionVariant.Danger
    else -> ChoiceOptionVariant.Default
}

/** The selected values of a ChoicePicker value: an array (multiple) or one string (mutually exclusive). */
private fun selectedValues(value: JsonElement?): Set<String> = when (value) {
    is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.toSet()
    is JsonPrimitive -> value.takeIf { it.isString }?.content?.let { setOf(it) }.orEmpty()
    else -> emptySet()
}

/**
 * Slider (spec 4.13): the thumb moves locally; the final value is sent once on release. The runtime takes a whole number
 * inside the node's bounds, so the released value is rounded and kept between the first and the last whole number.
 */
@Composable
internal fun CardSlider(node: CardNode, ctx: CardContext) {
    val theme = LocalRFTheme.current
    val key = node.key
    val min = node.attrs.num("min") ?: 0.0
    val rawMax = node.attrs.num("max") ?: 100.0
    val whole = sliderWholeBounds(min, rawMax)
    val range = sliderRange(min, rawMax, node.attrs.num("value") ?: min)
    val treeValue = range?.third ?: 0f
    val staleSeq = staleSeqOf(ctx, key)
    var draft by remember(key, treeValue, staleSeq) { mutableFloatStateOf(treeValue) }
    // Untrusted bounds may hold no whole number (min 0.2, max 0.8) or overflow a Float: nothing can be sent, the slider is disabled.
    val enabled = ctx.live && node.attrs.bool("disabled") != true && whole != null && range != null
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            KitText(
                trusted(node.attrs.str("label").orEmpty()),
                Modifier.weight(1f),
                style = kitStyle(theme.size_secondary, FontWeight.SemiBold, theme.secondary, 1.448f)
            )
            KitMeta(formatNumber(draft.toDouble(), 1.0, ctx.format, null))
        }
        Slider(
            value = draft,
            onValueChange = { if (enabled) draft = it },
            onValueChangeFinished = {
                if (enabled && whole != null) ctx.event(key, CardEvent.Input(JsonPrimitive(draft.roundToLong().coerceIn(whole))))
            },
            valueRange = range?.let { it.first..it.second } ?: 0f..1f,
            enabled = enabled
        )
        node.attrs.firstError()?.let { KitMeta(it) }
    }
}

/**
 * The Float range and the clamped value a Slider draws, or null when a bound or the value is not finite as a Float
 * (1e39 overflows to infinity and would crash the layout) or min is above max. Untrusted input: never throws.
 */
internal fun sliderRange(min: Double, max: Double, value: Double): Triple<Float, Float, Float>? {
    val low = min.toFloat()
    val high = max.toFloat()
    val shown = value.toFloat()
    if (!low.isFinite() || !high.isFinite() || !shown.isFinite() || low > high) return null
    // A zero-width range is drawn with a minimal span so the thumb fraction stays defined.
    val top = if (high == low) Math.nextUp(low) else high
    if (!top.isFinite()) return null
    return Triple(low, top, shown.coerceIn(low, top))
}

/** The whole numbers a slider may send within [min, max], or null when the bounds hold none (or are not finite). */
internal fun sliderWholeBounds(min: Double, max: Double): LongRange? {
    if (!min.isFinite() || !max.isFinite()) return null
    val lowest = ceil(min).toLong()
    val highest = floor(max).toLong()
    return if (lowest <= highest) lowest..highest else null
}

/**
 * DateTimeInput (spec 4.14): the Material date and time pickers. Values travel as `yyyy-MM-dd` (date), `HH:mm` (time) or
 * `yyyy-MM-dd'T'HH:mm` (both); the runtime validates the value and its min and max.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun CardDateTime(node: CardNode, ctx: CardContext) {
    val theme = LocalRFTheme.current
    val key = node.key
    val useDate = node.attrs.bool("enableDate") == true
    val useTime = node.attrs.bool("enableTime") == true
    val raw = node.attrs.str("value").orEmpty()
    val locale = ctx.format
    val date = if (useDate) parseIsoDatePrefix(raw) else null
    val time = if (useTime) runCatching { LocalTime.parse(raw.substringAfter('T', raw).take(5)) }.getOrNull() else null
    val minDate = if (useDate) node.attrs.str("min")?.let(::parseIsoDatePrefix) else null
    val maxDate = if (useDate) node.attrs.str("max")?.let(::parseIsoDatePrefix) else null
    val enabled = ctx.live && node.attrs.bool("disabled") != true
    var pickingDate by remember(key) { mutableStateOf(false) }
    var pickingTime by remember(key) { mutableStateOf(false) }
    var pendingDay by remember(key) { mutableStateOf<LocalDate?>(null) }
    val shown = formatDateTime(date, time, locale, useDate, useTime)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        KitText(
            trusted(node.attrs.str("label").orEmpty()),
            style = kitStyle(theme.size_secondary, FontWeight.SemiBold, theme.secondary, 1.448f)
        )
        Box(
            Modifier
                .fillMaxWidth()
                .height(40.dp)
                .border(1.dp, theme.input_border, shapeOf(theme.radius_input))
                .background(theme.input, shapeOf(theme.radius_input))
                .clickable(enabled = enabled && (useDate || useTime), role = Role.Button) {
                    pickingDate = useDate
                    pickingTime = !useDate && useTime
                }
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            KitText(
                shown.ifEmpty { stringResource(R.string.card_date_placeholder) },
                style = kitStyle(theme.size_body, FontWeight.Normal, if (shown.isEmpty()) theme.control else theme.text, 1.448f)
            )
        }
        node.attrs.firstError()?.let { KitMeta(it) }
    }
    val covered = LocalAppLockCovered.current
    LaunchedEffect(covered) {
        if (covered) {
            pickingDate = false
            pickingTime = false
            pendingDay = null
        }
    }
    if (pickingDate) {
        // The covered effect above resets the picker state when the cover rises.
        AppLockGatedWindow(onCovered = {}) { policy ->
            val initialDay = clampDateToBounds(date ?: LocalDate.now(), minDate, maxDate)
            val selectable = remember(minDate, maxDate) {
                object : SelectableDates {
                    override fun isSelectableDate(utcTimeMillis: Long): Boolean = dateWithinBounds(utcTimeMillis, minDate, maxDate)

                    override fun isSelectableYear(year: Int): Boolean = yearWithinBounds(year, minDate, maxDate)
                }
            }
            val state = rememberDatePickerState(
                initialSelectedDateMillis = initialDay.toEpochDay() * DAY_MILLIS,
                selectableDates = selectable
            )
            DatePickerDialog(
                onDismissRequest = { pickingDate = false },
                confirmButton = {
                    TextButton(onClick = {
                        val picked = state.selectedDateMillis?.let { LocalDate.ofEpochDay(it / DAY_MILLIS) }
                        pickingDate = false
                        if (picked != null) {
                            if (useTime) {
                                pickingTime = true
                            } else {
                                ctx.event(key, CardEvent.Input(JsonPrimitive(picked.format(DateTimeFormatter.ISO_LOCAL_DATE))))
                            }
                            pendingDay = picked
                        }
                    }) { Text(stringResource(R.string.card_ok)) }
                },
                dismissButton = { TextButton(onClick = { pickingDate = false }) { Text(stringResource(R.string.card_cancel)) } },
                properties = DialogProperties(securePolicy = policy)
            ) {
                DatePicker(state = state)
            }
        }
    }
    if (pickingTime) {
        // The covered effect above resets the picker state when the cover rises.
        AppLockGatedWindow(onCovered = {}) { policy ->
            val start = time ?: LocalTime.NOON
            val state = rememberTimePickerState(initialHour = start.hour, initialMinute = start.minute, is24Hour = true)
            AlertDialog(
                onDismissRequest = { pickingTime = false },
                confirmButton = {
                    TextButton(onClick = {
                        pickingTime = false
                        val day = pendingDay ?: date ?: LocalDate.now()
                        val value = if (useDate) {
                            "${day.format(
                                DateTimeFormatter.ISO_LOCAL_DATE
                            )}T${String.format(Locale.ROOT, "%02d:%02d", state.hour, state.minute)}"
                        } else {
                            String.format(Locale.ROOT, "%02d:%02d", state.hour, state.minute)
                        }
                        ctx.event(key, CardEvent.Input(JsonPrimitive(value)))
                        pendingDay = null
                    }) { Text(stringResource(R.string.card_ok)) }
                },
                dismissButton = {
                    TextButton(onClick = {
                        pickingTime = false
                        pendingDay = null
                    }) { Text(stringResource(R.string.card_cancel)) }
                },
                text = { TimePicker(state = state) },
                properties = DialogProperties(securePolicy = policy)
            )
        }
    }
}

private const val DAY_MILLIS = 86_400_000L
private const val LONG_TEXT_MIN_LINES = 3
private const val CHOICE_FILTER_THRESHOLD = 6

internal fun parseIsoDatePrefix(raw: String): LocalDate? =
    if (raw.length < 10) null else runCatching { LocalDate.parse(raw.take(10)) }.getOrNull()

internal fun dateWithinBounds(utcTimeMillis: Long, minDate: LocalDate?, maxDate: LocalDate?): Boolean {
    val day = LocalDate.ofEpochDay(Math.floorDiv(utcTimeMillis, DAY_MILLIS))
    if (minDate != null && day.isBefore(minDate)) return false
    if (maxDate != null && day.isAfter(maxDate)) return false
    return true
}

internal fun yearWithinBounds(year: Int, minDate: LocalDate?, maxDate: LocalDate?): Boolean {
    if (minDate != null && year < minDate.year) return false
    if (maxDate != null && year > maxDate.year) return false
    return true
}

internal fun clampDateToBounds(day: LocalDate, minDate: LocalDate?, maxDate: LocalDate?): LocalDate {
    if (minDate != null && maxDate != null && minDate.isAfter(maxDate)) return day
    var result = day
    if (minDate != null && result.isBefore(minDate)) result = minDate
    if (maxDate != null && result.isAfter(maxDate)) result = maxDate
    return result
}

private fun formatDateTime(date: LocalDate?, time: LocalTime?, locale: Locale, useDate: Boolean, useTime: Boolean): String {
    val parts = ArrayList<String>(2)
    if (useDate && date != null) parts.add(date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)))
    if (useTime && time != null) parts.add(time.format(DateTimeFormatter.ofPattern("HH:mm", locale)))
    return parts.joinToString(" ")
}
