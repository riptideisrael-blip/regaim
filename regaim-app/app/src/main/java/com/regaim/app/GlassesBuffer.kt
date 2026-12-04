package com.regaim.app

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Keeps the last seconds of the glasses' compressed video (as it arrives, no re-encoding) so a moment can be saved
 * with what happened before the tap. [push] runs on the stream's thread; [save] writes an mp4 from a key frame.
 */
class GlassesBuffer(private val keepUs: Long = 36_000_000L) {
    private class Frame(val data: ByteArray, val ptsUs: Long, val key: Boolean)

    private val frames = ArrayDeque<Frame>()
    private var config: ByteArray? = null
    var hevc: Boolean? = null; private set
    var width = 0; private set
    var height = 0; private set
    var keyFrames = 0L; private set
    var lastKeyGapUs = 0L; private set
    private var lastKeyPts = -1L

    /** Sound from the glasses (16-bit PCM, already decoded by the toolkit). */
    private class Pcm(val data: ByteArray, val ptsUs: Long)
    private val pcm = ArrayDeque<Pcm>()
    var sampleRate = 48_000
    var channels = 1
    var audioChunks = 0L; private set

    @Synchronized
    fun pushAudio(buf: ByteBuffer, ptsUs: Long) {
        val b = buf.duplicate()
        val bytes = ByteArray(b.remaining()); b.get(bytes)
        if (bytes.isEmpty()) return
        audioChunks++
        pcm.addLast(Pcm(bytes, ptsUs))
        while (pcm.size > 1 && ptsUs - pcm.first().ptsUs > keepUs) pcm.removeFirst()
    }

    @Synchronized
    fun push(buf: ByteBuffer, w: Int, h: Int, ptsUs: Long, codecConfig: Boolean) {
        val b = buf.duplicate()
        val bytes = ByteArray(b.remaining()); b.get(bytes)
        width = w; height = h
        if (codecConfig) {
            config = bytes
            if (hevc == null) hevc = guessHevc(bytes)
            return
        }
        if (hevc == null) hevc = guessHevc(bytes)
        val key = isKey(bytes, hevc == true)
        if (key) {
            keyFrames++
            if (lastKeyPts >= 0) lastKeyGapUs = ptsUs - lastKeyPts
            lastKeyPts = ptsUs
            // A key frame may carry its own parameter sets in-band: keep them for the file header.
            if (config == null) extractConfigOf(bytes, hevc == true)?.let { config = it }
        }
        frames.addLast(Frame(bytes, ptsUs, key))
        // Drop old frames, but always keep a key frame at the head (a clip can only start at one).
        while (frames.size > 1 && ptsUs - frames.first().ptsUs > keepUs) {
            val nextKey = frames.indexOfFirst { it.key && ptsUs - it.ptsUs <= keepUs }
            if (nextKey <= 0) break
            repeat(nextKey) { frames.removeFirst() }
        }
    }

    @Synchronized
    fun latestPts(): Long = frames.lastOrNull()?.ptsUs ?: -1L

    /** Writes the frames from the last key frame at or before [fromUs] to [toUs] into [out]. Returns the duration in ms. */
    fun save(fromUs: Long, toUs: Long, out: File): Long {
        val cfg: ByteArray
        val list: List<Frame>
        val isHevc: Boolean
        synchronized(this) {
            cfg = config ?: throw IllegalStateException("no codec config yet")
            isHevc = hevc == true
            val all = frames.toList()
            var start = all.indexOfLast { it.key && it.ptsUs <= fromUs }
            if (start < 0) start = all.indexOfFirst { it.key }
            if (start < 0) throw IllegalStateException("no key frame yet")
            list = all.subList(start, all.size).filter { it.ptsUs <= toUs }
        }
        if (list.isEmpty()) throw IllegalStateException("no frames")
        val t0a = list.first().ptsUs
        val tEnd = list.last().ptsUs
        val sound: List<Pcm> = synchronized(this) { pcm.filter { it.ptsUs >= t0a && it.ptsUs <= tEnd + 100_000 } }
        val aac = try { if (sound.isEmpty()) null else encodeAac(sound, t0a) } catch (_: Exception) { null }
        val mime = if (isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val fmt = MediaFormat.createVideoFormat(mime, width, height)
        val annexB = toAnnexB(cfg)
        if (isHevc) {
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(annexB))
        } else {
            val nals = splitNals(annexB)
            val sps = nals.firstOrNull { (it[startLen(it)].toInt() and 0x1F) == 7 }
            val pps = nals.firstOrNull { (it[startLen(it)].toInt() and 0x1F) == 8 }
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps ?: annexB))
            if (pps != null) fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        }
        val mux = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val track = mux.addTrack(fmt)
            val aTrack = aac?.let { mux.addTrack(it.first) } ?: -1
            mux.start()
            if (aac != null) {
                val ai = MediaCodec.BufferInfo()
                for (o in aac.second) { ai.set(0, o.data.size, o.ptsUs, o.flags); mux.writeSampleData(aTrack, ByteBuffer.wrap(o.data), ai) }
            }
            val t0 = list.first().ptsUs
            val info = MediaCodec.BufferInfo()
            var last = -1L
            for (f in list) {
                val data = toAnnexB(f.data)
                var pts = f.ptsUs - t0
                if (pts <= last) pts = last + 1
                last = pts
                info.set(0, data.size, pts, if (f.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                mux.writeSampleData(track, ByteBuffer.wrap(data), info)
            }
            mux.stop()
            return (list.last().ptsUs - t0) / 1000
        } finally {
            try { mux.release() } catch (_: Exception) {}
        }
    }

    private class Out(val data: ByteArray, val ptsUs: Long, val flags: Int)

    /** PCM → AAC (the format a phone plays everywhere), timed against the clip's first video frame. */
    private fun encodeAac(sound: List<Pcm>, t0: Long): Pair<MediaFormat, List<Out>>? {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        f.setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val outs = ArrayList<Out>()
        var outFmt: MediaFormat? = null
        try {
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            val bytesPerUs = sampleRate * channels * 2 / 1_000_000.0
            // One continuous timeline from the first chunk (gaps are ignored; the glasses send steady audio).
            val all = java.io.ByteArrayOutputStream(); sound.forEach { all.write(it.data) }
            val data = all.toByteArray()
            val startUs = (sound.first().ptsUs - t0).coerceAtLeast(0)
            var pos = 0
            var inputDone = false
            val info = MediaCodec.BufferInfo()
            var guard = 0
            while (guard++ < 100_000) {
                if (!inputDone) {
                    val i = enc.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val ib = enc.getInputBuffer(i)!!
                        ib.clear()
                        val n = minOf(ib.remaining() / 2 * 2, data.size - pos, 4096 * channels)
                        val pts = startUs + (pos / bytesPerUs).toLong()
                        if (n <= 0) { enc.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { ib.put(data, pos, n); enc.queueInputBuffer(i, 0, n, pts, 0); pos += n }
                    }
                }
                val o = enc.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) outFmt = enc.outputFormat
                else if (o >= 0) {
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val ob = enc.getOutputBuffer(o)!!
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size); ob.get(bytes)
                        outs.add(Out(bytes, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME))
                    }
                    enc.releaseOutputBuffer(o, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        } finally {
            try { enc.stop() } catch (_: Exception) {}
            try { enc.release() } catch (_: Exception) {}
        }
        val fm = outFmt ?: return null
        if (outs.isEmpty()) return null
        return fm to outs
    }

    companion object {
        private fun startLen(b: ByteArray): Int = when {
            b.size > 4 && b[0].toInt() == 0 && b[1].toInt() == 0 && b[2].toInt() == 0 && b[3].toInt() == 1 -> 4
            b.size > 3 && b[0].toInt() == 0 && b[1].toInt() == 0 && b[2].toInt() == 1 -> 3
            else -> 0
        }

        private fun isAnnexB(b: ByteArray) = startLen(b) > 0

        /** Length-prefixed (4-byte) NAL units → start codes; Annex-B stays as is. */
        fun toAnnexB(b: ByteArray): ByteArray {
            if (isAnnexB(b)) return b
            val out = java.io.ByteArrayOutputStream(b.size + 16)
            var i = 0
            while (i + 4 <= b.size) {
                val n = ((b[i].toInt() and 0xFF) shl 24) or ((b[i + 1].toInt() and 0xFF) shl 16) or ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
                if (n <= 0 || i + 4 + n > b.size) return b
                out.write(byteArrayOf(0, 0, 0, 1)); out.write(b, i + 4, n)
                i += 4 + n
            }
            return out.toByteArray()
        }

        /** Each NAL unit with its start code. */
        fun splitNals(annexB: ByteArray): List<ByteArray> {
            val starts = ArrayList<Int>()
            var i = 0
            while (i + 3 <= annexB.size) {
                if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 && annexB[i + 2].toInt() == 1) {
                    starts.add(if (i > 0 && annexB[i - 1].toInt() == 0) i - 1 else i); i += 3
                } else i++
            }
            return starts.mapIndexed { k, s -> annexB.copyOfRange(s, if (k + 1 < starts.size) starts[k + 1] else annexB.size) }
        }

        private fun nalTypes(b: ByteArray, hevc: Boolean): List<Int> =
            splitNals(toAnnexB(b)).mapNotNull { n -> val p = startLen(n); if (p < n.size) (if (hevc) (n[p].toInt() shr 1) and 0x3F else n[p].toInt() and 0x1F) else null }

        fun guessHevc(b: ByteArray): Boolean {
            val h = nalTypes(b, true); val a = nalTypes(b, false)
            if (h.any { it in 32..34 }) return true
            if (a.any { it == 7 || it == 8 }) return false
            return true
        }

        fun isKey(b: ByteArray, hevc: Boolean): Boolean =
            nalTypes(b, hevc).any { if (hevc) it in 16..21 else it == 5 }

        private fun extractConfigOf(b: ByteArray, isH: Boolean): ByteArray? {
            val ps = splitNals(toAnnexB(b)).filter { n -> val p = startLen(n); p < n.size && (if (isH) ((n[p].toInt() shr 1) and 0x3F) in 32..34 else (n[p].toInt() and 0x1F) in 7..8) }
            if (ps.isEmpty()) return null
            val out = java.io.ByteArrayOutputStream(); ps.forEach { out.write(it) }; return out.toByteArray()
        }
    }
}
