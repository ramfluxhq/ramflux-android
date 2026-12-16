// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** App-owned default-network transition kinds matching `ramflux_v2_network_changed`. */
enum class NetworkChangeKind(val code: Int) {
    AVAILABLE(0),
    CHANGED(1),
    LOST(2),
}

/** One default-network transition observed by [NetworkConnectivity]. */
data class NetworkChange(
    val kind: NetworkChangeKind,
    val label: String? = null,
)

/**
 * Reports whether the device currently has an internet-capable network connection and publishes
 * live online state and network transition events (offline -> online, transport/interface change, or loss).
 */
fun interface NetworkConnectivity {
    fun isOnline(): Boolean

    /** Current active transport label (`wifi`, `cellular`, `vpn`, `ethernet`, `other`), or null when offline/unknown. */
    fun currentNetworkLabel(): String? = null

    /** Current online state; defaults to a snapshot of [isOnline] for simple lambdas/fakes. */
    val online: StateFlow<Boolean>
        get() = MutableStateFlow(isOnline())

    /** Emits whenever the device comes back online or switches to another internet-capable network. */
    val networkChanges: SharedFlow<Unit>
        get() = MutableSharedFlow()

    /** Emits every OS default-network transition (`AVAILABLE`, `CHANGED`, `LOST`) with its transport label. */
    val transitions: SharedFlow<NetworkChange>
        get() = MutableSharedFlow()

    /**
     * Registers a non-blocking callback invoked synchronously on every default-network transition.
     * Intended for forwarding OS reachability callbacks directly to the native client.
     */
    fun onTransition(listener: ((NetworkChange) -> Unit)?) = Unit
}

internal data class NetworkTransitionOutcome(
    val online: Boolean,
    val change: NetworkChange?,
    val notifyOutbox: Boolean,
)

/**
 * Thread-safe default-network state machine translating Android `ConnectivityManager.NetworkCallback`
 * events into deduplicated [NetworkChangeKind.AVAILABLE], [NetworkChangeKind.CHANGED], and
 * [NetworkChangeKind.LOST] transitions.
 */
internal class NetworkTransitionTracker(
    initialOnline: Boolean,
    initialNetwork: Any? = null,
    initialTransport: String? = null,
) {
    private val lock = Any()
    private var online: Boolean = initialOnline
    private var lastNetwork: Any? = if (initialOnline) initialNetwork else null
    private var lastTransport: String? = if (initialOnline) initialTransport else null
    private var lastInterface: String? = null

    fun onNetworkUpdate(network: Any?, hasInternet: Boolean, transportLabel: String?): NetworkTransitionOutcome =
        synchronized(lock) {
            val wasOnline = online
            if (hasInternet) {
                val resolvedLabel = transportLabel ?: TRANSPORT_OTHER
                val change = when {
                    !wasOnline -> NetworkChange(NetworkChangeKind.AVAILABLE, resolvedLabel)
                    lastNetwork != network || lastTransport != resolvedLabel ->
                        NetworkChange(NetworkChangeKind.CHANGED, resolvedLabel)
                    else -> null
                }
                if (lastNetwork != network) {
                    lastInterface = null
                }
                lastNetwork = network
                lastTransport = resolvedLabel
                online = true
                NetworkTransitionOutcome(online = true, change = change, notifyOutbox = change != null)
            } else {
                val sameOrUnknown = network == null || lastNetwork == null || lastNetwork == network
                if (!sameOrUnknown) {
                    return NetworkTransitionOutcome(online = online, change = null, notifyOutbox = false)
                }
                lastNetwork = null
                lastTransport = null
                lastInterface = null
                online = false
                val change = if (wasOnline) NetworkChange(NetworkChangeKind.LOST, null) else null
                NetworkTransitionOutcome(online = false, change = change, notifyOutbox = false)
            }
        }

    fun onInterfaceChanged(network: Any?, interfaceName: String?, transportLabel: String?): NetworkTransitionOutcome =
        synchronized(lock) {
            if (!online || interfaceName.isNullOrEmpty()) {
                return NetworkTransitionOutcome(online = online, change = null, notifyOutbox = false)
            }
            if (network != null && lastNetwork != null && lastNetwork != network) {
                return NetworkTransitionOutcome(online = online, change = null, notifyOutbox = false)
            }
            val previous = lastInterface
            lastInterface = interfaceName
            if (previous == null || previous == interfaceName) {
                return NetworkTransitionOutcome(online = online, change = null, notifyOutbox = false)
            }
            val resolvedLabel = transportLabel ?: lastTransport ?: TRANSPORT_OTHER
            lastTransport = resolvedLabel
            NetworkTransitionOutcome(
                online = true,
                change = NetworkChange(NetworkChangeKind.CHANGED, resolvedLabel),
                notifyOutbox = true,
            )
        }

    fun onNetworkLost(
        fallbackNetwork: Any?,
        fallbackOnline: Boolean,
        fallbackTransport: String?,
    ): NetworkTransitionOutcome = synchronized(lock) {
        val wasOnline = online
        if (fallbackOnline) {
            val resolvedLabel = fallbackTransport ?: TRANSPORT_OTHER
            val change = when {
                !wasOnline -> NetworkChange(NetworkChangeKind.AVAILABLE, resolvedLabel)
                lastNetwork != fallbackNetwork || lastTransport != resolvedLabel ->
                    NetworkChange(NetworkChangeKind.CHANGED, resolvedLabel)
                else -> null
            }
            if (lastNetwork != fallbackNetwork) {
                lastInterface = null
            }
            lastNetwork = fallbackNetwork
            lastTransport = resolvedLabel
            online = true
            NetworkTransitionOutcome(online = true, change = change, notifyOutbox = change != null)
        } else {
            lastNetwork = null
            lastTransport = null
            lastInterface = null
            online = false
            val change = if (wasOnline) NetworkChange(NetworkChangeKind.LOST, null) else null
            NetworkTransitionOutcome(online = false, change = change, notifyOutbox = false)
        }
    }
}

/** Platform connectivity monitor backed by a process-wide [ConnectivityManager.NetworkCallback]. */
class AndroidNetworkConnectivity(context: Context) : NetworkConnectivity {
    private data class ActiveSnapshot(val network: Network?, val online: Boolean, val label: String?)

    private val appContext = context.applicationContext
    private val manager = runCatching {
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }.getOrNull()

    private val initial = queryActiveSnapshot(excluding = null)
    private val tracker = NetworkTransitionTracker(initial.online, initial.network, initial.label)

    private val _online = MutableStateFlow(initial.online)
    override val online: StateFlow<Boolean> = _online.asStateFlow()

    private val _networkChanges = MutableSharedFlow<Unit>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val networkChanges: SharedFlow<Unit> = _networkChanges.asSharedFlow()

    private val _transitions = MutableSharedFlow<NetworkChange>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val transitions: SharedFlow<NetworkChange> = _transitions.asSharedFlow()

    @Volatile private var transitionListener: ((NetworkChange) -> Unit)? = null
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null

    init {
        val cm = manager
        if (cm != null) {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: true
                    applyOutcome(tracker.onNetworkUpdate(network, hasInternet, transportLabel(caps)))
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    applyOutcome(tracker.onNetworkUpdate(network, hasInternet, transportLabel(networkCapabilities)))
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    applyOutcome(tracker.onInterfaceChanged(network, linkProperties.interfaceName, caps?.let(::transportLabel)))
                }

                override fun onLost(network: Network) {
                    val fallback = queryActiveSnapshot(excluding = network)
                    applyOutcome(tracker.onNetworkLost(fallback.network, fallback.online, fallback.label))
                }
            }
            if (runCatching { cm.registerDefaultNetworkCallback(callback) }.isSuccess) {
                registeredCallback = callback
            }
        }
    }

    override fun onTransition(listener: ((NetworkChange) -> Unit)?) {
        transitionListener = listener
    }

    override fun isOnline(): Boolean {
        val current = queryActiveSnapshot(excluding = null).online
        _online.value = current
        return current
    }

    override fun currentNetworkLabel(): String? {
        val snapshot = queryActiveSnapshot(excluding = null)
        _online.value = snapshot.online
        return if (snapshot.online) snapshot.label else null
    }

    private fun applyOutcome(outcome: NetworkTransitionOutcome) {
        _online.value = outcome.online
        outcome.change?.let { change ->
            _transitions.tryEmit(change)
            transitionListener?.invoke(change)
        }
        if (outcome.notifyOutbox) {
            _networkChanges.tryEmit(Unit)
        }
    }

    private fun queryActiveSnapshot(excluding: Network?): ActiveSnapshot = runCatching {
        val cm = manager ?: return ActiveSnapshot(null, true, null)
        val active = cm.activeNetwork?.takeIf { it != excluding } ?: return ActiveSnapshot(null, false, null)
        val capabilities = cm.getNetworkCapabilities(active) ?: return ActiveSnapshot(null, false, null)
        val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (hasInternet) ActiveSnapshot(active, true, transportLabel(capabilities)) else ActiveSnapshot(null, false, null)
    }.getOrDefault(ActiveSnapshot(null, true, null))

    internal companion object {
        const val TRANSPORT_WIFI = "wifi"
        const val TRANSPORT_CELLULAR = "cellular"
        const val TRANSPORT_ETHERNET = "ethernet"
        const val TRANSPORT_VPN = "vpn"
        const val TRANSPORT_OTHER = "other"

        fun transportLabel(capabilities: NetworkCapabilities?): String = when {
            capabilities == null -> TRANSPORT_OTHER
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> TRANSPORT_VPN
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> TRANSPORT_WIFI
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> TRANSPORT_CELLULAR
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> TRANSPORT_ETHERNET
            else -> TRANSPORT_OTHER
        }
    }
}

internal const val TRANSPORT_OTHER = AndroidNetworkConnectivity.TRANSPORT_OTHER
