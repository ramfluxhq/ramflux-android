// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Reports whether the device currently has an internet-capable network connection. */
fun interface NetworkConnectivity {
    fun isOnline(): Boolean
}

/** Platform connectivity check backed by [ConnectivityManager]. */
class AndroidNetworkConnectivity(context: Context) : NetworkConnectivity {
    private val appContext = context.applicationContext

    override fun isOnline(): Boolean = runCatching {
        val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val active = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(active) ?: return false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)
}
