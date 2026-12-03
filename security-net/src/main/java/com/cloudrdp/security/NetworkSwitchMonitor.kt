package com.cloudrdp.security

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic exponential backoff policy (`1s, 2s, 4s`, max 3 retries)
 * for silent session auto-reconnect across Wi-Fi <-> 5G handoffs.
 */
class AutoReconnectTracker(
    private val backoffDelaysMs: List<Long> = DEFAULT_BACKOFF_MS,
) {
    var currentAttempt: Int = 0
        private set

    val maxAttempts: Int
        get() = backoffDelaysMs.size

    fun nextBackoffDelayOrNull(): Long? {
        if (currentAttempt >= backoffDelaysMs.size) return null
        val delay = backoffDelaysMs[currentAttempt]
        currentAttempt += 1
        return delay
    }

    fun reset() {
        currentAttempt = 0
    }

    companion object {
        val DEFAULT_BACKOFF_MS: List<Long> = listOf(1_000L, 2_000L, 4_000L)
    }
}

enum class NetworkEvent {
    NETWORK_SWITCHED,
    NETWORK_AVAILABLE,
    NETWORK_LOST,
}

/**
 * Monitors Android [ConnectivityManager.NetworkCallback] to detect Wi-Fi <-> 5G handoffs
 * and transient connectivity recovery without polling on the main thread.
 */
class NetworkSwitchMonitor(context: Context) : Closeable {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val registered = AtomicBoolean(false)
    private val activeNetHandle = AtomicLong(0L)

    private val _events = MutableSharedFlow<NetworkEvent>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<NetworkEvent> = _events.asSharedFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val newHandle = network.networkHandle
            val prevHandle = activeNetHandle.getAndSet(newHandle)
            if (prevHandle != 0L && prevHandle != newHandle) {
                _events.tryEmit(NetworkEvent.NETWORK_SWITCHED)
            } else {
                _events.tryEmit(NetworkEvent.NETWORK_AVAILABLE)
            }
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
        ) {
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                val newHandle = network.networkHandle
                val prevHandle = activeNetHandle.getAndSet(newHandle)
                if (prevHandle != 0L && prevHandle != newHandle) {
                    _events.tryEmit(NetworkEvent.NETWORK_SWITCHED)
                }
            }
        }

        override fun onLost(network: Network) {
            if (activeNetHandle.compareAndSet(network.networkHandle, 0L)) {
                _events.tryEmit(NetworkEvent.NETWORK_LOST)
            }
        }
    }

    fun start() {
        if (!registered.compareAndSet(false, true)) return
        runCatching {
            connectivityManager?.registerDefaultNetworkCallback(callback)
        }
    }

    override fun close() {
        if (!registered.compareAndSet(true, false)) return
        runCatching {
            connectivityManager?.unregisterNetworkCallback(callback)
        }
    }
}
