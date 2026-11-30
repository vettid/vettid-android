package com.vettid.app.calls

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network

/**
 * (C4, ANDROID-PLAN 0.1.148 "A change of network") Tells [onChange] when the phone's default network becomes another
 * one (Wi-Fi to mobile data, or back): the call machine then sends an ICE-restart update once the network has settled.
 * Registered once for the process, as the app's [com.vettid.app.net.ConnectivityGate] is; it holds no address.
 */
internal object DefaultNetworkWatch {
    fun register(context: Context, onChange: () -> Unit) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        cm.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                /** The last default network seen, kept through a loss: Wi-Fi may go before mobile data comes. */
                @Volatile
                private var last: Network? = cm.activeNetwork

                override fun onAvailable(n: Network) {
                    val was = last
                    last = n
                    if (was != null && was != n) onChange()
                }
            },
        )
    }
}
