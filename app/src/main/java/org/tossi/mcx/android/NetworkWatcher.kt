// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Follows the default network. [available] says whether there is one; [onChanged] runs when the default network
 * is replaced (Wi-Fi <-> mobile, or back after a loss): the old TLS flow is then bound to a dead path and the
 * client must re-register over a new one.
 */
class NetworkWatcher(context: Context, private val onChanged: () -> Unit) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    @Volatile private var current: Network? = connectivity.activeNetwork
    private val _available = MutableStateFlow(current != null)
    val available: StateFlow<Boolean> = _available.asStateFlow()

    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val previous = current
            current = network
            _available.value = true
            if (previous != network) {
                AppLog.info("network changed")
                onChanged()
            }
        }

        override fun onLost(network: Network) {
            if (current == network) {
                current = null
                _available.value = false
                AppLog.info("network lost")
            }
        }
    }

    fun start() {
        if (registered) return
        connectivity.registerDefaultNetworkCallback(callback)
        registered = true
    }

    fun stop() {
        if (!registered) return
        registered = false
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (_: IllegalArgumentException) {
        }
    }
}
