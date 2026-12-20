// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

enum class SecureSessions { READY, REESTABLISHING, UNKNOWN }
enum class SyncPhase { RUNNING, IDLE, ERROR, NOT_RECORDED, UNKNOWN }
enum class NodeHealth { CONNECTED, UNAVAILABLE, NOT_RECORDED, UNKNOWN }
data class AccountStatus(val sessions: SecureSessions, val sync: SyncPhase, val node: NodeHealth, val lastRun: Long?)
interface AccountStatusRepository {
    suspend fun read(account: String): ClientResult<AccountStatus>

    /**
     * Builds a sanitized UTF-8 JSON diagnostic bundle (`ramflux.client.diag_export.v1`) combining
     * `diag.snapshot`, `diag.export`, validated `.ndjson` logs under `<dataRoot>/diag` (capped to 2 MiB),
     * and allowlisted networking/receive telemetry from `account.status` when [account] is non-null.
     */
    suspend fun exportSanitizedDiagnostics(account: String?): ClientResult<ByteArray> =
        ClientResult.Unavailable(ClientFeature.SETTINGS)
}
