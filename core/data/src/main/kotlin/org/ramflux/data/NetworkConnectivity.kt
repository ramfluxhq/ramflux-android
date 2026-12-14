// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Reports whether the device currently has an internet-capable network connection and publishes
 * live online state and network transition events (offline -> online or network handover).
 */
fun interface NetworkConnectivity {
    fun isOnline(): Boolean

    /** Current online state; defaults to a snapshot of [isOnline] for simple lambdas/fakes. */
    val online: StateFlow<Boolean>
        get() = MutableStateFlow(isOnline())

    /** Emits whenever the device comes back online or switches to another internet-capable network. */
    val networkChanges: SharedFlow<Unit>
        get() = MutableSharedFlow()
}

/** Platform connectivity monitor backed by a process-wide [ConnectivityManager.NetworkCallback]. */
class AndroidNetworkConnectivity(context: Context) : NetworkConnectivity {
    private val appContext = context.applicationContext
    private val manager = runCatching {
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }.getOrNull()

    private val _online = MutableStateFlow(queryOnline())
    override val online: StateFlow<Boolean> = _online.asStateFlow()

    private val _networkChanges = MutableSharedFlow<Unit>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val networkChanges: SharedFlow<Unit> = _networkChanges.asSharedFlow()

    private val lock = Any()
    private var lastOnlineNetwork: Network? = null
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null

    init {
        val cm = manager
        if (cm != null) {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: true
                    updateNetwork(network, hasInternet)
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    updateNetwork(network, hasInternet)
                }

                override fun onLost(network: Network) {
                    val stillOnline = queryOnline()
                    synchronized(lock) {
                        if (lastOnlineNetwork == network) lastOnlineNetwork = null
                    }
                    _online.value = stillOnline
                }
            }
            if (runCatching { cm.registerDefaultNetworkCallback(callback) }.isSuccess) {
                registeredCallback = callback
            }
        }
    }

    override fun isOnline(): Boolean {
        val current = queryOnline()
        _online.value = current
        return current
    }

    private fun updateNetwork(network: Network, hasInternet: Boolean) {
        val changed = synchronized(lock) {
            val wasOnline = _online.value
            val switched = hasInternet && (!wasOnline || lastOnlineNetwork != network)
            if (hasInternet) {
                lastOnlineNetwork = network
            } else if (lastOnlineNetwork == network) {
                lastOnlineNetwork = null
            }
            _online.value = hasInternet
            switched
        }
        if (changed) {
            _networkChanges.tryEmit(Unit)
        }
    }

    private fun queryOnline(): Boolean = runCatching {
        val cm = manager ?: return true
        val active = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(active) ?: return false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)
}
