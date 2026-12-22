// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem

import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.junit4.createComposeRule
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UiTextTimeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun normalizeEpochSecondsHandlesSecondsMillisecondsAndBounds() {
        assertEquals(1_797_940_620L, normalizeEpochSeconds(1_797_940_620L))
        assertEquals(1_797_940_620L, normalizeEpochSeconds(1_797_940_620_000L))
        assertEquals(100_000_000_000L, normalizeEpochSeconds(100_000_000_000L))
        assertEquals(100_000_000L, normalizeEpochSeconds(100_000_000_001L))
        assertEquals(-100_000_000_000L, normalizeEpochSeconds(-100_000_000_000L))
        assertEquals(-100_000_000L, normalizeEpochSeconds(-100_000_000_001L))
        assertEquals(Long.MIN_VALUE / 1_000L, normalizeEpochSeconds(Long.MIN_VALUE))
    }

    @Test fun relativeTimeAndDateTimeFormatMillisecondAndSecondEpochsIdentically() {
        val previousTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tbilisi"))
        try {
            val epochSeconds = 1_797_940_620L
            val epochMillis = epochSeconds * 1_000L
            var relativeFromSeconds = ""
            var relativeFromMillis = ""
            var dateTimeFromSeconds = ""
            var dateTimeFromMillis = ""
            compose.setContent {
                val config = Configuration(LocalConfiguration.current).apply {
                    setLocales(LocaleList.forLanguageTags("en-GB"))
                }
                CompositionLocalProvider(LocalConfiguration provides config) {
                    relativeFromSeconds = UiText.RelativeTime(epochSeconds).render()
                    relativeFromMillis = UiText.RelativeTime(epochMillis).render()
                    dateTimeFromSeconds = UiText.DateTime(epochSeconds).render()
                    dateTimeFromMillis = UiText.DateTime(epochMillis).render()
                }
            }
            compose.runOnIdle {
                assertEquals(relativeFromSeconds, relativeFromMillis)
                assertEquals(dateTimeFromSeconds, dateTimeFromMillis)
                val expectedDateTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
                    .withLocale(Locale.forLanguageTag("en-GB"))
                    .withZone(ZoneId.of("Asia/Tbilisi"))
                    .format(Instant.ofEpochSecond(epochSeconds))
                assertEquals(expectedDateTime, dateTimeFromMillis)
                // Negative controls: millisecond input must not be interpreted as year +58,944 or shifted time-of-day.
                assertFalse("unexpected far-future year in $dateTimeFromMillis", dateTimeFromMillis.contains("58944"))
                assertNotEquals("02:32", relativeFromMillis)
            }
        } finally {
            TimeZone.setDefault(previousTz)
        }
    }
}
