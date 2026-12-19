// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

data class DeviceSummary(
    val id: String,
    val local: Boolean,
    val epoch: ULong,
    val label: String? = null,
    val isPrimary: Boolean = false,
)
interface DeviceDirectoryRepository {
    suspend fun list(account: String): ClientResult<List<DeviceSummary>>
    suspend fun revoke(account: String, device: String): ClientResult<Unit>

    /** Registers this device's push route (`device.push_route.set`). Never logs token values. */
    suspend fun setPushRoute(
        account: String,
        provider: String,
        token: String,
        routeTag: String,
        appId: String,
        environment: String = "production",
        capability: String = "alert",
    ): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Clears all push routes for this device (`device.push_route.set` with `registration: null`). */
    suspend fun clearPushRoute(account: String): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.SETTINGS, UnavailableReason.UNSUPPORTED_BY_CORE)
}
