package com.connor.audiopreamp

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Audio-route visibility. A session-0 (output-mix) AudioEffect is attached
 * to an AudioFlinger output thread; when the set of audio devices changes
 * (Bluetooth connect/disconnect, wired, USB) the active output thread can
 * change too — potentially stranding the effect on a thread nothing plays
 * through. That is the suspected mechanism behind "preamp works on the
 * Edifier earbuds but not the Sony XM3".
 *
 * [snapshot] captures what media currently routes to (plus every connected
 * output sink with its supported sample rates — a 24-bit/96 kHz sink hints
 * at a direct/offload path that bypasses the mixer, where session-0 effects
 * can't apply). [register] reports connect/disconnect as it happens.
 */
object AudioRoutes {

    /** Compact per-device description used in telemetry payloads. */
    private fun info(d: AudioDeviceInfo): Map<String, Any?> = mapOf(
        "type" to typeName(d.type),
        "name" to d.productName?.toString(),
        "address" to d.address,
        "rates" to d.sampleRates.toList(),
        /** Hi-res / LE route: direct-stream bypass territory for session-0
         *  effects (LDAC & LE-audio hi-res never pass the output mix). */
        "hd" to (d.productName?.toString()?.startsWith("LE_") == true ||
            d.sampleRates.any { it > 48000 }),
    )

    /**
     * Current routing state. `media_route` (API 31+) is the ground truth for
     * "which device does media play to right now"; `outputs` is every
     * connected sink; `music_active` says whether the mixer is busy.
     */
    fun snapshot(context: Context): Map<String, Any?> {
        val am = context.getSystemService(AudioManager::class.java)
            ?: return mapOf("error" to "no AudioManager")
        val outputs = runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { info(it) }
        }.getOrDefault(emptyList<Map<String, Any?>>())
        val media = if (Build.VERSION.SDK_INT >= 31) {
            runCatching {
                am.getAudioDevicesForAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build(),
                ).map { info(it) }
            }.getOrDefault(emptyList<Map<String, Any?>>())
        } else {
            emptyList<Map<String, Any?>>()
        }
        return mapOf(
            "media_route" to media,
            "outputs" to outputs,
            "music_active" to am.isMusicActive,
        )
    }

    /** Fires [onChange] (main thread) whenever the device set changes. */
    fun register(context: Context, onChange: (added: List<Map<String, Any?>>, removed: List<Map<String, Any?>>) -> Unit) {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        am.registerAudioDeviceCallback(
            object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    onChange(addedDevices.map { info(it) }, emptyList())
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    onChange(emptyList(), removedDevices.map { info(it) })
                }
            },
            Handler(Looper.getMainLooper()),
        )
    }

    private fun typeName(t: Int): String = when (t) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired_headphones"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt_sco"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bt_a2dp"
        AudioDeviceInfo.TYPE_HDMI -> "hdmi"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "usb_device"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "usb_headset"
        AudioDeviceInfo.TYPE_DOCK -> "dock"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "usb_accessory"
        AudioDeviceInfo.TYPE_TELEPHONY -> "telephony"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "line_analog"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "line_digital"
        AudioDeviceInfo.TYPE_FM_TUNER -> "fm_tuner"
        AudioDeviceInfo.TYPE_BUS -> "bus"
        AudioDeviceInfo.TYPE_HEARING_AID -> "hearing_aid"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "ble_headset"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "ble_speaker"
        else -> "type_$t"
    }
}
