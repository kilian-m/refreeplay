package io.github.kilian_m.refreeplay

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SharedMemory
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/** Index entry for one compressed (H.264) frame stored in the buffer's memory arena. */
class FrameRef(
    val offset: Long,
    val size: Int,
    val ptsUs: Long,
    val isKey: Boolean,
    /** System.nanoTime() when the frame arrived from the encoder (used by the delayed view). */
    val arrivalNs: Long,
    /** Size in MP4 (length-prefixed) form, see [Avc]. */
    val avccSize: Int,
    /**
     * When the frame left its encoder, on this phone's clock (System.nanoTime()). For a frame from
     * another phone this is earlier than [arrivalNs] by the time it travelled. It places the
     * frames of two cameras on one timeline.
     */
    val timeNs: Long,
)

/** Frames for one clip, starting at a key frame. Pinned in its buffer until [release]. */
class ReplaySnapshot internal constructor(
    /** The buffer holding the frame data. */
    val source: FrameRingBuffer,
    val frames: List<FrameRef>,
    val format: MediaFormat,
    internal val pinPts: Long,
    internal val generation: Int,
) {
    val startPtsUs: Long get() = frames.first().ptsUs
    val endPtsUs: Long get() = frames.last().ptsUs
    val maxFrameSize: Int = frames.maxOf { it.size }
    val totalBytes: Long = frames.sumOf { it.size.toLong() }

    /**
     * What to add to a frame's timestamp (in ns) to get the time it left its encoder on this
     * phone's clock. Taken from the last frames of the clip, where a replay matters most: earlier
     * interruptions (a replay that was watched, a lost connection) are cut out of the timestamps
     * and would shift the result.
     */
    fun anchorNs(): Long {
        val last = frames.last()
        val lastDiff = last.timeNs - last.ptsUs * 1000
        val diffs = ArrayList<Long>()
        for (i in frames.indices.reversed()) {
            val d = frames[i].timeNs - frames[i].ptsUs * 1000
            if (kotlin.math.abs(d - lastDiff) > 300_000_000L || diffs.size >= 60) break
            diffs.add(d)
        }
        diffs.sort()
        return diffs[diffs.size / 2]
    }

    /** Copies a frame of this snapshot into [dst]. Returns false if the buffer was reset. */
    fun read(f: FrameRef, dst: ByteArray): Boolean = source.read(f, generation, dst)

    /** Pins the frames once more; each [retain] needs its own [release]. Returns false if they are gone. */
    fun retain(): Boolean = source.retain(this)

    fun release() = source.unpin(this)

    /**
     * The part from [fromUs] to [toUs] (relative to the clip start), starting at the key frame at
     * or before [fromUs]. Shares this snapshot's pin.
     */
    fun slice(fromUs: Long, toUs: Long): ReplaySnapshot {
        val base = startPtsUs
        var s = 0
        for (i in frames.indices) {
            if (frames[i].ptsUs - base > fromUs + 500) break
            if (frames[i].isKey) s = i
        }
        var e = s
        while (e + 1 < frames.size && frames[e + 1].ptsUs - base <= toUs + 500) e++
        if (e == s && e + 1 < frames.size) e++
        return ReplaySnapshot(source, frames.subList(s, e + 1).toList(), format, pinPts, generation)
    }
}

/** Frame timestamps and key-frame flags of a written clip. */
class ClipIndex(val ptsUs: LongArray, val keys: BooleanArray)

/**
 * Keeps the last [durationUs] of compressed video.
 *
 * The data lives in native shared memory (not the limited Java heap), split into segments of at
 * most [SEGMENT] bytes so the total can exceed 2 GB. It is written as a circular log; a frame never
 * straddles two segments. A small index of [FrameRef]s describes the frames. Old frames are dropped
 * one GOP (key frame to key frame) at a time, so the buffer always starts with a key frame.
 * Memory pages are only committed when they are first written.
 */
class FrameRingBuffer(
    /** Size of one memory segment (one block can't exceed 2 GB). */
    private val segmentBytes: Int = SEGMENT,
    /** Provides segment number [index] of [size] bytes. Tests use plain memory instead of shared memory. */
    private val allocate: (index: Int, size: Int) -> Segment = ::sharedMemorySegment,
) : FrameSink {
    /** One block of memory and how to give it back. */
    class Segment(val bytes: ByteBuffer, val free: () -> Unit)

    private var arenas: Array<Segment> = emptyArray()
    var capacityBytes = 0L
        private set

    private fun maxFrameBytes(): Long = min(usableBytes / 8, segmentBytes.toLong())

    /** A view of the segment holding [offset], positioned there. */
    private fun view(offset: Long, size: Int): ByteBuffer {
        val d = arenas[(offset / segmentBytes).toInt()].bytes.duplicate()
        val local = (offset % segmentBytes).toInt()
        d.limit(local + size)
        d.position(local)
        return d
    }

    @Volatile
    var durationUs = 0L
        private set

    private val frames = ArrayDeque<FrameRef>()
    private var writePos = 0L
    private var bytes = 0L
    private var format: MediaFormat? = null

    /** Changes whenever the stored frames are discarded; readers must restart then. */
    @Volatile
    var generation = 0
        private set

    // After an interruption, storing resumes at a key frame, with the timestamps shifted by [offsetUs].
    private var awaitKey = false
    private var offsetUs = 0L
    private var lastIntervalUs = 16_667L

    /** Start timestamps of snapshots that are still being read; those frames must not be overwritten. */
    private val pins = ArrayList<Long>()

    private var scratch = ByteArray(0)

    /** True if frames inside the wanted duration had to be dropped for lack of memory recently. */
    val limitedByMemory: Boolean
        get() = lastLimitedNs != 0L && System.nanoTime() - lastLimitedNs < 10_000_000_000L

    @Volatile
    private var lastLimitedNs = 0L

    /**
     * The part of the memory the circular log currently uses. It starts at the estimated need and
     * grows (up to [capacityBytes]) when the real bitrate is higher, so the buffer still holds the
     * whole duration. Memory beyond it is never touched, so it doesn't cost anything.
     */
    @Volatile
    var usableBytes = 0L
        private set

    /** Allocates fresh memory (pages are committed only when written) and sets the duration. Discards all stored frames. */
    @Synchronized
    fun configure(capacity: Long, usable: Long, durationUs: Long, resetFormat: Boolean) {
        run {
            // Always fresh memory: pages written for an earlier, longer buffer would stay in use otherwise.
            freeArena()
            val count = ((capacity + segmentBytes - 1) / segmentBytes).toInt()
            val newArenas = ArrayList<Segment>()
            try {
                for (i in 0 until count) {
                    val size = min(segmentBytes.toLong(), capacity - i.toLong() * segmentBytes).toInt()
                    newArenas.add(allocate(i, size))
                }
            } catch (e: Throwable) {
                newArenas.forEach { it.free() }
                throw e
            }
            arenas = newArenas.toTypedArray()
            capacityBytes = capacity
        }
        this.durationUs = durationUs
        usableBytes = usable.coerceIn(min(capacityBytes, 16L shl 20), capacityBytes)
        if (resetFormat) format = null
        resetIndex()
    }

    @Synchronized
    fun release() {
        freeArena()
        resetIndex()
    }

    private fun freeArena() {
        arenas.forEach { it.free() }
        arenas = emptyArray()
        capacityBytes = 0
    }

    private fun resetIndex() {
        frames.clear()
        writePos = 0L
        leftFrom = 0
        leftTo = 0
        bytes = 0
        awaitKey = false
        offsetUs = 0
        pins.clear()
        lastLimitedNs = 0L
        generation++
    }

    @Synchronized
    override fun setFormat(f: MediaFormat) {
        format = f
    }

    @Synchronized
    fun currentFormat(): MediaFormat? = format

    /**
     * The video was interrupted (the stream reconnected): storing resumes at the next key frame,
     * with timestamps shifted so that it continues right after the last stored frame.
     */
    @Synchronized
    fun continueAfterGap() {
        if (frames.isNotEmpty()) awaitKey = true
    }

    /**
     * Stores one encoded frame; [src] is positioned at the frame data. [encodedNs] is when it left
     * its encoder on this phone's clock, or 0 for "just now".
     */
    @Synchronized
    override fun add(src: ByteBuffer, size: Int, rawPtsUs: Long, isKey: Boolean, encodedNs: Long) {
        if (arenas.isEmpty()) return
        if (size <= 0 || size > maxFrameBytes()) {
            awaitKey = true
            return
        }
        if (awaitKey) {
            if (!isKey) return
            awaitKey = false
            if (frames.isNotEmpty()) offsetUs = rawPtsUs - (frames.last().ptsUs + lastIntervalUs)
        }
        if (frames.isEmpty() && !isKey) return
        val pts = rawPtsUs - offsetUs
        if (frames.isNotEmpty()) {
            val delta = pts - frames.last().ptsUs
            if (delta <= 0) return
            if (delta < 200_000) lastIntervalUs = delta
        }
        val pos = reserve(size, pts)
        if (pos < 0) {
            // No space without overwriting a clip that is being watched or saved, which comes
            // first: skip until the next key frame. The status line shows that memory is full.
            awaitKey = true
            lastLimitedNs = System.nanoTime()
            return
        }
        if (scratch.size < size) scratch = ByteArray(size + (size shr 2))
        src.get(scratch, 0, size)
        view(pos, size).put(scratch, 0, size)
        val now = System.nanoTime()
        frames.addLast(FrameRef(pos, size, pts, isKey, now, Avc.avccSize(scratch, size), if (encodedNs != 0L) encodedNs else now))
        bytes += size
        trimByTime()
    }

    private fun minPin(): Long = pins.minOrNull() ?: Long.MAX_VALUE

    private fun evictHead(newPts: Long): Boolean {
        val h = frames.firstOrNull() ?: return false
        if (h.ptsUs >= minPin()) return false
        if (h.ptsUs > newPts - durationUs) lastLimitedNs = System.nanoTime()
        frames.removeFirst()
        bytes -= h.size
        return true
    }

    /** Finds room for [n] bytes, evicting the oldest frames if needed. Returns -1 if impossible. */
    private fun reserve(n: Int, newPts: Long): Long {
        var p = writePos
        var limit = usableBytes
        var segEnd = min((p / segmentBytes + 1) * segmentBytes, limit)
        if (p + n > segEnd && segEnd >= limit && limit < capacityBytes) {
            // About to wrap around while the oldest frame is still needed: the video needs more
            // memory than estimated, or a clip that is being watched or saved must stay. Use more
            // of the reserved memory instead of dropping frames.
            val head = frames.firstOrNull()
            if (head != null && (head.ptsUs > newPts - durationUs || head.ptsUs >= minPin())) {
                limit = min(capacityBytes, max(limit + limit / 4, p + n))
                usableBytes = limit
                segEnd = min((p / segmentBytes + 1) * segmentBytes, limit)
            }
        }
        if (p + n > segEnd) {
            // Skip the rest of this segment (to the next one, or wrap around to the start):
            // frames still stored in the skipped part are the oldest ones and must go first.
            while (frames.isNotEmpty() && frames.first().offset in p until segEnd) {
                if (!evictHead(newPts)) return reserveBeyond(p, n, newPts)
            }
            if (segEnd >= limit) {
                // Wrapping around. Frames that were left behind by [reserveBeyond] are older than
                // the ones at the start of the memory, so they go before those are overwritten.
                while (frames.isNotEmpty() && frames.first().offset in leftFrom until leftTo) {
                    if (!evictHead(newPts)) return -1
                }
                leftFrom = 0
                leftTo = 0
                p = 0L
            } else {
                p = segEnd
            }
        }
        while (frames.isNotEmpty()) {
            val h = frames.first()
            if (h.offset >= p + n || h.offset + h.size <= p) break
            if (!evictHead(newPts)) return reserveBeyond(p, n, newPts)
        }
        // A clip must start with a key frame: frames left over from a partly evicted GOP are useless.
        while (frames.isNotEmpty() && !frames.first().isKey) {
            if (!evictHead(newPts)) break
        }
        writePos = p + n
        return p
    }

    // The part of the memory that [reserveBeyond] left behind, until the log wraps around next.
    private var leftFrom = 0L
    private var leftTo = 0L

    /**
     * The oldest frame lies right ahead of the write position and belongs to a clip that is being
     * watched or saved. Instead of stopping there, the log goes on in memory it has not used yet,
     * beyond everything stored. Returns -1 if there is none.
     */
    private fun reserveBeyond(p: Long, n: Int, newPts: Long): Long {
        val head = frames.firstOrNull() ?: return -1
        val end = usableBytes
        // Not twice before wrapping around. Room for two frames: the first place may be too close
        // to the end of a segment.
        if (leftTo != 0L || head.offset < p || end + 2L * n > capacityBytes) return -1
        leftFrom = head.offset
        leftTo = end
        usableBytes = min(capacityBytes, max(end + end / 4, end + 2L * n))
        writePos = end
        return reserve(n, newPts)
    }

    private fun trimByTime() {
        val cutoff = frames.last().ptsUs - durationUs
        val pin = minPin()
        while (frames.first().ptsUs < cutoff) {
            var nextKey = -1
            for (i in 1 until frames.size) {
                if (frames[i].isKey) {
                    nextKey = i
                    break
                }
            }
            if (nextKey < 0 || frames[nextKey].ptsUs > cutoff) break
            if (frames[nextKey - 1].ptsUs >= pin) break
            repeat(nextKey) { bytes -= frames.removeFirst().size }
        }
    }

    @Synchronized
    fun bufferedUs(): Long = if (frames.size < 2) 0 else frames.last().ptsUs - frames.first().ptsUs

    @Synchronized
    fun bufferedBytes(): Long = bytes

    /** Returns the frames covering (at least) the last [durationUs], starting at a key frame, and pins them. */
    @Synchronized
    fun snapshot(durationUs: Long): ReplaySnapshot? {
        val fmt = format ?: return null
        if (frames.size < 2) return null
        val target = frames.last().ptsUs - durationUs
        var start = 0
        for (i in frames.indices) {
            val f = frames[i]
            if (f.ptsUs > target) break
            if (f.isKey) start = i
        }
        val list = ArrayList(frames.subList(start, frames.size))
        pins.add(list.first().ptsUs)
        return ReplaySnapshot(this, list, fmt, list.first().ptsUs, generation)
    }

    @Synchronized
    fun unpin(s: ReplaySnapshot) {
        if (s.generation == generation) pins.remove(s.pinPts)
        if (releaseWhenUnpinned && pins.isEmpty()) release()
    }

    private var releaseWhenUnpinned = false

    /** Frees the memory as soon as no snapshot of this buffer is in use any more. */
    @Synchronized
    fun releaseWhenUnpinned() {
        releaseWhenUnpinned = true
        if (pins.isEmpty()) release()
    }

    /**
     * Copies the frames of [s] into a new buffer of their own and returns a pinned snapshot of
     * the copy. The original snapshot is not released. Free the copy with [releaseWhenUnpinned].
     */
    fun copyOf(s: ReplaySnapshot): ReplaySnapshot? {
        val copy = FrameRingBuffer(segmentBytes, allocate)
        // Room for all frames, plus what may be left unused at the end of each segment.
        val slack = (s.totalBytes / segmentBytes + 2) * s.maxFrameSize
        val size = maxOf(s.totalBytes + slack, s.maxFrameSize * 8L + slack)
        copy.configure(size, size, Long.MAX_VALUE / 4, true)
        copy.setFormat(s.format)
        for (f in s.frames) {
            if (!copy.addCopy(s, f)) {
                copy.release()
                return null
            }
        }
        val snap = copy.snapshot(Long.MAX_VALUE / 4)
        if (snap == null || snap.frames.size != s.frames.size) {
            copy.release()
            return null
        }
        copy.releaseWhenUnpinned = true
        return snap
    }

    /**
     * Appends frame [f] of the pinned snapshot [from], memory to memory. A replay opens only after
     * its clip is copied, so this must be quick: nothing is looked at, all is known from [f].
     */
    @Synchronized
    private fun addCopy(from: ReplaySnapshot, f: FrameRef): Boolean {
        val pos = reserve(f.size, f.ptsUs)
        if (pos < 0) return false
        if (from.source.readInto(f, from.generation, view(pos, f.size)) != f.size) return false
        frames.addLast(FrameRef(pos, f.size, f.ptsUs, f.isKey, f.arrivalNs, f.avccSize, f.timeNs))
        bytes += f.size
        return true
    }

    /** Pins a snapshot once more (each [retain] needs its own [unpin]). Returns false if it is gone. */
    @Synchronized
    fun retain(s: ReplaySnapshot): Boolean {
        if (s.generation != generation) return false
        pins.add(s.pinPts)
        return true
    }

    /** Copies a pinned frame into [dst]. Returns false if the buffer was reset meanwhile. */
    @Synchronized
    fun read(f: FrameRef, generation: Int, dst: ByteArray): Boolean {
        if (generation != this.generation || arenas.isEmpty()) return false
        view(f.offset, f.size).get(dst, 0, f.size)
        return true
    }

    // ------------------------------------------------------------- live readers (delayed view)

    /** Copies a frame into [dst] if it is still stored. Returns the size, or -1 if it is gone. */
    @Synchronized
    fun readInto(f: FrameRef, generation: Int, dst: ByteBuffer): Int {
        if (generation != this.generation || arenas.isEmpty()) return -1
        if (frames.isEmpty() || f.ptsUs < frames.first().ptsUs) return -1
        if (dst.remaining() < f.size) return -1
        dst.put(view(f.offset, f.size))
        return f.size
    }

    /** The newest key frame that arrived at or before [arrivalNs]. */
    @Synchronized
    fun keyFrameArrivedBy(arrivalNs: Long): FrameRef? {
        var result: FrameRef? = null
        for (f in frames) {
            if (f.arrivalNs > arrivalNs) break
            if (f.isKey) result = f
        }
        return result
    }

    @Synchronized
    fun oldestArrivalNs(): Long? = frames.firstOrNull()?.arrivalNs

    /** The first frame with a timestamp greater than [ptsUs]. */
    @Synchronized
    fun nextAfter(ptsUs: Long): FrameRef? {
        var lo = 0
        var hi = frames.size - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (frames[mid].ptsUs > ptsUs) {
                ans = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return if (ans >= 0) frames[ans] else null
    }

    companion object {
        /** Size of one shared-memory segment (one block can't exceed 2 GB). */
        const val SEGMENT = 256 shl 20

        /** Native shared memory, outside the limited Java heap. */
        private fun sharedMemorySegment(index: Int, size: Int): Segment {
            val memory = SharedMemory.create("refreeplay-buffer-$index", size)
            val map = try {
                memory.mapReadWrite()
            } catch (e: Throwable) {
                memory.close()
                throw e
            }
            return Segment(map) {
                SharedMemory.unmap(map)
                memory.close()
            }
        }
    }
}

object Mp4Writer {
    /**
     * Writes a pinned snapshot into [muxer] (copying samples, no re-encoding) and releases the muxer.
     * With [audio], the sound recorded at the same time goes into the file too.
     * Returns the timestamps (relative to the clip start) and key-frame flags of all frames.
     */
    fun write(snapshot: ReplaySnapshot, muxer: MediaMuxer, rotationDegrees: Int, audio: AudioClip? = null): ClipIndex {
        var started = false
        try {
            muxer.setOrientationHint(rotationDegrees)
            val track = muxer.addTrack(snapshot.format)
            val sound = audio?.samplesFor(snapshot).orEmpty()
            // A video without sound is better than none, should the file not take the sound.
            val soundTrack = if (sound.isEmpty()) -1 else runCatching { muxer.addTrack(audio!!.format) }.getOrDefault(-1)
            muxer.start()
            started = true
            val info = MediaCodec.BufferInfo()
            val tmp = ByteArray(snapshot.maxFrameSize)
            val pts = LongArray(snapshot.frames.size)
            val keys = BooleanArray(snapshot.frames.size)
            var last = -1L
            // Sound and picture are written in the order of their timestamps, so players find
            // them next to each other in the file.
            var s = 0
            fun writeSoundUpTo(ptsUs: Long) {
                if (soundTrack < 0) return
                while (s < sound.size && sound[s].ptsUs <= ptsUs) {
                    val data = sound[s].frame.data
                    info.set(0, data.size, sound[s].ptsUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(soundTrack, ByteBuffer.wrap(data), info)
                    s++
                }
            }
            snapshot.frames.forEachIndexed { i, f ->
                if (!snapshot.read(f, tmp)) error("The buffer was reset while saving.")
                var rel = f.ptsUs - snapshot.startPtsUs
                if (rel <= last) rel = last + 1
                last = rel
                pts[i] = rel
                keys[i] = f.isKey
                writeSoundUpTo(rel)
                info.set(0, f.size, rel, if (f.isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(track, ByteBuffer.wrap(tmp, 0, f.size), info)
            }
            writeSoundUpTo(Long.MAX_VALUE)
            muxer.stop()
            started = false
            return ClipIndex(pts, keys)
        } finally {
            if (started) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    fun write(snapshot: ReplaySnapshot, file: File, rotationDegrees: Int, audio: AudioClip? = null): ClipIndex {
        file.delete()
        return write(snapshot, MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4), rotationDegrees, audio)
    }
}

