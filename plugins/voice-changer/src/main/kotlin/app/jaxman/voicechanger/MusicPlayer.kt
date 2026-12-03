package app.jaxman.voicechanger

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import java.nio.ByteOrder

/**
 * "Play into call": decodes an audio file from the phone and feeds it into the mic, mixed with
 * your voice, so everyone in the call hears it. With headphones on, you hear it too.
 */
object MusicPlayer {
    enum class State { Idle, Playing, Paused }

    @Volatile var state = State.Idle
        private set
    @Volatile var title: String = ""
        private set
    @Volatile var error: String? = null
        private set
    @Volatile var positionMs = 0L
        private set
    @Volatile var durationMs = 0L
        private set
    @Volatile var volume = 0.6f
        private set

    private var thread: Thread? = null
    @Volatile private var generation = 0
    var onChange: (() -> Unit)? = null

    fun setVolume(v: Float) {
        volume = v.coerceIn(0f, 2f)
        runCatching { Native.musicVolume(volume) }
    }

    fun play(ctx: Context, uri: Uri) {
        stop()
        val gen = ++generation
        title = displayName(ctx, uri)
        error = null
        positionMs = 0
        durationMs = 0
        state = State.Playing
        runCatching { Native.musicVolume(volume) }
        val app = ctx.applicationContext
        thread = Thread({ decode(app, uri, gen) }, "VoiceChanger-Music").apply { isDaemon = true; start() }
        onChange?.invoke()
    }

    fun togglePause() {
        state = when (state) {
            State.Playing -> { runCatching { Native.musicClear() }; State.Paused }
            State.Paused -> State.Playing
            State.Idle -> State.Idle
        }
        onChange?.invoke()
    }

    fun stop() {
        generation++
        state = State.Idle
        runCatching { Native.musicClear() }
        thread = null
        onChange?.invoke()
    }

    private fun displayName(ctx: Context, uri: Uri): String = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.substringBeforeLast('.') ?: "Song"

    private fun decode(ctx: Context, uri: Uri, gen: Int) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var local: AudioTrack? = null
        try {
            extractor.setDataSource(ctx, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("no audio in that file")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            if (format.containsKey(MediaFormat.KEY_DURATION)) durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime).apply { configure(format, null, null, 0); start() }

            val outRate = runCatching { Native.aiRate() }.getOrDefault(48000).coerceIn(8000, 48000)
            var srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            var resampler = Resampler(srcRate, outRate)

            if (Monitor.headphonesConnected(ctx)) local = localTrack(outRate)

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone && gen == generation) {
                if (state == State.Paused) { Thread.sleep(50); continue }
                // Keep about half a second queued so the call never runs dry.
                if (runCatching { Native.musicPending() }.getOrDefault(0) > outRate / 2) { Thread.sleep(20); continue }

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        srcRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        resampler = Resampler(srcRate, outRate)
                    }
                    outIdx >= 0 -> {
                        val out = codec.getOutputBuffer(outIdx)!!.order(ByteOrder.nativeOrder())
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        val mono = toMono(out, pcmEncoding, channels)
                        codec.releaseOutputBuffer(outIdx, false)
                        positionMs = info.presentationTimeUs / 1000
                        val samples = resampler.run(mono)
                        push(samples, gen)
                        local?.write(samples, 0, samples.size, AudioTrack.WRITE_NON_BLOCKING)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        onChange?.invoke()
                    }
                }
            }
            // Let the last bit play out before marking the song as done.
            while (gen == generation && runCatching { Native.musicPending() }.getOrDefault(0) > 0) Thread.sleep(50)
            if (gen == generation) { state = State.Idle; onChange?.invoke() }
        } catch (t: Throwable) {
            if (gen == generation) {
                error = "Couldn't play: ${t.message ?: t.javaClass.simpleName}"
                state = State.Idle
                onChange?.invoke()
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { local?.stop() }
            runCatching { local?.release() }
        }
    }

    private fun push(samples: FloatArray, gen: Int) {
        var off = 0
        while (off < samples.size && gen == generation) {
            if (state == State.Paused) { Thread.sleep(50); continue }
            val part = if (off == 0) samples else samples.copyOfRange(off, samples.size)
            val wrote = runCatching { Native.musicPush(part, part.size) }.getOrDefault(0)
            off += wrote
            if (off < samples.size) Thread.sleep(20)
        }
    }

    private fun toMono(buf: java.nio.ByteBuffer, encoding: Int, channels: Int): FloatArray {
        val ch = channels.coerceAtLeast(1)
        return if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val fb = buf.asFloatBuffer()
            val frames = fb.remaining() / ch
            FloatArray(frames) { i -> var s = 0f; for (c in 0 until ch) s += fb.get(i * ch + c); s / ch }
        } else {
            val sb = buf.asShortBuffer()
            val frames = sb.remaining() / ch
            FloatArray(frames) { i -> var s = 0f; for (c in 0 until ch) s += sb.get(i * ch + c) / 32768f; s / ch }
        }
    }

    private fun localTrack(rate: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
            .setBufferSizeInBytes(maxOf(min, rate * 4))
            .build().apply { play() }
    }

    /** Streaming linear resampler that keeps its position between chunks. */
    private class Resampler(private val from: Int, private val to: Int) {
        private var pos = 0.0
        private var last = 0f
        fun run(x: FloatArray): FloatArray {
            if (from == to || x.isEmpty()) return x
            val step = from.toDouble() / to
            val out = FloatArray(((x.size - pos) / step).toInt() + 2)
            var n = 0
            while (pos < x.size && n < out.size) {
                val i0 = pos.toInt()
                val a = if (i0 == 0) last else x[i0 - 1]
                val b = x[minOf(i0, x.size - 1)]
                out[n++] = a + (b - a) * (pos - i0).toFloat()
                pos += step
            }
            pos -= x.size
            last = x[x.size - 1]
            return out.copyOf(n)
        }
    }
}
