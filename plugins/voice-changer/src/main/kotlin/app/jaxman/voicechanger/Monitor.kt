package app.jaxman.voicechanger

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack

/** "Hear yourself": plays your changed voice into your headphones. */
object Monitor {
    @Volatile var on = false
        private set
    private var thread: Thread? = null

    fun headphonesConnected(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }

    /** Returns false if it can't turn on (no headphones). */
    fun setOn(ctx: Context, value: Boolean): Boolean {
        if (value == on) return true
        if (value && !headphonesConnected(ctx)) return false
        on = value
        runCatching { Native.setMonitor(value) }
        if (value) thread = Thread({ play() }, "VoiceChanger-Monitor").apply { isDaemon = true; start() }
        else thread = null
        return true
    }

    private fun play() {
        val rate = runCatching { Native.aiRate() }.getOrDefault(48000).coerceIn(8000, 48000)
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build(),
            )
            .setBufferSizeInBytes(maxOf(minBuf, rate / 10 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        val buf = FloatArray(rate / 10)
        try {
            track.play()
            while (on) {
                val n = runCatching { Native.readMonitor(buf, rate / 12) }.getOrDefault(0)
                if (n > 0) track.write(buf, 0, n, AudioTrack.WRITE_BLOCKING) else Thread.sleep(10)
            }
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }
}
