package io.github.kilian_m.refreeplay

import android.media.MediaFormat
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameRingBufferTest {
    private companion object {
        const val FRAME = 100
        const val INTERVAL_US = 10_000L

        /** A key frame every this many frames. */
        const val GOP = 5
    }

    /** A buffer in plain memory; [freed] counts the segments it gave back. */
    private var freed = 0

    private fun buffer(capacity: Long, seconds: Double, segment: Int = 1 shl 20, usable: Long = capacity): FrameRingBuffer =
        FrameRingBuffer(segment) { _, size -> FrameRingBuffer.Segment(ByteBuffer.allocate(size)) { freed++ } }.apply {
            configure(capacity, usable, (seconds * 1_000_000).toLong(), resetFormat = true)
            setFormat(MediaFormat())
        }

    /** The data of frame number [i]: every byte tells which frame it belongs to. */
    private fun data(i: Int, size: Int = FRAME) = ByteArray(size) { (i % 251 + 1).toByte() }

    /** Adds frames [from] until [to] (exclusive), 10 ms apart, with a key frame every [GOP] frames. */
    private fun FrameRingBuffer.addFrames(from: Int, to: Int, size: Int = FRAME) {
        for (i in from until to) add(ByteBuffer.wrap(data(i, size)), size, i * INTERVAL_US, i % GOP == 0)
    }

    private fun ReplaySnapshot.bytesOf(f: FrameRef): ByteArray? {
        val dst = ByteArray(f.size)
        return if (read(f, dst)) dst else null
    }

    /** Frame numbers of a snapshot, worked out from the timestamps. */
    private fun ReplaySnapshot.numbers(): List<Int> = frames.map { (it.ptsUs / INTERVAL_US).toInt() }

    private fun assertIntact(snap: ReplaySnapshot) {
        for (f in snap.frames) {
            val i = (f.ptsUs / INTERVAL_US).toInt()
            assertArrayEquals("frame $i", data(i, f.size), snap.bytesOf(f))
        }
    }

    @Test
    fun nothingIsStoredBeforeTheFirstKeyFrame() {
        val b = buffer(100_000, 10.0)
        b.addFrames(1, 5)
        assertNull(b.snapshot(10_000_000))
        b.addFrames(5, 8)
        assertEquals(listOf(5, 6, 7), b.snapshot(10_000_000)!!.numbers())
    }

    @Test
    fun framesComeBackAsTheyWereStored() {
        val b = buffer(100_000, 10.0)
        b.addFrames(0, 50)
        val snap = b.snapshot(10_000_000)!!
        assertEquals((0 until 50).toList(), snap.numbers())
        assertEquals(50L * FRAME, snap.totalBytes)
        assertEquals(50L * FRAME, b.bufferedBytes())
        assertIntact(snap)
    }

    @Test
    fun onlyTheWantedDurationIsKept() {
        val b = buffer(1_000_000, 1.0)
        b.addFrames(0, 500)
        val snap = b.snapshot(Long.MAX_VALUE / 4)!!
        assertTrue(snap.frames.first().isKey)
        assertEquals(499, snap.numbers().last())
        // At least the duration, at most one group of pictures more.
        val kept = b.bufferedUs()
        assertTrue("kept $kept", kept >= 1_000_000 && kept <= 1_000_000 + GOP * INTERVAL_US)
    }

    @Test
    fun aSnapshotStartsAtTheKeyFrameBeforeTheWantedLength() {
        val b = buffer(1_000_000, 10.0)
        b.addFrames(0, 100)
        // The last 0.22 s start at frame 77, the key frame before is 75.
        assertEquals((75 until 100).toList(), b.snapshot(220_000)!!.numbers())
    }

    @Test
    fun theOldestFramesGoWhenTheMemoryIsFull() {
        val b = buffer(8_000, 100.0)
        b.addFrames(0, 1000)
        val snap = b.snapshot(Long.MAX_VALUE / 4)!!
        assertTrue(snap.frames.first().isKey)
        assertEquals(999, snap.numbers().last())
        assertEquals((snap.numbers().first() until 1000).toList(), snap.numbers())
        assertTrue(snap.totalBytes <= 8_000)
        assertTrue("holds most of the memory", snap.totalBytes >= 6_000)
        assertIntact(snap)
        assertTrue(b.limitedByMemory)
    }

    @Test
    fun aFrameNeverStraddlesTwoSegments() {
        // 250 bytes a segment: two frames fit, the rest of each segment stays unused.
        val b = buffer(8_000, 100.0, segment = 250, usable = 8_000)
        b.addFrames(0, 300, size = 30) // small frames: the largest allowed is an eighth of the memory
        b.addFrames(300, 400, size = 120)
        val snap = b.snapshot(Long.MAX_VALUE / 4)!!
        assertEquals(399, snap.numbers().last())
        for (f in snap.frames) assertEquals(f.offset / 250, (f.offset + f.size - 1) / 250)
        assertIntact(snap)
    }

    @Test
    fun aFrameThatIsTooLargeIsSkippedUntilTheNextKeyFrame() {
        val b = buffer(8_000, 100.0)
        b.addFrames(0, 3)
        b.add(ByteBuffer.wrap(ByteArray(2_000)), 2_000, 3 * INTERVAL_US, false)
        b.addFrames(4, 7)
        // Frame 4 is no key frame and is dropped too; 5 and 6 follow frame 2 without a gap in time.
        val snap = b.snapshot(Long.MAX_VALUE / 4)!!
        assertEquals(listOf(0, 1, 2, 3, 4), snap.numbers())
        assertEquals(listOf(true, false, false, true, false), snap.frames.map { it.isKey })
        assertArrayEquals(data(5), snap.bytesOf(snap.frames[3]))
        assertArrayEquals(data(6), snap.bytesOf(snap.frames[4]))
    }

    @Test
    fun aPinnedClipSurvivesWhileRecordingGoesOn() {
        // Starts with a quarter of the memory and may grow into the rest.
        val b = buffer(40_000, 0.5, usable = 10_000)
        b.addFrames(0, 60)
        val pinned = b.snapshot(Long.MAX_VALUE / 4)!!
        val before = pinned.numbers()
        b.addFrames(60, 300)
        assertEquals(before, pinned.numbers())
        assertIntact(pinned)
        // Recording went on in the memory that was spare.
        assertEquals(299, b.snapshot(100_000)!!.numbers().last())
    }

    @Test
    fun recordingStopsRatherThanOverwritingAPinnedClip() {
        val b = buffer(8_000, 0.3)
        b.addFrames(0, 40)
        val pinned = b.snapshot(Long.MAX_VALUE / 4)!!
        b.addFrames(40, 2000)
        assertIntact(pinned)
        assertTrue(b.limitedByMemory)
        val stopped = b.snapshot(100_000)!!
        assertTrue("stopped before the end", stopped.numbers().last() < 1999)
        stopped.release()

        // Once the clip is released, recording continues at the next key frame.
        pinned.release()
        b.addFrames(2000, 2100)
        val later = b.snapshot(200_000)!!
        assertTrue(later.frames.first().isKey)
        assertArrayEquals(data(2099), later.bytesOf(later.frames.last()))
    }

    @Test
    fun aRetainedClipNeedsEveryRelease() {
        val b = buffer(8_000, 0.3)
        b.addFrames(0, 40)
        val snap = b.snapshot(Long.MAX_VALUE / 4)!!
        assertTrue(snap.retain())
        snap.release()
        b.addFrames(40, 2000)
        assertIntact(snap) // still pinned once
    }

    @Test
    fun aClipOfADiscardedBufferCannotBeRead() {
        val b = buffer(100_000, 10.0)
        b.addFrames(0, 20)
        val snap = b.snapshot(10_000_000)!!
        b.configure(100_000, 100_000, 10_000_000, resetFormat = false)
        assertNull(snap.bytesOf(snap.frames.first()))
        assertFalse(snap.retain())
        assertEquals(0L, b.bufferedBytes())
        snap.release() // must not disturb the new contents
        b.addFrames(0, 10)
        assertNotNull(b.snapshot(10_000_000))
    }

    @Test
    fun timestampsContinueAfterAGap() {
        val b = buffer(100_000, 10.0)
        b.addFrames(0, 10)
        b.continueAfterGap()
        // The stream comes back five seconds later, not on a key frame.
        for (i in 503 until 512) b.add(ByteBuffer.wrap(data(i)), FRAME, i * INTERVAL_US, i % GOP == 0)
        val pts = b.snapshot(Long.MAX_VALUE / 4)!!.frames.map { it.ptsUs }
        // Frames 503 and 504 are dropped; 505 follows frame 9 after one frame interval.
        assertEquals(10 + 7, pts.size)
        assertEquals(9 * INTERVAL_US, pts[9])
        assertEquals(10 * INTERVAL_US, pts[10])
        assertEquals(16 * INTERVAL_US, pts.last())
    }

    @Test
    fun framesThatGoBackInTimeAreIgnored() {
        val b = buffer(100_000, 10.0)
        b.addFrames(0, 10)
        b.add(ByteBuffer.wrap(data(3)), FRAME, 3 * INTERVAL_US, false)
        assertEquals(10, b.snapshot(Long.MAX_VALUE / 4)!!.frames.size)
    }

    @Test
    fun aSliceStartsAtAKeyFrameAndEndsAtTheWantedFrame() {
        val b = buffer(100_000, 10.0)
        b.addFrames(0, 50)
        val snap = b.snapshot(Long.MAX_VALUE / 4)!!
        // 0.12 s to 0.30 s: the key frame at or before frame 12 is 10.
        assertEquals((10..30).toList(), snap.slice(120_000, 300_000).numbers())
        assertEquals((0..49).toList(), snap.slice(0, 490_000).numbers())
        // Never a single frame.
        assertEquals(listOf(45, 46), snap.slice(450_000, 450_000).numbers())
    }

    @Test
    fun aCopyHasTheSameFramesInMemoryOfItsOwn() {
        freed = 0
        val b = buffer(100_000, 10.0, segment = 3_000)
        b.addFrames(0, 60)
        val pinned = b.snapshot(300_000)!!
        val copy = b.copyOf(pinned)!!
        pinned.release()
        assertEquals(pinned.numbers(), copy.numbers())
        assertEquals(pinned.frames.map { it.isKey }, copy.frames.map { it.isKey })

        // The original may be discarded; the copy stays readable.
        b.configure(100_000, 100_000, 10_000_000, resetFormat = false)
        assertIntact(copy)

        // Its memory is given back with the last release.
        val freedBefore = freed
        copy.release()
        assertTrue(freed > freedBefore)
        assertNull(copy.bytesOf(copy.frames.first()))
    }

    @Test
    fun theAnchorTellsWhenTheFramesLeftTheEncoder() {
        val b = buffer(100_000, 10.0)
        // Frames of another phone: encoded 2 s (on this phone's clock) after their timestamp says.
        for (i in 0 until 30) {
            b.add(ByteBuffer.wrap(data(i)), FRAME, i * INTERVAL_US, i % GOP == 0, encodedNs = i * INTERVAL_US * 1000 + 2_000_000_000L)
        }
        assertEquals(2_000_000_000L, b.snapshot(Long.MAX_VALUE / 4)!!.anchorNs())
    }

    @Test
    fun theDelayedViewFindsItsFrames() {
        val b = buffer(100_000, 10.0)
        b.addFrames(0, 23)
        val all = b.snapshot(Long.MAX_VALUE / 4)!!.frames
        assertEquals(all[13].ptsUs, b.nextAfter(all[12].ptsUs)!!.ptsUs)
        assertEquals(all[0].ptsUs, b.nextAfter(-1)!!.ptsUs)
        assertNull(b.nextAfter(all.last().ptsUs))
        // The newest key frame that had arrived by the time frame 22 did is frame 20.
        assertEquals(20 * INTERVAL_US, b.keyFrameArrivedBy(all[22].arrivalNs)!!.ptsUs)
        assertNull(b.keyFrameArrivedBy(all[0].arrivalNs - 1))
        assertEquals(all[0].arrivalNs, b.oldestArrivalNs())

        val dst = ByteBuffer.allocate(FRAME)
        assertEquals(FRAME, b.readInto(all[7], b.generation, dst))
        assertArrayEquals(data(7), dst.array())
        assertEquals(-1, b.readInto(all[7], b.generation + 1, ByteBuffer.allocate(FRAME)))
        assertEquals(-1, b.readInto(all[7], b.generation, ByteBuffer.allocate(FRAME - 1)))
    }
}
