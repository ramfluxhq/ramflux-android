// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

/**
 * The screen going off is the device lock's signal (`ACTION_SCREEN_OFF` is sent before the keyguard engages and cannot be
 * declared in the manifest, so the application registers it for the process lifetime).
 */
class DeviceLockReceiver(private val onDeviceLocked: () -> Unit) : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action == Intent.ACTION_SCREEN_OFF) onDeviceLocked()
    }

    companion object {
        fun register(context: Context, onDeviceLocked: () -> Unit): DeviceLockReceiver {
            val receiver = DeviceLockReceiver(onDeviceLocked)
            // A protected system broadcast: no export flag is needed (as for the power-save receiver in core:media).
            context.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            return receiver
        }
    }
}
