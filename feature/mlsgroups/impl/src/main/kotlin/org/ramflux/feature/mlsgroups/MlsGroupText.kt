// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import org.ramflux.data.MlsFailure
import org.ramflux.data.MlsGroupRefusal
import org.ramflux.data.MlsGroupRejoinReason
import org.ramflux.data.MlsGroupWarning
import org.ramflux.feature.mlsgroups.impl.R

private const val SECS_PER_MINUTE = 60L
private const val MINUTES_PER_HOUR = 60L
private const val MILLIS_PER_MINUTE = 60_000L
private const val EPOCH_MILLIS_THRESHOLD = 100_000_000_000L

private fun epochInstant(value: Long): Instant =
    if (value > EPOCH_MILLIS_THRESHOLD || value < -EPOCH_MILLIS_THRESHOLD) Instant.ofEpochMilli(value) else Instant.ofEpochSecond(value)

/**
 * The typed text of a failed or unavailable call. An unknown code is the generic text, never the code itself. [adminAction] is set
 * for the refusal of an action only an admin is offered: `not_admin` then means this account's role changed elsewhere, and the text
 * says so and who to ask.
 */
@Composable
internal fun failureText(failure: MlsFailure, adminAction: Boolean = false): String = when {
    failure.unavailable -> stringResource(R.string.group_error_unavailable)
    failure.code == "not_member" -> stringResource(R.string.group_error_not_member)
    failure.code == "not_admin" && adminAction -> stringResource(R.string.group_error_not_admin_anymore)
    failure.code == "not_admin" -> stringResource(R.string.group_error_not_admin)
    failure.code == "not_owner" -> stringResource(R.string.group_error_not_owner)
    failure.code == "void_not_head" -> stringResource(R.string.group_error_void_not_head)
    failure.code == "owner_protected" -> stringResource(R.string.group_error_owner_protected)
    failure.code == "tier_unavailable" -> stringResource(R.string.group_error_tier_unavailable)
    failure.code == "group_full" -> stringResource(R.string.group_error_group_full)
    failure.code == "host_unreachable" -> stringResource(R.string.group_error_host_unreachable)
    failure.code == "unknown_invite" -> stringResource(R.string.group_error_unknown_invite)
    failure.code == "request_not_found" -> stringResource(R.string.group_error_request_not_found)
    failure.code == "rate_limited" -> stringResource(R.string.group_error_rate_limited)
    failure.code == "paced" -> pacedText(failure.detail)
    failure.isSyncingRefusal -> stringResource(R.string.group_state_syncing)
    failure.isBackpressure -> stringResource(org.ramflux.core.designsystem.R.string.failure_sync_busy)
    else -> stringResource(R.string.group_error_generic)
}

/**
 * A pace that ends at [until]: the clock time when it ends today, the date and time when later. A wait under a minute, or one
 * with no end time, reads "Try again in a moment".
 */
@Composable
internal fun pacedText(until: Long?): String {
    val now = System.currentTimeMillis()
    if (until == null || until - now < MILLIS_PER_MINUTE) return stringResource(R.string.group_error_paced_later)
    val locale = LocalConfiguration.current.locales[0]
    val clock = try {
        val zone = ZoneId.systemDefault()
        val end = Instant.ofEpochMilli(until).atZone(zone)
        if (end.toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()) {
            DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(end)
        } else {
            null
        }
    } catch (_: java.time.DateTimeException) {
        null
    }
    return stringResource(R.string.group_error_paced, clock ?: timeText(until))
}

/** The typed text of a join refusal; an unknown reason is the generic refusal. */
@Composable
internal fun refusalText(result: MlsJoinResultUi.Refused): String = when (result.reason) {
    MlsGroupRefusal.LINK_INVALID -> stringResource(R.string.group_join_refused_link_invalid)
    MlsGroupRefusal.INVITE_INVALID -> stringResource(R.string.group_join_refused_invite_invalid)
    MlsGroupRefusal.INVITE_EXPIRED ->
        result.expiredAt?.let { stringResource(R.string.group_join_refused_invite_expired, timeText(it)) }
            ?: stringResource(R.string.group_join_refused_generic)
    MlsGroupRefusal.GROUP_FULL -> stringResource(R.string.group_join_refused_group_full)
    MlsGroupRefusal.QUEUE_FULL -> stringResource(R.string.group_join_refused_queue_full)
    MlsGroupRefusal.REQUEST_EXPIRED -> stringResource(R.string.group_join_refused_request_expired)
    MlsGroupRefusal.ALREADY_MEMBER -> stringResource(R.string.group_join_refused_already_member)
    MlsGroupRefusal.RATE_LIMITED ->
        result.retryAfterSecs?.let { stringResource(R.string.group_join_refused_rate_limited, durationText(it)) }
            ?: stringResource(R.string.group_join_refused_generic)
    MlsGroupRefusal.UNKNOWN -> stringResource(R.string.group_join_refused_generic)
}

/** A unix timestamp (milliseconds or seconds) as a short localized date and time. */
@Composable
internal fun timeText(epochMillis: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    return try {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale).withZone(ZoneId.systemDefault())
            .format(epochInstant(epochMillis))
    } catch (_: java.time.DateTimeException) {
        stringResource(R.string.group_info_loading)
    }
}

/** The time of a list row: the clock time today, else the date. */
@Composable
internal fun activityText(epochMillis: Long?): String {
    if (epochMillis == null) return ""
    val locale = LocalConfiguration.current.locales[0]
    return try {
        val zone = ZoneId.systemDefault()
        val moment = epochInstant(epochMillis).atZone(zone)
        if (moment.toLocalDate() == LocalDate.now(zone)) {
            DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(moment)
        } else {
            DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).format(moment)
        }
    } catch (_: java.time.DateTimeException) {
        ""
    }
}

/** A wait: minutes under one hour, otherwise hours, in the locale's own unit names. */
@Composable
internal fun durationText(seconds: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    val minutes = maxOf(1L, (seconds + SECS_PER_MINUTE - 1) / SECS_PER_MINUTE)
    val format = MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE)
    return if (minutes < MINUTES_PER_HOUR) {
        format.format(Measure(minutes, MeasureUnit.MINUTE))
    } else {
        format.format(Measure((minutes + MINUTES_PER_HOUR - 1) / MINUTES_PER_HOUR, MeasureUnit.HOUR))
    }
}

/** The link cut in the middle for display; the full link is what is copied, shared and sent. */
internal fun middleTruncated(link: String, keep: Int = LINK_KEEP): String =
    if (link.length <= keep * 2 + 1) link else link.take(keep) + '…' + link.takeLast(keep)

private const val LINK_KEEP = 16

/** Parts joined by a middle dot with a space on each side. */
internal fun dotted(parts: List<String>): String = parts.joinToString(separator = DOT)

private val DOT = charArrayOf(' ', '\u00B7', ' ').concatToString()

/** The text of one warning row of group info; it repeats the banner text of the chat. An unknown code is the generic text. */
@Composable
internal fun warningText(warning: MlsGroupWarning): String = when (warning) {
    is MlsGroupWarning.ForkAlarm -> stringResource(R.string.group_warning_fork_alarm)
    is MlsGroupWarning.RejoinNeeded -> stringResource(
        when (warning.reason) {
            MlsGroupRejoinReason.PRUNED -> R.string.group_warning_rejoin_needed_pruned
            MlsGroupRejoinReason.GATE_REJECTED -> R.string.group_warning_rejoin_needed_gate_rejected
            MlsGroupRejoinReason.APPLY_FAILED -> R.string.group_warning_rejoin_needed_apply_failed
            MlsGroupRejoinReason.WELCOME_EXPIRED -> R.string.group_warning_rejoin_needed_welcome_expired
            MlsGroupRejoinReason.STATE_LOST -> R.string.group_warning_rejoin_needed_state_lost
            MlsGroupRejoinReason.UNKNOWN -> R.string.group_warning_rejoin_needed_generic
        }
    )
    is MlsGroupWarning.Undecryptable -> {
        val count = warning.count.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        pluralStringResource(R.plurals.group_warning_undecryptable, count, count)
    }
    MlsGroupWarning.AdmissionNeedsOnline -> stringResource(R.string.group_warning_admission_needs_online)
    MlsGroupWarning.MembershipUnconfirmed -> stringResource(R.string.group_warning_membership_unconfirmed)
    // One text for every kind of `host_unusual`.
    is MlsGroupWarning.HostUnusual -> stringResource(R.string.group_warning_host_unusual)
    is MlsGroupWarning.HeadCommitRejected -> stringResource(R.string.group_warning_head_commit_rejected)
    is MlsGroupWarning.HostIpVisible, is MlsGroupWarning.Unknown -> stringResource(R.string.group_warning_generic)
}
