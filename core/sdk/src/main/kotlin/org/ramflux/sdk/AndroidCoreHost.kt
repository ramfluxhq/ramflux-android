// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ramflux.sdk.vault.HostCustodyBridge

sealed interface HostState {
    data object Stopped : HostState
    class Running(val client: CoreClient) : HostState
    /** Backgrounded: files closed and networking stopped, unlocked accounts kept in memory (C-ABI-SUSPEND-01). */
    class Suspended(val client: CoreClient) : HostState
    data class Failed(val error: CoreError, val shutdownPending: Boolean = false) : HostState
}

/**
 * Application lifecycle owner: one supervisor, no service or socket. In the background the client is suspended (no
 * file or network held, accounts stay unlocked in memory) and resumed on return without the account code; a new
 * process opens with the device-bound custody key, so it asks for no code either.
 */
class AndroidCoreHost internal constructor(private val native: NativeCore, private val dataRoot: String, private val expectedDescriptorFingerprint: String, private val openConfig: CoreOpenConfig = CoreOpenConfig()) {
    private val transitions = Mutex()
    private val mutableState = MutableStateFlow<HostState>(HostState.Stopped)
    val state: StateFlow<HostState> = mutableState.asStateFlow()

    companion object {
        internal const val DEFAULT_PUSH_CENTRE_ID = "rfc-prod"
        internal const val DEFAULT_PUSH_KEYSET_VERIFY_KEYS =
            "ks-2026-12:XRIQVxgw0gXQu4Mxg7UhRHAZP5Wa-FyzPY2X0OTP5qE"

        /**
         * Provisions the default public central push centre pin before JNI load / Core open without
         * overwriting any caller- or environment-supplied value.
         */
        internal fun installDefaultPushCentrePin(
            setenv: (String, String, Boolean) -> Unit = { name, value, overwrite ->
                android.system.Os.setenv(name, value, overwrite)
            },
        ) {
            runCatching { setenv("RAMFLUX_PUSH_CENTRE_ID", DEFAULT_PUSH_CENTRE_ID, false) }
            runCatching { setenv("RAMFLUX_PUSH_KEYSET_VERIFY_KEYS", DEFAULT_PUSH_KEYSET_VERIFY_KEYS, false) }
        }

        suspend fun create(context: android.content.Context, expectedDescriptorFingerprint: String, openConfig: CoreOpenConfig = CoreOpenConfig()): CoreResult<AndroidCoreHost> =
            withContext(kotlinx.coroutines.Dispatchers.IO) { when (val root = AndroidStorage.noBackupRoot(context)) {
                is CoreResult.Failure -> root
                is CoreResult.Success -> try {
                    installDefaultPushCentrePin()
                    val native = JniCore.load()
                    HostCustodyBridge.install(context.applicationContext)
                    CoreResult.Success(AndroidCoreHost(native, root.value.absolutePath, expectedDescriptorFingerprint, openConfig))
                } catch (_: LinkageError) { CoreResult.Failure(CoreError.UnsupportedVersion(Effect.NONE)) }
            } }
    }

    /**
     * Opens or resumes the native client. When resuming from [HostState.Suspended], [networkBeforeResume] is
     * forwarded to Core *before* `resume()` so its connection worker starts with current reachability instead of
     * aborting the first handshake on a post-resume network change.
     */
    suspend fun foreground(networkBeforeResume: Pair<NetworkChangeKind, String?>? = null): CoreResult<CoreClient> =
        withContext(NonCancellable) {
            transitions.withLock {
                val current = mutableState.value
                if (current is HostState.Running) return@withLock CoreResult.Success(current.client)
                if (current is HostState.Suspended) {
                    networkBeforeResume?.let { (kind, label) ->
                        current.client.notifyNetworkChanged(kind, label)
                    }
                    return@withLock when (val resumed = current.client.resume()) {
                        is CoreResult.Success -> {
                            mutableState.value = HostState.Running(current.client)
                            CoreResult.Success(current.client)
                        }
                        // A data-root conflict leaves the client suspended; the next foreground tries again.
                        is CoreResult.Failure -> resumed
                    }
                }
                when (val result = CoreClient.open(native, dataRoot, expectedDescriptorFingerprint, openConfig = openConfig)) {
                    is CoreResult.Success -> {
                        mutableState.value = HostState.Running(result.value)
                        result
                    }
                    is CoreResult.Failure -> {
                        mutableState.value = HostState.Failed(
                            result.error,
                            shutdownPending = current is HostState.Failed && current.shutdownPending
                        )
                        result
                    }
                }
            }
        }

    /** Background: suspending is a completed transition (files closed when it returns), never a fire-and-forget callback. */
    suspend fun background(): CoreResult<kotlinx.serialization.json.JsonObject> = withContext(NonCancellable) {
        transitions.withLock {
            val current = mutableState.value
            if (current !is HostState.Running) return@withLock CoreResult.Success(kotlinx.serialization.json.JsonObject(emptyMap()))
            // A failed suspend can leave the client partly suspended (its calls refused as suspended, the event pump
            // paused). Unless it closed or refused before entering suspend (AccountBusy), treat it as suspended so the
            // next foreground resumes it; resuming a client that is not suspended does nothing.
            current.client.suspend().also {
                if (it is CoreResult.Success ||
                    ((it as CoreResult.Failure).error !is CoreError.Closed && it.error.code != SdkStatus.ACCOUNT_BUSY.code)
                ) {
                    mutableState.value = HostState.Suspended(current.client)
                }
            }
        }
    }

    /**
     * Forwards a host default-network transition to the running native client.
     * Non-blocking and safe when the host is stopped, failed, or suspended (no-op returning null).
     */
    fun notifyNetworkChanged(kind: NetworkChangeKind, label: String? = null): Int? {
        val running = mutableState.value as? HostState.Running ?: return null
        return running.client.notifyNetworkChanged(kind, label)
    }
}
