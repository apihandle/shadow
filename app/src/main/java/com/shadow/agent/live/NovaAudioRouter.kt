package com.shadow.agent.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure routing decisions for [NovaAudioRouter] (v1.5.5), kept
 * Android-free so API branching is unit-tested.
 */
object NovaAudioRouteLogic {

    enum class Route { COMMUNICATION_DEVICE, SCO, PHONE }

    // AudioDeviceInfo type values, mirrored so tests need no SDK.
    const val TYPE_BLUETOOTH_SCO = 7
    const val TYPE_BLE_HEADSET = 26

    /**
     * API 31+: setCommunicationDevice with a BLE headset first,
     * then classic SCO headset; missing BLUETOOTH_CONNECT or no
     * headset -> PHONE (graceful, never crash).
     * API 26-30: classic startBluetoothSco when a headset is
     * present; BLUETOOTH_CONNECT does not exist there, so
     * [bluetoothConnectGranted] is ignored.
     */
    fun decide(
        sdkInt: Int,
        bluetoothConnectGranted: Boolean,
        availableTypes: Set<Int>
    ): Route {
        val hasHeadset = TYPE_BLE_HEADSET in availableTypes ||
            TYPE_BLUETOOTH_SCO in availableTypes
        if (!hasHeadset) return Route.PHONE
        return if (sdkInt >= 31) {
            if (bluetoothConnectGranted) {
                Route.COMMUNICATION_DEVICE
            } else {
                Route.PHONE
            }
        } else {
            Route.SCO
        }
    }

    /** Preferred device type: LE Audio headset over classic SCO. */
    fun preferredType(availableTypes: Set<Int>): Int? = when {
        TYPE_BLE_HEADSET in availableTypes -> TYPE_BLE_HEADSET
        TYPE_BLUETOOTH_SCO in availableTypes -> TYPE_BLUETOOTH_SCO
        else -> null
    }

    /**
     * Idempotent session guard: [begin] succeeds once until
     * [end]; [end] succeeds once per begun session, so teardown
     * in finally{} can run any number of times safely.
     */
    class SessionGuard {
        private val active = AtomicBoolean(false)
        val isActive: Boolean get() = active.get()
        fun begin(): Boolean = active.compareAndSet(false, true)
        fun end(): Boolean = active.compareAndSet(true, false)
    }
}

/**
 * Routes a Gemini Live session to connected Bluetooth earbuds
 * (v1.5.5): API 31+ AudioManager.setCommunicationDevice
 * (BLE headset / SCO), API 26-30 startBluetoothSco fallback.
 *
 * Zero-Harm teardown: [stop] is idempotent and always clears the
 * communication device / stops SCO, unregisters the device
 * listener, restores MODE_NORMAL and abandons ducking focus via
 * [onAbandonFocus], so calls/WhatsApp/Spotify never stay stuck
 * in communication mode. Missing BLUETOOTH_CONNECT (API 31+)
 * falls back to phone mic/speaker without crashing.
 */
class NovaAudioRouter(
    context: Context,
    private val onAbandonFocus: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val guard = NovaAudioRouteLogic.SessionGuard()

    @Volatile
    var activeRoute: NovaAudioRouteLogic.Route =
        NovaAudioRouteLogic.Route.PHONE
        private set

    private var deviceListener:
        AudioManager.OnCommunicationDeviceChangedListener? = null

    private fun audioManager(): AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager

    private fun bluetoothConnectGranted(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ContextCompat.checkSelfPermission(
                appContext, Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED

    /** Starts routing for a Live session. Safe to call twice. */
    @Synchronized
    fun start() {
        if (!guard.begin()) return
        val manager = audioManager()
        if (manager == null) {
            activeRoute = NovaAudioRouteLogic.Route.PHONE
            return
        }
        val granted = bluetoothConnectGranted()
        if (Build.VERSION.SDK_INT >= 31) {
            startCommunicationDevice(manager, granted)
        } else {
            startSco(manager)
        }
    }

    private fun startCommunicationDevice(
        manager: AudioManager,
        granted: Boolean
    ) {
        if (Build.VERSION.SDK_INT < 31) return
        val devices = runCatching {
            manager.availableCommunicationDevices
        }.getOrDefault(emptyList())
        val types = devices.map { it.type }.toSet()
        val route = NovaAudioRouteLogic.decide(
            Build.VERSION.SDK_INT, granted, types
        )
        if (route !=
            NovaAudioRouteLogic.Route.COMMUNICATION_DEVICE
        ) {
            activeRoute = NovaAudioRouteLogic.Route.PHONE
            return
        }
        val preferred = NovaAudioRouteLogic.preferredType(types)
        val device: AudioDeviceInfo? =
            devices.firstOrNull { it.type == preferred }
                ?: devices.firstOrNull {
                    it.type ==
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type ==
                        AudioDeviceInfo.TYPE_BLE_HEADSET
                }
        if (device == null) {
            activeRoute = NovaAudioRouteLogic.Route.PHONE
            return
        }
        val listener =
            AudioManager.OnCommunicationDeviceChangedListener { }
        deviceListener = listener
        runCatching {
            manager.addOnCommunicationDeviceChangedListener(
                ContextCompat.getMainExecutor(appContext), listener
            )
        }
        runCatching {
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
        }
        val ok = runCatching {
            manager.setCommunicationDevice(device)
        }.getOrDefault(false)
        activeRoute = if (ok) {
            NovaAudioRouteLogic.Route.COMMUNICATION_DEVICE
        } else {
            NovaAudioRouteLogic.Route.PHONE
        }
        if (!ok) restoreNormalMode(manager)
    }

    @Suppress("DEPRECATION")
    private fun startSco(manager: AudioManager) {
        val types = runCatching {
            manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .map { it.type }.toSet()
        }.getOrDefault(emptySet())
        val route = NovaAudioRouteLogic.decide(
            Build.VERSION.SDK_INT, true, types
        )
        val scoAvailable = runCatching {
            manager.isBluetoothScoAvailableOffCall
        }.getOrDefault(false)
        if (route != NovaAudioRouteLogic.Route.SCO ||
            !scoAvailable
        ) {
            activeRoute = NovaAudioRouteLogic.Route.PHONE
            return
        }
        runCatching {
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            manager.startBluetoothSco()
            manager.isBluetoothScoOn = true
        }
        activeRoute = NovaAudioRouteLogic.Route.SCO
    }

    private fun restoreNormalMode(manager: AudioManager) {
        runCatching { manager.mode = AudioManager.MODE_NORMAL }
    }

    /**
     * Idempotent teardown — safe in finally{}, on session end,
     * error or emergency stop, any number of times.
     */
    @Synchronized
    fun stop() {
        if (!guard.end()) return
        val manager = audioManager()
        try {
            if (manager != null) {
                if (Build.VERSION.SDK_INT >= 31) {
                    deviceListener?.let { listener ->
                        runCatching {
                            manager
                                .removeOnCommunicationDeviceChangedListener(
                                    listener
                                )
                        }
                    }
                    runCatching {
                        manager.clearCommunicationDevice()
                    }
                } else {
                    @Suppress("DEPRECATION")
                    runCatching {
                        manager.stopBluetoothSco()
                        manager.isBluetoothScoOn = false
                    }
                }
                restoreNormalMode(manager)
            }
        } finally {
            deviceListener = null
            activeRoute = NovaAudioRouteLogic.Route.PHONE
            runCatching { onAbandonFocus() }
        }
    }
}
