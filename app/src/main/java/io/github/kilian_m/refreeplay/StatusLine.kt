package io.github.kilian_m.refreeplay

import android.content.res.Resources
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The line at the top of the live screen. Written for the user: what is ready, plus warnings only
 * when something is off. It measures frame rates and data rates itself, once a second.
 */
class StatusLine(private val res: Resources) {

    /** What the line tells about, as it is now. */
    class Input(
        /** This phone is a camera phone (it only sends its video). */
        val cameraOnly: Boolean,
        /** This phone's own camera video while it is recorded; null while the camera is stopped. */
        val own: StreamMeta?,
        /** Frames this phone's encoder has produced so far. */
        val encodedFrames: Long,
        val sender: StreamSender?,
        /** All cameras of a main phone, its own first. */
        val feeds: List<Feed>,
        /** The camera on the live screen. */
        val shown: Feed,
        val zoom: Float,
        val replaySeconds: Float,
        /** Camera phone: how far it got on its way to the main phone. */
        val link: CameraPhoneLink.Progress,
    )

    private var lastSampleMs = 0L
    private var lastFrames = 0L
    private var lastLinkBytes = 0L
    private var lastOverflows = 0L
    private var lastOverflowMs = 0L

    /** Frame rate of this phone's own encoder. */
    private var measuredFps = 0.0
    private var linkMbit = 0.0

    /** Recording starts anew: forget the measured frame rate. */
    fun reset() {
        lastSampleMs = 0
        measuredFps = 0.0
    }

    fun text(i: Input): String {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSampleMs >= SAMPLE_MS) measure(i, now)
        val parts = if (i.cameraOnly) cameraPhoneParts(i, now) else mainPhoneParts(i)
        return if (parts == null) res.getString(R.string.status_camera_stopped) else BULLET + parts.joinToString(SEPARATOR)
    }

    private fun measure(i: Input, now: Long) {
        val dt = (now - lastSampleMs).toDouble()
        val first = lastSampleMs == 0L
        // This phone's own camera and, on a camera phone, what it sends.
        val s = i.sender
        val sent = s?.bytesSent?.get() ?: 0
        val own = i.feeds.first().buffer
        if (!first) {
            measuredFps = max(0L, i.encodedFrames - lastFrames) * 1000.0 / dt
            linkMbit = max(0L, sent - lastLinkBytes) * 8.0 / 1000.0 / dt
            Log.d(TAG, "measured %.1f fps, buffer %.1f s, %d kB, using %d MB".format(
                measuredFps, own.bufferedUs() / 1e6, own.bufferedBytes() / 1000, own.usableBytes shr 20) +
                (if (s != null) ", sending %.1f Mbit/s, %d overflows".format(linkMbit, s.overflows.get()) else ""))
        }
        lastFrames = i.encodedFrames
        lastLinkBytes = sent
        val overflows = s?.overflows?.get() ?: 0
        if (overflows > lastOverflows) lastOverflowMs = now
        lastOverflows = overflows
        // Main phone: what arrives from each camera phone.
        for (feed in i.feeds) {
            val peer = feed.peer ?: continue
            val f = peer.framesReceived.get()
            val b = peer.bytesReceived.get()
            if (!first) {
                feed.fps = max(0L, f - feed.lastFrames) * 1000.0 / dt
                feed.mbit = max(0L, b - feed.lastBytes) * 8.0 / 1000.0 / dt
                Log.d(TAG, "%s: %.1f fps, %.1f Mbit/s, buffer %.1f s".format(feed.name(res), feed.fps, feed.mbit, feed.buffer.bufferedUs() / 1e6) +
                    (if (peer.clockRoundTripMs >= 0) ", clocks compared over %.1f ms".format(peer.clockRoundTripMs) else ""))
            }
            feed.lastFrames = f
            feed.lastBytes = b
        }
        lastSampleMs = now
    }

    /** Null while the camera is stopped. */
    private fun cameraPhoneParts(i: Input, now: Long): List<String>? {
        val own = i.own ?: return null
        val parts = ArrayList<String>()
        parts += when {
            i.sender?.connected == true -> res.getString(R.string.status_sending, linkMbit)
            else -> res.getString(
                when (i.link) {
                    CameraPhoneLink.Progress.LOOKING -> R.string.status_looking
                    CameraPhoneLink.Progress.LOST -> R.string.status_hotspot_lost
                    CameraPhoneLink.Progress.JOINING -> R.string.status_joining
                    CameraPhoneLink.Progress.JOINED -> R.string.status_connecting
                }
            )
        }
        if (lastOverflowMs > 0 && now - lastOverflowMs < OVERFLOW_SHOWN_MS) parts += res.getString(R.string.status_slow)
        fpsWarning(measuredFps, own.fps)?.let { parts += it }
        zoom(i)?.let { parts += it }
        return parts
    }

    /** The camera on screen first, then anything wrong with the other cameras. */
    private fun mainPhoneParts(i: Input): List<String> {
        val parts = ArrayList<String>()
        val shown = i.shown
        val peer = shown.peer
        if (peer == null) {
            if (i.own != null) {
                parts += bufferStatus(shown, i.replaySeconds)
                fpsWarning(measuredFps, i.own.fps)?.let { parts += it }
                zoom(i)?.let { parts += it }
            } else {
                parts += res.getString(R.string.status_camera_stopped)
            }
        } else {
            val info = shown.remoteMeta
            if (info != null) {
                parts += bufferStatus(shown, i.replaySeconds)
                if (peer.connected) {
                    parts += res.getString(R.string.status_rate, shown.mbit)
                    fpsWarning(shown.fps, info.fps)?.let { parts += it }
                }
            }
        }
        for (feed in i.feeds) {
            val p = feed.peer ?: continue
            if (!p.connected) parts += res.getString(R.string.status_not_connected, feed.name(res))
        }
        if (i.own != null && peer != null && tooSlow(measuredFps, i.own.fps)) {
            parts += res.getString(R.string.status_own_fps_low, measuredFps.roundToInt(), i.own.fps)
        }
        return parts
    }

    private fun tooSlow(measured: Double, fps: Int): Boolean = measured > 0 && measured < fps * SLOW_SHARE

    private fun fpsWarning(measured: Double, fps: Int): String? =
        if (tooSlow(measured, fps)) res.getString(R.string.status_fps_low, measured.roundToInt(), fps) else null

    private fun zoom(i: Input): String? =
        if (abs(i.zoom - 1f) > 0.01f) res.getString(R.string.status_zoom, i.zoom) else null

    /** How much video of a camera is ready for a replay, and a warning if memory limits it. */
    private fun bufferStatus(feed: Feed, want: Float): String {
        val b = feed.buffer
        val have = b.bufferedUs() / 1e6f
        // Once the buffer was full, stay "ready" (no flipping back to "Recording…"); if it holds
        // a little less for a moment, show the real length instead.
        if (have + 0.3f >= want) feed.readyGeneration = b.generation
        val ready = when {
            feed.readyGeneration != b.generation -> res.getString(R.string.status_recording, have.toInt(), formatSeconds(want))
            have + 0.5f >= want -> res.getString(R.string.status_ready, formatSeconds(want))
            else -> res.getString(R.string.status_ready, have.toInt().toString())
        }
        return if (b.limitedByMemory) ready + SEPARATOR + res.getString(R.string.status_memory_full) else ready
    }

    private companion object {
        const val BULLET = "● "
        const val SEPARATOR = "  ·  "
        const val SAMPLE_MS = 1000
        const val OVERFLOW_SHOWN_MS = 5000

        /** Below this share of the wanted frame rate a warning is shown. */
        const val SLOW_SHARE = 0.85
    }
}
