package io.github.kilian_m.refreeplay

import android.content.res.Resources

/**
 * One camera whose video the main phone keeps: its own ([peer] is null) or a camera phone's.
 * Only touched on the main thread; the buffer has its own lock.
 */
class Feed(
    val peer: StreamReceiver.Peer?,
    /** 0 for this phone's own camera, then 1, 2, … in the order the camera phones joined. */
    val number: Int,
) {
    val buffer = FrameRingBuffer()

    /** A camera phone's video as it announced it; null before its first stream. */
    var remoteMeta: StreamMeta? = null

    /** Buffer generation in which the buffer was full once (status shows "ready" from then on). */
    var readyGeneration = -1

    // For the frame rate and data rate in the status line.
    var lastFrames = 0L
    var lastBytes = 0L
    var fps = 0.0
    var mbit = 0.0

    /** "This phone", "Camera 1", "Camera 2", … */
    fun name(res: Resources): String =
        if (peer == null) res.getString(R.string.feed_this_phone) else res.getString(R.string.feed_camera, number)

    /** The text of the button that switches to another camera. */
    fun switchLabel(res: Resources): String = res.getString(R.string.feed_switch, name(res))
}

/** One camera's part of an open replay. Its snapshot stays pinned in the buffer until the replay is closed. */
class ReplayClip(val feed: Feed, val mp4: VirtualMp4, val rotation: Int) {
    val snapshot: ReplaySnapshot get() = mp4.snapshot

    /** See [ReplaySnapshot.anchorNs]. */
    val anchorNs: Long = mp4.snapshot.anchorNs()

    /** When the last frame left its encoder, on this phone's clock. */
    val endNs: Long get() = snapshot.endPtsUs * 1000 + anchorNs
    val seconds: Double get() = (snapshot.endPtsUs - snapshot.startPtsUs) / 1e6
}
