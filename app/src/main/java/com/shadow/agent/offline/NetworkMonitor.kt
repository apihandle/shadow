package com.shadow.agent.offline

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Event-driven connectivity watcher (v1.5.4) for Gemini Live
 * reconnects. Zero polling: a [ConnectivityManager.NetworkCallback]
 * is registered only while a Live session is wanted, and unregistered
 * on manual disconnect, so an idle Nova holds no network listener.
 *
 * ACCESS_NETWORK_STATE is already declared (v1.1.0); no new
 * permission is needed for registerNetworkCallback.
 */
class NetworkMonitor(context: Context) {

    private val appContext = context.applicationContext
    private val manager: ConnectivityManager? =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager

    private val availableListeners =
        CopyOnWriteArraySet<() -> Unit>()
    private val lostListeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    private var registered = false

    private val callback = object :
        ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            availableListeners.forEach { runCatching { it() } }
        }

        override fun onLost(network: Network) {
            lostListeners.forEach { runCatching { it() } }
        }
    }

    fun addOnAvailable(listener: () -> Unit) {
        availableListeners += listener
    }

    fun addOnLost(listener: () -> Unit) {
        lostListeners += listener
    }

    /** Starts listening (idempotent). Safe if manager is missing. */
    fun start() {
        val cm = manager ?: return
        synchronized(this) {
            if (registered) return
            val request = NetworkRequest.Builder()
                .addCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET
                )
                .build()
            runCatching { cm.registerNetworkCallback(request, callback) }
                .onSuccess { registered = true }
        }
    }

    /** Stops listening (idempotent). */
    fun stop() {
        val cm = manager ?: return
        synchronized(this) {
            if (!registered) return
            runCatching { cm.unregisterNetworkCallback(callback) }
            registered = false
        }
    }

    /**
     * One-shot online check (validated internet), read on demand —
     * never polled. Unknown state is treated as online so a weird
     * OEM answer never blocks a reconnect attempt.
     */
    fun isOnline(): Boolean {
        val cm = manager ?: return true
        val network = runCatching { cm.activeNetwork }
            .getOrNull() ?: return false
        val caps = runCatching {
            cm.getNetworkCapabilities(network)
        }.getOrNull() ?: return false
        return caps.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_INTERNET
        ) && caps.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_VALIDATED
        )
    }
}
