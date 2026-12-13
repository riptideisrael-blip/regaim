package com.regaim.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Sound only: the glasses as an ordinary Bluetooth microphone (as in a phone call; the camera stays off).
 * Keeps the last seconds of sound in memory; a moment is saved as a short video of a card with the sound,
 * so it plays in the timeline like any other moment.
 */
class GlassesAudio(private val ctx: Context, private val keepSec: Int = 36) {
    private val rate = 16_000
    private val bytesPerSec = rate * 2
    private val ring = ByteArray(keepSec * bytesPerSec)
    private var written = 0L   // total bytes ever written
    private var rec: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var on = false
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var usedSco = false
    var source = ""; private set

    @SuppressLint("MissingPermission")
    fun start() {
        // Route the microphone to the glasses (Bluetooth headset), if they're connected as one.
        var glasses = false
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val dev = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                if (dev != null) { am.mode = AudioManager.MODE_IN_COMMUNICATION; glasses = am.setCommunicationDevice(dev); usedSco = glasses }
            } else {
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoAvailableOffCall) { am.mode = AudioManager.MODE_IN_COMMUNICATION; am.startBluetoothSco(); am.isBluetoothScoOn = true; glasses = true; usedSco = true }
            }
        } catch (_: Exception) {}
        source = if (glasses) L.t("מיקרופון המשקפיים", "the glasses' microphone") else L.t("מיקרופון הטלפון (המשקפיים לא זמינים כמיקרופון)", "the phone's microphone (the glasses aren't available as a mic)")
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, bytesPerSec))
        rec = r
        r.startRecording()
        on = true
        thread = Thread {
            val buf = ByteArray(bytesPerSec / 10)
            while (on) {
                val n = r.read(buf, 0, buf.size)
                if (n > 0) try { recorder?.feed(buf, n) } catch (_: Exception) {}
                if (n > 0) synchronized(this) {
                    var off = 0
                    while (off < n) {
                        val pos = (written % ring.size).toInt()
                        val k = minOf(n - off, ring.size - pos)
                        System.arraycopy(buf, off, ring, pos, k)
                        off += k; written += k
                    }
                }
            }
        }.apply { name = "glasses-audio"; start() }
    }

    /** Seconds of sound recorded so far. */
    fun seconds(): Long = written / bytesPerSec

    fun position(): Long = synchronized(this) { written }

    /** The sound between two positions (bytes since start); only what is still in memory. */
    private fun slice(from: Long, to: Long): ByteArray = synchronized(this) {
        val a = maxOf(from, written - ring.size, 0L)
        val b = minOf(to, written)
        if (b <= a) return ByteArray(0)
        val out = ByteArray((b - a).toInt())
        var i = 0L
        while (i < out.size) {
            val pos = ((a + i) % ring.size).toInt()
            val k = minOf(out.size - i.toInt(), ring.size - pos)
            System.arraycopy(ring, pos, out, i.toInt(), k)
            i += k
        }
        out
    }

    /** Waits for [afterSec] more seconds, then writes [beforeSec] before the tap and [afterSec] after it into [out]. */
    fun saveMoment(tapPos: Long, beforeSec: Int, afterSec: Int, out: File, stillRunning: () -> Boolean): Long {
        val end = tapPos + afterSec.toLong() * bytesPerSec
        var waited = 0
        while (position() < end && waited++ < (afterSec + 5) * 10 && stillRunning()) Thread.sleep(100)
        val pcm = slice(tapPos - beforeSec.toLong() * bytesPerSec, end)
        if (pcm.size < bytesPerSec) throw IllegalStateException(L.t("אין מספיק קול", "Not enough sound"))
        val durUs = pcm.size * 1_000_000L / bytesPerSec
        writeMp4(pcm, durUs, card(Date(System.currentTimeMillis() - afterSec * 1000L)), out)
        return durUs / 1000
    }

    // ---------- a whole conversation, straight into a file ----------

    @Volatile private var recorder: Recorder? = null

    fun startRecording(out: File) { recorder = Recorder(out, card(Date())) }

    /** Ends the recording and finishes the file. Returns its length in ms (0 if nothing was recorded). */
    fun finishRecording(): Long {
        val r = recorder ?: return 0
        recorder = null
        return r.finish()
    }

    fun recordedMs(): Long = recorder?.ms() ?: 0

    /** Encodes the sound as it comes (AAC) next to a card picture repeated once a second, into one mp4. */
    private inner class Recorder(private val out: File, still: Bitmap) {
        private val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        private val mux = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private val key: ByteArray
        private val vFmt: MediaFormat
        private var vt = -1; private var at = -1
        private var started = false
        private var pcmBytes = 0L
        private var nextFrameUs = 0L
        private var lastAudioUs = 0L
        private val info = MediaCodec.BufferInfo()

        init {
            val (f, k) = encodeStill(still); vFmt = f; key = k
            enc.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
        }

        fun ms() = pcmBytes * 1000 / bytesPerSec

        @Synchronized fun feed(pcm: ByteArray, n: Int) {
            var off = 0
            while (off < n) {
                val i = enc.dequeueInputBuffer(5_000)
                if (i < 0) { drain(false); continue }
                val ib = enc.getInputBuffer(i)!!; ib.clear()
                val k = minOf(ib.remaining(), n - off)
                ib.put(pcm, off, k)
                enc.queueInputBuffer(i, 0, k, pcmBytes * 1_000_000L / bytesPerSec, 0)
                pcmBytes += k; off += k
            }
            drain(false)
        }

        private fun drain(end: Boolean) {
            while (true) {
                val o = enc.dequeueOutputBuffer(info, if (end) 10_000 else 0)
                if (o == MediaCodec.INFO_TRY_AGAIN_LATER) { if (end) continue else return }
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    vt = mux.addTrack(vFmt); at = mux.addTrack(enc.outputFormat); mux.start(); started = true
                    continue
                }
                if (o < 0) continue
                if (started && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    val ob = enc.getOutputBuffer(o)!!; ob.position(info.offset); ob.limit(info.offset + info.size)
                    lastAudioUs = info.presentationTimeUs
                    while (nextFrameUs <= lastAudioUs) {
                        val vi = MediaCodec.BufferInfo().apply { set(0, key.size, nextFrameUs, MediaCodec.BUFFER_FLAG_KEY_FRAME) }
                        mux.writeSampleData(vt, ByteBuffer.wrap(key), vi)
                        nextFrameUs += 1_000_000L
                    }
                    mux.writeSampleData(at, ob, info)
                }
                val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                enc.releaseOutputBuffer(o, false)
                if (eos) return
            }
        }

        @Synchronized fun finish(): Long {
            val dur = ms()
            try {
                val i = enc.dequeueInputBuffer(50_000)
                if (i >= 0) enc.queueInputBuffer(i, 0, 0, pcmBytes * 1_000_000L / bytesPerSec, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                drain(true)
            } catch (_: Exception) {}
            try { enc.stop() } catch (_: Exception) {}
            try { enc.release() } catch (_: Exception) {}
            try { if (started) mux.stop() } catch (_: Exception) {}
            try { mux.release() } catch (_: Exception) {}
            return if (started) dur else 0
        }
    }

    fun stop() {
        on = false
        try { thread?.join(500) } catch (_: Exception) {}
        try { rec?.stop() } catch (_: Exception) {}
        try { rec?.release() } catch (_: Exception) {}
        rec = null
        if (usedSco) try {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else { @Suppress("DEPRECATION") run { am.isBluetoothScoOn = false; am.stopBluetoothSco() } }
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
        usedSco = false
    }

    // ---------- the saved file: a card picture + the sound ----------

    private fun card(at: Date): Bitmap {
        val w = 480; val h = 848
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { shader = LinearGradient(0f, 0f, 0f, h.toFloat(), Color.parseColor("#3B2F6B"), Color.parseColor("#1E8C7A"), Shader.TileMode.CLAMP) })
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER }
        p.textSize = 150f; c.drawText("🎙", w / 2f, h * 0.42f, p)
        p.textSize = 44f; c.drawText(L.t("הקלטה", "Recording"), w / 2f, h * 0.58f, p)
        p.textSize = 30f; p.alpha = 210
        c.drawText(SimpleDateFormat("d.M.yyyy · HH:mm", Locale.getDefault()).format(at), w / 2f, h * 0.65f, p)
        return b
    }

    private class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int)

    private fun writeMp4(pcm: ByteArray, durUs: Long, still: Bitmap, out: File) {
        val (aFmt, aSamples) = encodeAac(pcm)
        val (vFmt, key) = encodeStill(still)
        val mux = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val vt = mux.addTrack(vFmt)
            val at = mux.addTrack(aFmt)
            mux.start()
            val info = MediaCodec.BufferInfo()
            // The same picture once a second (each one a key frame), for the length of the sound.
            var t = 0L
            while (t <= durUs) {
                info.set(0, key.size, t, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                mux.writeSampleData(vt, ByteBuffer.wrap(key), info)
                t += 1_000_000L
            }
            for (s in aSamples) { info.set(0, s.data.size, s.ptsUs, s.flags); mux.writeSampleData(at, ByteBuffer.wrap(s.data), info) }
            mux.stop()
        } finally { try { mux.release() } catch (_: Exception) {} }
    }

    private fun encodeAac(pcm: ByteArray): Pair<MediaFormat, List<Sample>> {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val outs = ArrayList<Sample>()
        var fmt: MediaFormat? = null
        try {
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); enc.start()
            var pos = 0; var inDone = false
            val info = MediaCodec.BufferInfo()
            var guard = 0
            while (guard++ < 200_000) {
                if (!inDone) {
                    val i = enc.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val ib = enc.getInputBuffer(i)!!; ib.clear()
                        val n = minOf(ib.remaining() / 2 * 2, pcm.size - pos, 4096)
                        val pts = pos * 1_000_000L / bytesPerSec
                        if (n <= 0) { enc.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { ib.put(pcm, pos, n); enc.queueInputBuffer(i, 0, n, pts, 0); pos += n }
                    }
                }
                val o = enc.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) fmt = enc.outputFormat
                else if (o >= 0) {
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val ob = enc.getOutputBuffer(o)!!; ob.position(info.offset); ob.limit(info.offset + info.size)
                        val d = ByteArray(info.size); ob.get(d); outs.add(Sample(d, info.presentationTimeUs, 0))
                    }
                    enc.releaseOutputBuffer(o, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        } finally { try { enc.stop() } catch (_: Exception) {}; try { enc.release() } catch (_: Exception) {} }
        return (fmt ?: throw IllegalStateException("aac")) to outs
    }

    /** One H.264 key frame of [bmp]. */
    private fun encodeStill(bmp: Bitmap): Pair<MediaFormat, ByteArray> {
        val w = bmp.width; val h = bmp.height
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 1)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var fmt: MediaFormat? = null
        var key: ByteArray? = null
        try {
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); enc.start()
            val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
            var fed = false; var eos = false
            val info = MediaCodec.BufferInfo()
            var guard = 0
            while (guard++ < 2000 && key == null) {
                if (!eos) {
                    val i = enc.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        if (!fed) {
                            val img = enc.getInputImage(i)!!
                            val y = img.planes[0]; val u = img.planes[1]; val v = img.planes[2]
                            for (r in 0 until h) for (c in 0 until w) {
                                val p = px[r * w + c]
                                val R = (p shr 16) and 0xFF; val G = (p shr 8) and 0xFF; val B = p and 0xFF
                                y.buffer.put(r * y.rowStride + c * y.pixelStride, (((66 * R + 129 * G + 25 * B + 128) shr 8) + 16).toByte())
                                if (r % 2 == 0 && c % 2 == 0) {
                                    val ui = (r / 2) * u.rowStride + (c / 2) * u.pixelStride
                                    val vi = (r / 2) * v.rowStride + (c / 2) * v.pixelStride
                                    u.buffer.put(ui, (((-38 * R - 74 * G + 112 * B + 128) shr 8) + 128).toByte())
                                    v.buffer.put(vi, (((112 * R - 94 * G - 18 * B + 128) shr 8) + 128).toByte())
                                }
                            }
                            enc.queueInputBuffer(i, 0, w * h * 3 / 2, 0, 0); fed = true
                        } else { enc.queueInputBuffer(i, 0, 0, 1_000_000, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true }
                    }
                }
                val o = enc.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) fmt = enc.outputFormat
                else if (o >= 0) {
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val ob = enc.getOutputBuffer(o)!!; ob.position(info.offset); ob.limit(info.offset + info.size)
                        key = ByteArray(info.size).also { ob.get(it) }
                    }
                    enc.releaseOutputBuffer(o, false)
                }
            }
        } finally { try { enc.stop() } catch (_: Exception) {}; try { enc.release() } catch (_: Exception) {} }
        return (fmt ?: throw IllegalStateException("avc")) to (key ?: throw IllegalStateException("avc frame"))
    }
}
