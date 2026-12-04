package com.example.carwithin

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.carwithin.vendor.carlife.CarLifeLink

/** Plays PCM streams received from the CarLife MEDIA (9240) and TTS (9241) channels. */
internal class CarLifeAudioPlayer(
    context: Context,
    private val onLog: (String) -> Unit,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var deviceCallbackRegistered = false

    private class Slot(val tts: Boolean) {
        val tag: String get() = if (tts) "TTS" else "MEDIA"
        val defaultSampleRate: Int get() = if (tts) 16000 else 48000
        val defaultChannelMask: Int
            get() = if (tts) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        var track: AudioTrack? = null
        var sampleRate = 0
        var channelMask = 0
        var encoding = 0
        var writeCount = 0L
    }

    private val mediaSlot = Slot(tts = false)
    private val ttsSlot = Slot(tts = true)

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = applyPreferredRoute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = applyPreferredRoute()
    }

    init {
        audioManager?.registerAudioDeviceCallback(deviceCallback, mainHandler)
        deviceCallbackRegistered = audioManager != null
    }

    fun init(tts: Boolean, rawSampleRate: Int, rawChannelConfig: Int, rawSampleFormat: Int) {
        val slot = slotFor(tts)
        val sr = rawSampleRate.takeIf { it in 8000..96000 } ?: slot.defaultSampleRate
        val ch = when (rawChannelConfig) {
            1, AudioFormat.CHANNEL_OUT_MONO -> AudioFormat.CHANNEL_OUT_MONO
            2, AudioFormat.CHANNEL_OUT_STEREO -> AudioFormat.CHANNEL_OUT_STEREO
            else -> slot.defaultChannelMask
        }
        val enc = when (rawSampleFormat) {
            8, AudioFormat.ENCODING_PCM_8BIT -> AudioFormat.ENCODING_PCM_8BIT
            16, AudioFormat.ENCODING_PCM_16BIT -> AudioFormat.ENCODING_PCM_16BIT
            else -> AudioFormat.ENCODING_PCM_16BIT
        }
        synchronized(slot) { prepareLocked(slot, sr, ch, enc) }
    }

    fun write(tts: Boolean, pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val slot = slotFor(tts)
        synchronized(slot) {
            if (slot.track == null) {
                prepareLocked(
                    slot,
                    slot.defaultSampleRate,
                    slot.defaultChannelMask,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            }
            val track = slot.track ?: return
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) runCatching { track.play() }
            val written = runCatching {
                track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            }.getOrElse { -999 }
            slot.writeCount++
            if (slot.writeCount <= 2 || slot.writeCount % 500L == 0L) {
                val routed = runCatching {
                    track.routedDevice?.let { "${it.type}(${it.id})" }
                }.getOrNull() ?: "none"
                Log.i(
                    "CarLifeAudio",
                    "${slot.tag} write#${slot.writeCount} out=$written routed=$routed",
                )
            }
        }
    }

    fun control(tts: Boolean, messageId: Int) {
        val slot = slotFor(tts)
        synchronized(slot) {
            val track = slot.track ?: return
            when (messageId) {
                CarLifeLink.MSG_MEDIA_STOP,
                CarLifeLink.MSG_MEDIA_PAUSE,
                CarLifeLink.MSG_TTS_STOP -> runCatching {
                    track.pause()
                    track.flush()
                }
                CarLifeLink.MSG_MEDIA_RESUME_PLAY -> runCatching { track.play() }
            }
        }
    }

    fun release() {
        if (deviceCallbackRegistered) {
            runCatching { audioManager?.unregisterAudioDeviceCallback(deviceCallback) }
            deviceCallbackRegistered = false
        }
        releaseSlot(mediaSlot)
        releaseSlot(ttsSlot)
    }

    private fun pickPhysicalOutputDevice(): AudioDeviceInfo? {
        val outputs = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return null
        fun findFirst(vararg types: Int): AudioDeviceInfo? =
            outputs.firstOrNull { device -> types.any { it == device.type } }

        val bluetoothTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            intArrayOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
            )
        } else {
            intArrayOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        }
        return findFirst(*bluetoothTypes)
            ?: findFirst(
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
            )
            ?: findFirst(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
    }

    private fun applyPreferredRoute() {
        val target = pickPhysicalOutputDevice() ?: return
        listOf(mediaSlot, ttsSlot).forEach { slot ->
            synchronized(slot) { slot.track?.setPreferredDevice(target) }
        }
        Log.i("CarLifeAudio", "切换物理音频输出：${deviceLabel(target)}")
    }

    private fun slotFor(tts: Boolean): Slot = if (tts) ttsSlot else mediaSlot

    private fun deviceLabel(device: AudioDeviceInfo): String {
        val kind = when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙音响/耳机"
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE -> "USB 音频"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "手机扬声器"
            else -> "设备#${device.type}"
        }
        return "$kind(id=${device.id}, ${device.productName})"
    }

    private fun prepareLocked(slot: Slot, sampleRate: Int, channelMask: Int, encoding: Int) {
        val existing = slot.track
        if (existing != null && slot.sampleRate == sampleRate &&
            slot.channelMask == channelMask && slot.encoding == encoding
        ) {
            pickPhysicalOutputDevice()?.let { existing.setPreferredDevice(it) }
            runCatching {
                existing.flush()
                existing.play()
            }
            return
        }
        releaseTrack(existing)
        slot.track = null
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
        if (minBuffer <= 0) {
            onLog(
                "音频参数不受支持(${slot.tag}): " +
                    "${sampleRate}Hz ch=$channelMask enc=$encoding",
            )
            return
        }
        val usage = if (slot.tts) {
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        } else {
            AudioAttributes.USAGE_MEDIA
        }
        val contentType = if (slot.tts) {
            AudioAttributes.CONTENT_TYPE_SPEECH
        } else {
            AudioAttributes.CONTENT_TYPE_MUSIC
        }
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(contentType)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .setEncoding(encoding)
                        .build(),
                )
                .setBufferSizeInBytes(minBuffer * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrElse {
            onLog("创建音频播放失败(${slot.tag}): ${it.message}")
            return
        }
        val target = pickPhysicalOutputDevice()
        if (target != null) track.setPreferredDevice(target)
        slot.track = track
        slot.sampleRate = sampleRate
        slot.channelMask = channelMask
        slot.encoding = encoding
        slot.writeCount = 0
        runCatching { track.play() }
        val channelName = if (channelMask == AudioFormat.CHANNEL_OUT_MONO) "单声道" else "立体声"
        val deviceDescription = target?.let { deviceLabel(it) } ?: "默认"
        onLog(
            "CarLife ${slot.tag} 音频就绪：" +
                "${sampleRate}Hz $channelName → $deviceDescription",
        )
    }

    private fun releaseSlot(slot: Slot) {
        synchronized(slot) {
            releaseTrack(slot.track)
            slot.track = null
            slot.sampleRate = 0
        }
    }

    private fun releaseTrack(track: AudioTrack?) {
        if (track == null) return
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.release() }
    }
}
