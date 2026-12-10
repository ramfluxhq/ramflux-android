// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.cards.renderer

import java.time.LocalDate
import java.util.Locale
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.generated.RFDesign

class CardControlsTest {
    @Test fun sliderBoundsWithoutAWholeNumberAreNotSendable() {
        // min 0.2 and max 0.8 hold no whole number: the slider stays disabled instead of clamping to an empty range.
        assertNull(sliderWholeBounds(0.2, 0.8))
        assertNull(sliderWholeBounds(5.0, 3.0))
        assertNull(sliderWholeBounds(Double.NaN, 3.0))
        assertNull(sliderWholeBounds(0.0, Double.POSITIVE_INFINITY))
    }

    @Test fun sliderBoundsAreTheWholeNumbersInside() {
        assertEquals(1L..9L, sliderWholeBounds(0.5, 9.9))
        assertEquals(0L..100L, sliderWholeBounds(0.0, 100.0))
    }

    @Test fun sliderRangeRefusesBoundsThatOverflowFloat() {
        assertNull(sliderRange(-1e39, 100.0, 5.0))
        assertNull(sliderRange(0.0, 1e39, 5.0))
        assertNull(sliderRange(0.0, 100.0, 1e39))
        assertNull(sliderRange(0.0, 100.0, Double.NaN))
        assertNull(sliderRange(10.0, 1.0, 5.0))
    }

    @Test fun sliderRangeClampsTheValueAndKeepsAZeroWidthRangeDefined() {
        assertEquals(Triple(0f, 100f, 100f), sliderRange(0.0, 100.0, 250.0))
        val flat = sliderRange(3.0, 3.0, 3.0)
        assertTrue(flat != null && flat.first < flat.second)
    }

    @Test fun anEchoOfOwnInputKeepsTheTypedText() {
        val sent = UnechoedValues()
        sent.sent("a")
        sent.sent("ab")
        sent.sent("abc")
        // The older echoes arrive while the user keeps typing: the visible "abc" is not replaced.
        assertFalse(sent.onTreeValue("a"))
        assertFalse(sent.onTreeValue("ab"))
        // The latest echo settles the list; a later value from the runtime is not an echo and replaces the text.
        assertFalse(sent.onTreeValue("abc"))
        assertTrue(sent.onTreeValue("reverted by the agent"))
    }

    @Test fun aValueThatWasNeverTypedReplacesTheText() {
        val sent = UnechoedValues()
        sent.sent("draft")
        assertTrue(sent.onTreeValue("from another device"))
        // The list was cleared by the replacement, so the old draft is no longer an echo.
        assertTrue(sent.onTreeValue("draft"))
    }

    @Test fun unansweredEchoesAreBounded() {
        val sent = UnechoedValues(limit = 2)
        sent.sent("a")
        sent.sent("b")
        sent.sent("c")
        // "a" fell out of the bounded list, so its late echo is taken as a server value and replaces the text.
        assertTrue(sent.onTreeValue("a"))
    }

    @Test fun niceAxisUpperAndFormatAxisNumberMatchParityRules() {
        assertEquals(1.0, niceAxisUpper(0.0), 1e-6)
        assertEquals(100.0, niceAxisUpper(88.0), 1e-6)
        assertEquals(2000.0, niceAxisUpper(1850.0), 1e-6)
        assertEquals("0", formatAxisNumber(0.0))
        assertEquals("42", formatAxisNumber(42.0))
        assertEquals("1.5K", formatAxisNumber(1500.0))
        assertEquals("2M", formatAxisNumber(2_000_000.0))
    }

    @Test fun tableCsvEscapesCommasAndQuotes() {
        val csv = tableToCsv(
            listOf("Name", "Note"),
            listOf(listOf("Alice", "hello, \"world\""), listOf("Bob", "ok"))
        )
        assertEquals("Name,Note\nAlice,\"hello, \"\"world\"\"\"\nBob,ok", csv)
    }

    @Test fun tableCellComparatorSortsNumbersNumerically() {
        assertTrue(compareTableCells(JsonPrimitive(2), JsonPrimitive(10), Locale.US) < 0)
        assertTrue(compareTableCells(JsonPrimitive("beta"), JsonPrimitive("Alpha"), Locale.US) > 0)
    }

    @Test fun dateBoundsEnforceMinMaxAndClampInitialDate() {
        val min = parseIsoDatePrefix("2026-12-01T09:00")!!
        val max = parseIsoDatePrefix("2026-12-10")!!
        val dayMs = 86_400_000L
        assertFalse(dateWithinBounds(LocalDate.of(2026, 11, 30).toEpochDay() * dayMs, min, max))
        assertTrue(dateWithinBounds(LocalDate.of(2026, 12, 1).toEpochDay() * dayMs, min, max))
        assertTrue(dateWithinBounds(LocalDate.of(2026, 12, 10).toEpochDay() * dayMs, min, max))
        assertFalse(dateWithinBounds(LocalDate.of(2026, 12, 11).toEpochDay() * dayMs, min, max))
        assertEquals(min, clampDateToBounds(LocalDate.of(2026, 11, 15), min, max))
        assertEquals(max, clampDateToBounds(LocalDate.of(2026, 12, 25), min, max))
    }

    @Test fun chartPaletteMapsSixTonesAndFallsBackBySeriesIndex() {
        assertEquals(1, chartToneSlot(1, 3))
        assertEquals(6, chartToneSlot(6, 0))
        assertEquals(1, chartToneSlot(null, 0))
        assertEquals(6, chartToneSlot(null, 5))
        assertEquals(2, chartToneSlot(0, 7))
        assertEquals(3, chartToneSlot(9, 2))
        assertEquals(RFDesign.light.chart_3, chartPaletteColor(RFDesign.light, 3, 0))
        assertEquals(RFDesign.light.chart_4, chartPaletteColor(RFDesign.light, 4, 0))
        assertEquals(RFDesign.light.chart_5, chartPaletteColor(RFDesign.light, 5, 0))
        assertEquals(RFDesign.light.chart_6, chartPaletteColor(RFDesign.light, 6, 0))
        assertEquals(RFDesign.dark.chart_6, chartPaletteColor(RFDesign.dark, null, 5))
    }

    @Test fun pieSliceMetricsAndHitTestingHandlePieAndDonutGeometry() {
        val points = listOf(
            buildJsonObject {
                put("label", "Alpha")
                put("value", 25.0)
            },
            buildJsonObject {
                put("label", "Beta")
                put("value", 75.0)
            }
        )
        val slices = pieSliceMetrics(points)
        assertEquals(2, slices.size)
        assertEquals(25.0, slices[0].percent, 1e-6)
        assertEquals(-90f, slices[0].startAngle, 1e-4f)
        assertEquals(90f, slices[0].sweepAngle, 1e-4f)
        assertEquals(75.0, slices[1].percent, 1e-6)
        assertEquals(0f, slices[1].startAngle, 1e-4f)
        assertEquals(270f, slices[1].sweepAngle, 1e-4f)
        // Top-right quadrant (dx > 0, dy < 0) lands in slice 0 (Alpha: -90..0 deg).
        assertEquals(0, pieSliceIndexAt(40f, -40f, outerRadius = 80f, innerRadius = 40f, slices = slices))
        // Bottom-left quadrant lands in slice 1 (Beta).
        assertEquals(1, pieSliceIndexAt(-40f, 40f, outerRadius = 80f, innerRadius = 40f, slices = slices))
        // Inside the donut hole returns null.
        assertNull(pieSliceIndexAt(10f, 10f, outerRadius = 80f, innerRadius = 40f, slices = slices))
        // Outside outer radius returns null.
        assertNull(pieSliceIndexAt(90f, 0f, outerRadius = 80f, innerRadius = 0f, slices = slices))
    }

    @Test fun tableAlignAndExtendedControlVariantsMapCleanly() {
        assertEquals(TableColumnAlign.Start, resolveTableAlign("start", numeric = true))
        assertEquals(TableColumnAlign.Center, resolveTableAlign("center", numeric = false))
        assertEquals(TableColumnAlign.End, resolveTableAlign("end", numeric = false))
        assertEquals(TableColumnAlign.End, resolveTableAlign(null, numeric = true))
        assertEquals(TableColumnAlign.Start, resolveTableAlign(null, numeric = false))

        assertEquals(KitButtonKind.Destructive, buttonKindForVariant("danger"))
        assertEquals(KitButtonKind.Primary, buttonKindForVariant("primary"))
        assertEquals(KitButtonKind.Text, buttonKindForVariant("borderless"))
        assertEquals(KitButtonKind.Secondary, buttonKindForVariant("default"))
        assertEquals(KitButtonKind.Secondary, buttonKindForVariant(null))

        assertTrue(isToggleCheckBox("toggle"))
        assertFalse(isToggleCheckBox("checkbox"))
        assertFalse(isToggleCheckBox(null))

        assertEquals(ChoiceOptionVariant.Primary, choiceOptionVariant("primary"))
        assertEquals(ChoiceOptionVariant.Danger, choiceOptionVariant("danger"))
        assertEquals(ChoiceOptionVariant.Default, choiceOptionVariant("default"))
        assertEquals(ChoiceOptionVariant.Default, choiceOptionVariant(null))
    }
}
