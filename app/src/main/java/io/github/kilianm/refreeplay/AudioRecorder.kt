package io.github.kilianm.refreeplay

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One compressed (AAC) piece of sound, about 21 ms. Never changed once made, so it can be shared. */
class AudioFrame(
    val data: ByteArray,
    /** When it starts, on this phone's clock (System.nanoTime()), like [FrameRef.timeNs]. */
    val timeNs: Long,
    /** Counts the pieces as recorded: two that follow each other without a break differ by 1. */
    val seq: Long,
)

/** The sound an [AudioRecorder] held at one moment, to go into saved videos. */
class AudioClip(val format: MediaFormat, private val frames: List<AudioFrame>, private val frameNs: Long) {

    /** A piece of sound and its timestamp in a video, relative to the video's start. */
    class Sample(val frame: AudioFrame, val ptsUs: Long)

    /**
     * The sound that belongs to [video], whichever camera it is from.
     *
     * A video's timestamps leave out the times when nothing was stored (a replay was watched, a
     * camera phone's connection was lost). So the video is taken one uninterrupted stretch at a
     * time: within a stretch, a frame's timestamp and the time it was recorded differ by a fixed
     * amount, which places the sound. Pieces recorded one after the other also follow each other
     * exactly in the video, as the clock is a little uneven and they would overlap or leave holes.
     */
    fun samplesFor(video: ReplaySnapshot): List<Sample> {
        val out = ArrayList<Sample>()
        val v = video.frames
        if (frames.isEmpty()) return out
        // The earliest timestamp the next piece may have: they must not overlap in the file.
        var nextPtsUs = 0L
        var i = 0
        while (i < v.size) {
            val diffs = ArrayList<Long>()
            var prev = v[i].timeNs - v[i].ptsUs * 1000
            diffs.add(prev)
            var j = i + 1
            while (j < v.size) {
                val d = v[j].timeNs - v[j].ptsUs * 1000
                if (abs(d - prev) > GAP_NS) break
                diffs.add(d)
                prev = d
                j++
            }
            // The middle value: single frames arrive a little early or late.
            diffs.sort()
            val anchorNs = diffs[diffs.size / 2]
            val toNs = v[j - 1].ptsUs * 1000 + anchorNs
            var a = firstAtOrAfter(v[i].ptsUs * 1000 + anchorNs)
            var before: AudioFrame? = null
            var beforeNs = 0L
            while (a < frames.size && frames[a].timeNs <= toNs) {
                val f = frames[a++]
                val byClockNs = f.timeNs - anchorNs - video.startPtsUs * 1000
                val follows = before != null && f.seq == before.seq + 1 && abs(beforeNs + frameNs - byClockNs) < MAX_OFF_NS
                val ns = if (follows) beforeNs + frameNs else byClockNs
                if (ns / 1000 < nextPtsUs) continue
                out.add(Sample(f, ns / 1000))
                nextPtsUs = (ns + frameNs) / 1000 - 1000
                before = f
                beforeNs = ns
            }
            i = j
        }
        return out
    }

    private fun firstAtOrAfter(timeNs: Long): Int {
        var lo = 0
        var hi = frames.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (frames[mid].timeNs < timeNs) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private companion object {
        /** A jump this large between two video frames means the video was interrupted there. */
        const val GAP_NS = 300_000_000L

        /** Sound that would end up this far from where the clock puts it is placed anew. */
        const val MAX_OFF_NS = 50_000_000L
    }
}

/**
 * Records the microphone as AAC and keeps the last [keepUs] of it in memory, next to the video
 * buffers. Only the main phone records sound; it goes into the saved videos of all cameras.
 */
class AudioRecorder(private val onProblem: (String) -> Unit) {
    private val lock = Any()
    private val frames = ArrayDeque<AudioFrame>()
    private var format: MediaFormat? = null
    private var frameNs = 21_333_333L
    private var nextSeq = 0L
    private var worker: Worker? = null

    /** How much sound is kept: as much as the video buffers hold, and a little more. */
    @Volatile
    var keepUs = 60_000_000L

    /** While true, new sound is not kept: like the video buffers while a replay is watched. */
    @Volatile
    var frozen = false

    /** Starts recording. The app must hold the RECORD_AUDIO permission. */
    fun start() {
        if (worker != null) return
        worker = Worker().also { it.start() }
    }

    /** Stops recording and frees the microphone. The sound recorded so far is kept. */
    fun stop() {
        val w = worker ?: return
        worker = null
        w.running = false
        runCatching { w.join(1000) }
    }

    fun clear() = synchronized(lock) { frames.clear() }

    /** All the sound held now, or null if there is none. */
    fun clip(): AudioClip? = synchronized(lock) {
        val f = format ?: return null
        if (frames.isEmpty()) null else AudioClip(f, ArrayList(frames), frameNs)
    }

    /** A new recording begins: its sound doesn't follow the earlier one without a break. */
    private fun setFormat(f: MediaFormat, sampleRate: Int) = synchronized(lock) {
        val ns = SAMPLES_PER_FRAME * 1_000_000_000L / sampleRate
        if (ns != frameNs) frames.clear() // sound of another kind can't go into the same file
        frameNs = ns
        format = f
        nextSeq++
    }

    private fun store(data: ByteArray, timeNs: Long) {
        synchronized(lock) {
            val seq = nextSeq++
            if (frozen) return
            frames.addLast(AudioFrame(data, timeNs, seq))
            val most = keepUs * 1000 / frameNs + 1
            while (frames.size > most) frames.removeFirst()
        }
    }

    private inner class Worker : Thread("AudioRecorder") {
        @Volatile
        var running = true

        override fun run() {
            var record: AudioRecord? = null
            var codec: MediaCodec? = null
            try {
                record = openMicrophone() ?: error("the microphone can't be opened")
                val rate = record.sampleRate
                codec = MediaCodec.createEncoderByType(MIME)
                codec.configure(
                    MediaFormat.createAudioFormat(MIME, rate, 1).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_BYTES * 4)
                    },
                    null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
                )
                codec.start()
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) error("the microphone is in use")
                encode(record, codec, rate)
            } catch (e: Exception) {
                if (running) onProblem(e.message ?: e.toString())
            } finally {
                runCatching { record?.stop() }
                runCatching { record?.release() }
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
            }
        }

        @SuppressLint("MissingPermission") // checked by the caller of start()
        private fun openMicrophone(): AudioRecord? {
            // The camcorder microphone points where the camera looks and isn't tuned for speech.
            for (source in intArrayOf(MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC)) {
                for (rate in intArrayOf(48_000, 44_100)) {
                    val least = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    if (least <= 0) continue
                    // Room for half a second, so nothing is lost when this thread has to wait.
                    val r = runCatching {
                        AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(least * 2, rate))
                    }.getOrNull() ?: continue
                    if (r.state == AudioRecord.STATE_INITIALIZED) return r
                    r.release()
                }
            }
            return null
        }

        private fun encode(record: AudioRecord, codec: MediaCodec, rate: Int) {
            val info = MediaCodec.BufferInfo()
            val nsPerSample = 1e9 / rate
            var samples = 0L
            // The time of sample 0 on this phone's clock. Each read gives an estimate ("now" minus
            // the sound read so far) that can only be late, when this thread had to wait; so the
            // earliest one counts. It may creep later slowly, to follow the microphone's own clock.
            var baseNs = Long.MAX_VALUE
            while (running) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val buf = codec.getInputBuffer(i)!!
                    buf.clear()
                    val n = record.read(buf, min(buf.capacity(), CHUNK_BYTES))
                    if (n < 0) error("the microphone stopped (error $n)")
                    val ptsUs = (samples * 1_000_000.0 / rate).toLong()
                    samples += n / 2
                    val estimate = System.nanoTime() - (samples * nsPerSample).toLong()
                    baseNs = when {
                        baseNs == Long.MAX_VALUE || estimate < baseNs -> estimate
                        estimate - baseNs > 500_000_000L -> estimate // sound was lost in between
                        else -> baseNs + min(estimate - baseNs, 2_000L)
                    }
                    codec.queueInputBuffer(i, 0, n, ptsUs, 0)
                }
                while (true) {
                    val o = codec.dequeueOutputBuffer(info, 0)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        setFormat(codec.outputFormat, rate)
                    } else if (o >= 0) {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val out = codec.getOutputBuffer(o)!!
                            val data = ByteArray(info.size)
                            out.position(info.offset)
                            out.get(data)
                            store(data, baseNs + info.presentationTimeUs * 1000)
                        }
                        codec.releaseOutputBuffer(o, false)
                    } else {
                        break
                    }
                }
            }
        }
    }

    private companion object {
        const val MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        const val BITRATE = 96_000

        /** An AAC frame holds this many samples. */
        const val SAMPLES_PER_FRAME = 1024

        /** One read from the microphone: one AAC frame of 16-bit mono sound. */
        const val CHUNK_BYTES = SAMPLES_PER_FRAME * 2
    }
}
