// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.realrun

import android.os.Build
import java.util.regex.Pattern

/** A system dialog of [pkg] whose button matching [button] is tapped when it covers the app. */
data class SystemDialog(val pkg: String, val button: Pattern)

/**
 * What differs per phone brand for the real run. The flows are one shared set; a profile only tunes how the shared
 * helpers in [Ui] behave on a brand's keyboard, scrolling, input and system prompts.
 *
 * @property name the profile name (`RAMFLUX_REALRUN_DEVICE_PROFILE` selects it).
 * @property serials device serials that select this profile (the script passes the serial it runs against).
 * @property brands lower-case `ro.product.brand` or manufacturer values that select this profile.
 * @property firstLookMillis how long a tag is awaited before the keyboard is closed and the list scrolled (the rest of
 *   the caller's budget is spent afterwards, so the total never grows).
 * @property scrollFraction share of the scrollable's height moved by one scroll.
 * @property scrollSteps scrolls per direction when looking for a tag.
 * @property tapByClick taps with a UiAutomator click instead of the held-down press injection.
 * @property waitBonusMillis added to every wait budget of [Ui.need] on a slow brand (0 keeps the budget as given).
 * @property dialogs system prompts of the brand dismissed while a tag is missing and after launch.
 */
data class DeviceProfile(
    val name: String,
    val serials: Set<String> = emptySet(),
    val brands: Set<String> = emptySet(),
    val firstLookMillis: Long = 3_000L,
    val scrollFraction: Float = 0.8f,
    val scrollSteps: Int = 6,
    val tapByClick: Boolean = false,
    val waitBonusMillis: Long = 0L,
    val dialogs: List<SystemDialog> = emptyList()
) {
    companion object {
        /** Any brand without a profile of its own. */
        val GENERIC = DeviceProfile("generic")

        /** Redmi (MIUI), retired phone: the layout the suite was first written against. */
        val REDMI = DeviceProfile(
            name = "redmi",
            serials = setOf("49cuqgtgjnof8lvo"),
            brands = setOf("redmi", "xiaomi", "poco"),
            dialogs = listOf(SystemDialog("com.lbe.security.miui", Pattern.compile("允许|Allow")))
        )

        /**
         * OPPO CPH2701 (ColorOS, Gboard, 1080x2400, zh-CN). Gboard covers y 1503-2400 and the onboarding footer sits
         * above it, so a field under Details is out of the visible tree until the keyboard is closed: look briefly,
         * then close the keyboard and scroll.
         */
        val OPPO = DeviceProfile(
            name = "oppo",
            serials = setOf("T4WS6DI7H6DMZXOB"),
            brands = setOf("oppo", "oneplus", "realme"),
            firstLookMillis = 1_000L,
            dialogs = listOf(
                SystemDialog("com.oplus.battery", Pattern.compile("允许|Allow")),
                SystemDialog("com.coloros.safecenter", Pattern.compile("允许|Allow")),
                SystemDialog("com.oplus.securitypermission", Pattern.compile("允许|Allow"))
            )
        )

        /** Add a profile here when a new brand joins; see docs/realrun.md. */
        val ALL = listOf(REDMI, OPPO)

        /** The profile named [override], else the one for [serial], else the one for [brand], else [GENERIC]. */
        fun select(
            override: String,
            serial: String,
            brand: String = Build.BRAND,
            manufacturer: String = Build.MANUFACTURER
        ): DeviceProfile {
            if (override.isNotBlank()) {
                return ALL.firstOrNull { it.name.equals(override.trim(), ignoreCase = true) }
                    ?: if (override.trim().equals(GENERIC.name, ignoreCase = true)) {
                        GENERIC
                    } else {
                        throw IllegalArgumentException(
                            "unknown device profile '$override'; known: ${(ALL + GENERIC).joinToString { it.name }}"
                        )
                    }
            }
            ALL.firstOrNull { serial.isNotBlank() && serial in it.serials }?.let { return it }
            val names = setOf(brand.lowercase(), manufacturer.lowercase())
            return ALL.firstOrNull { profile -> profile.brands.any { it in names } } ?: GENERIC
        }
    }
}
