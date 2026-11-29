package com.malayalam.assistant.service

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.malayalam.assistant.AppGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Dynamic Battery, Charger & Earphones Event Monitor registered inside `AssistantKeepAliveService`:
 *  - Edge-triggered state flags (`battery_low_20`, `battery_critical_10`, `battery_full_100`) so clips
 *    fire ONCE on threshold crossing and NEVER repeat on every 1% drop!
 *  - 5-second debounce on `charger_connected`, `charger_disconnected`, and `audio_device_connected`.
 *  - Gracefully handles `SecurityException` on Android 12+ for `BluetoothDevice.ACTION_ACL_CONNECTED`
 *    without requiring extra runtime permissions.
 *  - Hard Power Gate: returns immediately at line 1 if `!isAssistantEnabledNow`.
 */
class DeviceEventMonitor(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var isRegistered = false

    // Edge-triggered battery state flags
    private var hasFiredLow20 = false
    private var hasFiredCritical10 = false
    private var hasFiredFull100 = false
    private var initializedBatteryBaseline = false

    // Debounce timestamps (5 seconds)
    private var lastChargerEventMs = 0L
    private var lastAudioConnectEventMs = 0L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent?) {
            // Hard Power Gate
            val graph = AppGraph.from(ctx)
            if (!graph.prefs.isAssistantEnabledNow) return
            val action = intent?.action ?: return

            when (action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    if (level < 0) return
                    val pct = ((level * 100f) / scale).toInt()
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                    val isCharging = plugged != 0 ||
                        status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL

                    handleBatteryLevelEdge(graph, pct, isCharging, isInitialStickyBroadcast)
                }

                Intent.ACTION_POWER_CONNECTED -> {
                    if (isInitialStickyBroadcast) return
                    hasFiredLow20 = false
                    hasFiredCritical10 = false
                    val now = System.currentTimeMillis()
                    if (now - lastChargerEventMs < DEBOUNCE_MS) return
                    lastChargerEventMs = now
                    scope.launch {
                        val settings = graph.prefs.snapshot()
                        if (settings.chargerAlertsEnabled && graph.prefs.isAssistantEnabledNow) {
                            graph.incomingMessageReactor.handleSystemEvent(
                                eventKey = "charger_connected",
                                description = "Charger plugged in"
                            )
                        }
                    }
                }

                Intent.ACTION_POWER_DISCONNECTED -> {
                    if (isInitialStickyBroadcast) return
                    hasFiredFull100 = false
                    val now = System.currentTimeMillis()
                    if (now - lastChargerEventMs < DEBOUNCE_MS) return
                    lastChargerEventMs = now
                    scope.launch {
                        val settings = graph.prefs.snapshot()
                        if (settings.chargerAlertsEnabled && graph.prefs.isAssistantEnabledNow) {
                            graph.incomingMessageReactor.handleSystemEvent(
                                eventKey = "charger_disconnected",
                                description = "Charger unplugged"
                            )
                        }
                    }
                }

                Intent.ACTION_HEADSET_PLUG -> {
                    // Ignore initial sticky broadcast when service first starts!
                    if (isInitialStickyBroadcast) return
                    val plugState = intent.getIntExtra("state", 0)
                    if (plugState == 1) {
                        triggerAudioDeviceConnected(graph, "Wired earphones connected")
                    }
                }

                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    if (isInitialStickyBroadcast) return
                    runCatching {
                        triggerAudioDeviceConnected(graph, "Bluetooth audio connected")
                    }
                }
            }
        }
    }

    private fun handleBatteryLevelEdge(
        graph: AppGraph,
        pct: Int,
        isCharging: Boolean,
        isInitialSticky: Boolean
    ) {
        scope.launch {
            val settings = graph.prefs.snapshot()
            if (!settings.isAssistantEnabled) return@launch
            val lowThreshold = settings.batteryLowThresholdPct.coerceIn(10, 30)

            // Reset hysteretic latches first
            if (isCharging || pct > lowThreshold + 5) {
                hasFiredLow20 = false
            }
            if (isCharging || pct > 15) {
                hasFiredCritical10 = false
            }
            if (!isCharging || pct < 95) {
                hasFiredFull100 = false
            }

            // Seed baseline silently on service startup sticky broadcast so toggling Background Mode ON
            // doesn't unexpectedly shout unless a real threshold transition occurs (except 100% full check)
            if (!initializedBatteryBaseline && isInitialSticky) {
                initializedBatteryBaseline = true
                if (!isCharging && pct <= 10) hasFiredCritical10 = true
                if (!isCharging && pct <= lowThreshold) hasFiredLow20 = true
                if (isCharging && pct >= 100) hasFiredFull100 = true
                return@launch
            }
            initializedBatteryBaseline = true

            // 1. Critical <= 10% (not charging)
            if (!isCharging && pct <= 10 && !hasFiredCritical10) {
                hasFiredCritical10 = true
                hasFiredLow20 = true // Avoid double-firing low20 right alongside critical10
                if (settings.batteryCriticalAlertEnabled) {
                    graph.incomingMessageReactor.handleSystemEvent(
                        eventKey = "battery_critical_10",
                        description = "Battery critical at $pct%"
                    )
                }
                return@launch
            }

            // 2. Low <= lowThreshold (default 20%, not charging)
            if (!isCharging && pct <= lowThreshold && !hasFiredLow20) {
                hasFiredLow20 = true
                if (settings.batteryLowAlertEnabled) {
                    graph.incomingMessageReactor.handleSystemEvent(
                        eventKey = "battery_low_20",
                        description = "Battery low at $pct%"
                    )
                }
                return@launch
            }

            // 3. Full 100% while charging
            if (isCharging && pct >= 100 && !hasFiredFull100) {
                hasFiredFull100 = true
                if (settings.batteryFullAlertEnabled) {
                    graph.incomingMessageReactor.handleSystemEvent(
                        eventKey = "battery_full_100",
                        description = "Battery fully charged (100%)"
                    )
                }
            }
        }
    }

    private fun triggerAudioDeviceConnected(graph: AppGraph, desc: String) {
        val now = System.currentTimeMillis()
        if (now - lastAudioConnectEventMs < DEBOUNCE_MS) return
        lastAudioConnectEventMs = now
        scope.launch {
            val settings = graph.prefs.snapshot()
            if (settings.earphonesAlertEnabled && settings.isAssistantEnabled) {
                graph.incomingMessageReactor.handleSystemEvent(
                    eventKey = "audio_device_connected",
                    description = desc
                )
            }
        }
    }

    fun start() {
        if (isRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_HEADSET_PLUG)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            isRegistered = true
        }
        // Register Bluetooth ACL safely in its own filter so SecurityException on strict OEMs never blocks battery/charger!
        runCatching {
            val btFilter = IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED)
            ContextCompat.registerReceiver(
                context,
                btReceiver,
                btFilter,
                ContextCompat.RECEIVER_EXPORTED
            )
            btRegistered = true
        }
    }

    private var btRegistered = false
    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent?) {
            runCatching {
                val graph = AppGraph.from(ctx)
                if (!graph.prefs.isAssistantEnabledNow) return
                if (intent?.action == BluetoothDevice.ACTION_ACL_CONNECTED && !isInitialStickyBroadcast) {
                    triggerAudioDeviceConnected(graph, "Bluetooth audio connected")
                }
            }
        }
    }

    fun stop() {
        if (isRegistered) {
            runCatching { context.unregisterReceiver(receiver) }
            isRegistered = false
        }
        if (btRegistered) {
            runCatching { context.unregisterReceiver(btReceiver) }
            btRegistered = false
        }
        scope.cancel()
    }

    companion object {
        private const val DEBOUNCE_MS = 5_000L
    }
}
