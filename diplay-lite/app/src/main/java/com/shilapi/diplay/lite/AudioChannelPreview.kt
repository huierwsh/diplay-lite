package com.shilapi.diplay.lite

import android.annotation.TargetApi
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

object AudioChannelPreview {

    private const val FALLBACK_SAMPLE_RATE = 48000
    private const val FALLBACK_DURATION_MS = 600
    private const val FADE_SAMPLES = FALLBACK_SAMPLE_RATE * 10 / 1000
    private const val VOLUME = 0.6f

    private val worker = Thread { loop() }.apply {
        name = "audio-channel-preview"
        isDaemon = true
        start()
    }
    private val generation = AtomicInteger(0)
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var pending: Pair<Int, Boolean>? = null
    @Volatile private var currentTrack: AudioTrack? = null

    fun play(activity: android.app.Activity, stream: Int, media: Boolean) {
        currentActivity = activity
        pending = stream to media
        generation.incrementAndGet()
    }

    fun close() {
        pending = null
        generation.incrementAndGet()
    }

    private fun loop() {
        var playedGeneration = 0
        while (true) {
            val gen = generation.get()
            if (gen != playedGeneration) {

                playedGeneration = gen
                stopTrack()
            }
            val task = pending
            if (task == null) {
                try { Thread.sleep(40) } catch (_: InterruptedException) { return }
                continue
            }
            pending = null
            val activity = currentActivity ?: continue
            playClip(activity, task.first, task.second, gen)
        }
    }

    private fun playClip(activity: android.app.Activity, stream: Int, media: Boolean, gen: Int) {
        val resId = activity.resources.getIdentifier("audio_preview", "raw", activity.packageName)
        if (resId == 0) {
            playTone(activity, stream, media, gen)
            return
        }
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        try {
            val afd = activity.resources.openRawResourceFd(resId) ?: throw IllegalStateException("no afd")
            extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            afd.close()
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    format = f
                    extractor.selectTrack(i)
                    break
                }
            }
            val fmt = format ?: throw IllegalStateException("no audio track")
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            val newCodec = MediaCodec.createDecoderByType(mime)
            codec = newCodec
            newCodec.configure(fmt, null, null, 0)
            newCodec.start()

            val newTrack = buildTrack(stream, media, sampleRate, if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO)
                ?: throw IllegalStateException("track rejected")
            if (newTrack.state != AudioTrack.STATE_INITIALIZED) {
                newTrack.release()
                throw IllegalStateException("track not init")
            }
            track = newTrack
            currentTrack = newTrack
            newTrack.play()

            val inputBuffers = newCodec.inputBuffers
            val outputBuffers = newCodec.outputBuffers
            val info = MediaCodec.BufferInfo()
            var sawInputEOS = false
            var totalFrames = 0L
            while (generation.get() == gen) {
                if (!sawInputEOS) {
                    val inIdx = newCodec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = inputBuffers[inIdx]
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            newCodec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEOS = true
                        } else {
                            newCodec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = newCodec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    val out = outputBuffers[outIdx]
                    if (out != null && info.size > 0) {
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        val shorts = info.size / 2
                        val pcm = ShortArray(shorts)
                        out.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
                        totalFrames += (shorts / channels).toLong()
                        newTrack.write(pcm, 0, shorts)
                    }
                    newCodec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            if (generation.get() == gen) {

                var waited = 0L
                while (generation.get() == gen && waited < 3_000) {
                    val head = newTrack.playbackHeadPosition.toLong()
                    if (head >= totalFrames) break
                    Thread.sleep(50)
                    waited += 50
                }
            }
        } catch (_: Exception) {
            stopTrack()
            playTone(activity, stream, media, gen)
            return
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
        if (generation.get() == gen && currentTrack === track) stopTrack()
    }

    private fun playTone(activity: android.app.Activity, stream: Int, media: Boolean, gen: Int) {
        val track = try {
            buildTrack(stream, media, FALLBACK_SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO)
        } catch (error: Exception) {
            notifyUnavailable(activity, stream)
            return
        } ?: run {
            notifyUnavailable(activity, stream)
            return
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            notifyUnavailable(activity, stream)
            return
        }
        currentTrack = track
        val samples = FALLBACK_SAMPLE_RATE * FALLBACK_DURATION_MS / 1000
        val pcm = ShortArray(samples)
        for (i in 0 until samples) {
            val envelope = when {
                i < FADE_SAMPLES -> i.toFloat() / FADE_SAMPLES
                i >= samples - FADE_SAMPLES -> (samples - i).toFloat() / FADE_SAMPLES
                else -> 1f
            }
            pcm[i] = (sin(2.0 * PI * 880.0 * i / FALLBACK_SAMPLE_RATE) * VOLUME * envelope * Short.MAX_VALUE).toInt().toShort()
        }
        val written = track.write(pcm, 0, samples)
        if (written < 0) {
            stopTrack()
            notifyUnavailable(activity, stream)
            return
        }
        track.play()

        handler.postDelayed({
            if (generation.get() == gen && currentTrack === track) stopTrack()
        }, (FALLBACK_DURATION_MS + 120).toLong())
    }

    private fun buildTrack(stream: Int, media: Boolean, sampleRate: Int, channelMask: Int): AudioTrack? {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
        if (minBuffer <= 0) return null
        return if (stream <= 0) {

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                buildUsageTrack(media, sampleRate, channelMask, minBuffer)
            } else {
                buildLegacyTrack(sampleRate, channelMask, minBuffer)
            }
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(stream, sampleRate, channelMask, encoding, minBuffer, AudioTrack.MODE_STREAM)
        }
    }

    @TargetApi(23)
    private fun buildUsageTrack(
        media: Boolean,
        sampleRate: Int,
        channelMask: Int,
        minBuffer: Int,
    ): AudioTrack {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val usage = if (media) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        val contentType = if (media) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SPEECH
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(contentType).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(channelMask).setEncoding(encoding).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuffer)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun buildLegacyTrack(
        sampleRate: Int,
        channelMask: Int,
        minBuffer: Int,
    ): AudioTrack {
        return AudioTrack(
            AudioManager.STREAM_MUSIC,
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuffer,
            AudioTrack.MODE_STREAM,
        )
    }

    private fun stopTrack() {
        val track = currentTrack ?: return
        currentTrack = null
        try {
            track.stop()
        } catch (_: IllegalStateException) {
        }
        try {
            track.release()
        } catch (_: Exception) {
        }
    }

    private fun notifyUnavailable(activity: android.app.Activity, stream: Int) {
        handler.post {
            if (!activity.isFinishing) {
                Toast.makeText(activity, "通道 $stream 试听不可用（该 ROM 拒绝此音频流）", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @Volatile var currentActivity: android.app.Activity? = null
}
