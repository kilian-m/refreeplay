package io.github.kilian_m.refreeplay

import android.annotation.SuppressLint
import android.os.Handler
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.slider.RangeSlider
import io.github.kilian_m.refreeplay.databinding.ActivityMainBinding
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** What the app shows. */
enum class Screen {
    /** The camera picture, live or delayed. */
    LIVE,

    /** A replay with its controls. */
    REPLAY,

    /** A replay with the panel for cutting out a part and saving it. */
    CUTTING,
}

/**
 * The replay screen: plays the clips of an open replay (one for every camera), and cuts and saves
 * parts of them. Which of its views are visible follows the [Screen], see [render].
 */
class ReplayScreen(
    private val activity: AppCompatActivity,
    private val b: ActivityMainBinding,
    private val prefs: Prefs,
    private val saver: ClipSaver,
    private val ui: Handler,
    private val host: Host,
) : ReplayController.Listener {

    interface Host {
        var screen: Screen
        fun exitReplay()

        /** Lets the user choose where [file] is saved. */
        fun chooseSavePlace(file: File)
        fun showMessage(text: String)
        fun toast(text: String)
    }

    private val replay = ReplayController(activity, b.playerView, this)

    /** The open replay: one clip for every camera that has video. */
    private val clips = ArrayList<ReplayClip>()

    /** The clip that is playing. */
    private var clip: ReplayClip? = null

    /** The main phone's sound from the time of the open replay; saved with any of its clips. */
    private var audio: AudioClip? = null

    /** How long before the end of the clip that reaches furthest the playing one ends, in ms. */
    private var endGapMs = 0L

    /** Controls hidden (tap the video) so the whole picture is visible. */
    private var controlsHidden = false
    private var seekBarTracking = false
    private var lastTrim = floatArrayOf(0f, 1f)

    /** While the cut part is previewed: where playback stops (ms), otherwise -1. */
    private var trimPlayEndMs = -1L

    private val cutting: Boolean get() = host.screen == Screen.CUTTING
    private val open: Boolean get() = host.screen != Screen.LIVE

    val isPlaying: Boolean get() = replay.isPlaying

    init {
        setupControls()
        setupTrimPanel()
        setupGestures()
    }

    // ---------------------------------------------------------------- opening and closing

    /** Shows the replay [all], starting with the clip [first]. */
    fun open(all: List<ReplayClip>, first: ReplayClip, sound: AudioClip?) {
        clips.clear()
        clips.addAll(all)
        audio = sound
        controlsHidden = false
        host.screen = Screen.REPLAY
        maybeShowControlsHint()
        updateSpeedButton()
        show(first, 0, play = true)
        updatePlayButton()
    }

    /** Stops playing and lets go of the clips. The host switches to another screen afterwards. */
    fun close() {
        stopTrimPlayback()
        replay.stop()
        clips.forEach { it.snapshot.release() }
        clips.clear()
        clip = null
        audio = null
        controlsHidden = false
    }

    fun release() = replay.release()

    /** Shows the views of this screen that belong to [screen]. */
    fun render(screen: Screen) {
        val shown = screen != Screen.LIVE
        b.playerView.isVisible = shown
        b.replayControls.isVisible = screen == Screen.REPLAY && !controlsHidden
        b.trimPanel.isVisible = screen == Screen.CUTTING && !controlsHidden
        b.replayBadge.isVisible = shown && !controlsHidden
        // Switching cameras is offered when there are two clips, and not while cutting one of them.
        b.btnReplayFeed.isVisible = screen == Screen.REPLAY && !controlsHidden && clips.size > 1
        b.miniBar.isVisible = shown && controlsHidden
    }

    /** Called regularly while the replay is open. */
    fun update() {
        updateProgress()
        checkTrimPlayback()
        if (cutting) updateTrimLabel()
    }

    fun pause() = replay.pause()

    fun togglePlay() = replay.togglePlay()

    // ---------------------------------------------------------------- playing

    /** Plays one camera's clip of the open replay, from [startMs]. */
    private fun show(next: ReplayClip, startMs: Long, play: Boolean) {
        clip = next
        // The time display counts towards the end of the clip that reaches furthest: a camera
        // phone's clip ends a little earlier, by the time its video takes to arrive.
        endGapMs = ((clips.maxOf { it.endNs } - next.endNs) / 1_000_000).coerceAtLeast(0)
        b.replayBadge.text = activity.getString(R.string.replay_badge, next.seconds)
        b.btnReplayFeed.text = next.feed.switchLabel(activity.resources)
        replay.load(next.mp4, prefs.playbackSpeed, startMs, play)
        b.seekBar.max = replay.durationMs.toInt()
        updateProgress()
    }

    /** Several cameras: shows the next one's clip at the same moment. */
    private fun switchFeed() {
        val from = clip ?: return
        if (!open || clips.size < 2) return
        val to = clips[(clips.indexOf(from) + 1) % clips.size]
        closeTrim()
        // The moment on screen, on this phone's clock, and where the other clip has it.
        val momentNs = (from.snapshot.startPtsUs + replay.positionMs() * 1000) * 1000 + from.anchorNs
        val startMs = ((momentNs - to.anchorNs) / 1000 - to.snapshot.startPtsUs) / 1000
        show(to, startMs, replay.isPlaying)
    }

    private fun setupControls() {
        b.btnLive.setOnClickListener { host.exitReplay() }
        b.btnPrevFrame.setOnClickListener { replay.stepFrame(-1) }
        b.btnNextFrame.setOnClickListener { replay.stepFrame(1) }
        b.btnSaveClip.setOnClickListener { openTrim() }
        b.btnReplayFeed.setOnClickListener { switchFeed() }
        b.btnPlay.setOnClickListener { replay.togglePlay() }
        b.btnSpeed.setOnClickListener {
            val i = SPEEDS.indexOfFirst { abs(it - prefs.playbackSpeed) < 0.001f }
            val next = SPEEDS[(i + 1).mod(SPEEDS.size)]
            prefs.playbackSpeed = next
            replay.setSpeed(next)
            updateSpeedButton()
        }
        b.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) replay.scrubTo(progress.toLong())
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                seekBarTracking = true
                replay.pause()
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                seekBarTracking = false
            }
        })
    }

    private fun updateSpeedButton() {
        b.btnSpeed.text = when (prefs.playbackSpeed) {
            1f -> activity.getString(R.string.speed_full)
            0.5f -> activity.getString(R.string.speed_half)
            0.25f -> activity.getString(R.string.speed_quarter)
            0.125f -> activity.getString(R.string.speed_eighth)
            else -> activity.getString(R.string.speed_other, prefs.playbackSpeed)
        }
    }

    private fun updatePlayButton() {
        b.btnPlay.setText(if (replay.isPlaying) R.string.symbol_pause else R.string.symbol_play)
    }

    private fun updateProgress() {
        val pos = replay.positionMs()
        if (!seekBarTracking) b.seekBar.progress = pos.toInt()
        // Time relative to the moment the button was pressed (0.00 = that moment).
        val t = ((pos - replay.durationMs - endGapMs) / 1000.0).let { if (it > -0.005) 0.0 else it }
        val time = activity.getString(R.string.time_seconds, t)
        b.timeText.text = time
        b.frameText.text = activity.getString(R.string.frame_counter, replay.currentFrameIndex() + 1, replay.frameCount)
        if (controlsHidden) {
            val v = b.trimSlider.values
            val end = b.trimSlider.valueTo
            b.miniTime.text = if (cutting) activity.getString(R.string.mini_time_cut, time, v[1] - v[0]) else time
            b.miniProgress.update(
                if (replay.durationMs > 0) pos.toFloat() / replay.durationMs else 0f,
                if (cutting) v[0] / end to v[1] / end else null,
            )
        }
    }

    /** Hides the controls (whole picture visible, thin progress line instead) or shows them again. */
    private fun setControlsHidden(hidden: Boolean) {
        controlsHidden = hidden
        render(host.screen)
        if (open) updateProgress()
    }

    /** Explains the tap gestures the first two times a replay is opened. */
    private fun maybeShowControlsHint() {
        val shown = prefs.controlsHintShown
        if (shown >= 2) return
        prefs.controlsHintShown = shown + 1
        host.toast(activity.getString(R.string.controls_hint))
    }

    override fun onReplayStateChanged() {
        updatePlayButton()
    }

    override fun onReplayError(message: String) {
        host.showMessage(activity.getString(R.string.replay_error, message))
    }

    // ---------------------------------------------------------------- cutting

    private fun setupTrimPanel() {
        b.trimSlider.setMinSeparationValue(MIN_CUT_SECONDS)
        b.trimSlider.addOnChangeListener { s, _, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val v = s.values
            val moved = if (abs(v[0] - lastTrim[0]) >= abs(v[1] - lastTrim[1])) v[0] else v[1]
            lastTrim = floatArrayOf(v[0], v[1])
            replay.scrubTo((moved * 1000).toLong())
            updateTrimLabel()
        }
        b.trimSlider.addOnSliderTouchListener(object : RangeSlider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: RangeSlider) = stopTrimPlayback()
            override fun onStopTrackingTouch(slider: RangeSlider) = snapTrimStart()
        })
        b.btnTrimCancel.setOnClickListener { closeTrim() }
        b.btnTrimSaveAs.setOnClickListener { saveClipAs() }
        b.btnTrimPlay.setOnClickListener { toggleTrimPlayback() }
    }

    private fun openTrim() {
        if (clip == null) return
        replay.pause()
        val dur = max(replay.durationMs / 1000f, 0.5f)
        b.trimSlider.valueFrom = 0f
        b.trimSlider.valueTo = dur
        b.trimSlider.values = listOf(0f, dur)
        lastTrim = floatArrayOf(0f, dur)
        host.screen = Screen.CUTTING
        updateTrimLabel()
    }

    /** Back from the cut panel to the replay controls. Does nothing if the cut panel is not open. */
    fun closeTrim() {
        if (!cutting) return
        stopTrimPlayback()
        controlsHidden = false
        host.screen = Screen.REPLAY
        updateProgress()
    }

    /** Plays exactly the part that will be saved (from the snapped start to the end handle), or stops. */
    private fun toggleTrimPlayback() {
        if (trimPlayEndMs >= 0) {
            stopTrimPlayback()
            return
        }
        snapTrimStart()
        val v = b.trimSlider.values
        trimPlayEndMs = (v[1] * 1000).toLong()
        replay.setSpeed(1f) // the preview always plays at normal speed
        replay.playFrom((v[0] * 1000).toLong())
        b.btnTrimPlay.setText(R.string.trim_stop)
    }

    private fun stopTrimPlayback() {
        replay.pause()
        if (trimPlayEndMs < 0) return
        trimPlayEndMs = -1
        replay.setSpeed(prefs.playbackSpeed) // back to the speed chosen on the replay screen
        b.btnTrimPlay.setText(R.string.trim_play)
    }

    /** Stops the preview at the end handle. */
    private fun checkTrimPlayback() {
        if (trimPlayEndMs < 0) return
        if (replay.positionMs() >= trimPlayEndMs || !replay.isPlaying) {
            val end = trimPlayEndMs
            stopTrimPlayback()
            replay.scrubTo(end) // show exactly the last frame that will be saved
        }
    }

    /** Moves the start handle back to the nearest key frame, where a cut without re-encoding can start. */
    private fun snapTrimStart() {
        val idx = clip?.mp4?.index ?: return
        val v = b.trimSlider.values
        val startUs = (v[0] * 1_000_000).toLong() + 500
        var snapped = 0L
        for (i in idx.ptsUs.indices) {
            if (idx.ptsUs[i] > startUs) break
            if (idx.keys[i]) snapped = idx.ptsUs[i]
        }
        val s = snapped / 1e6f
        if (abs(s - v[0]) > 0.001f) {
            b.trimSlider.values = listOf(s, max(v[1], s + MIN_CUT_SECONDS).coerceAtMost(b.trimSlider.valueTo))
            lastTrim = floatArrayOf(b.trimSlider.values[0], b.trimSlider.values[1])
            replay.scrubTo((s * 1000).toLong())
        }
        updateTrimLabel()
    }

    /** Updates the cut label and moves the playhead to the current video position. */
    private fun updateTrimLabel() {
        val v = b.trimSlider.values
        val end = b.trimSlider.valueTo
        val pos = (replay.positionMs() / 1000f).coerceIn(0f, end)
        b.trimLabel.text = activity.getString(R.string.trim_label, v[0] - end, v[1] - end, v[1] - v[0], pos - end)
        val width = b.trimSlider.trackWidth
        if (width > 0 && end > 0f) {
            val x = b.trimSlider.left + b.trimSlider.trackSidePadding + pos / end * width
            b.trimPlayhead.translationX = x - b.trimPlayhead.width / 2f
        }
    }

    /** The part chosen with the cut sliders, or the whole replay when the cut panel is closed. */
    private fun selectedClip(): ReplaySnapshot? {
        val snap = clip?.snapshot ?: return null
        if (!cutting) return snap
        snapTrimStart()
        val v = b.trimSlider.values
        val whole = v[0] <= 0.001f && v[1] >= b.trimSlider.valueTo - 0.001f
        return if (whole) snap else snap.slice((v[0] * 1_000_000).toLong(), (v[1] * 1_000_000).toLong())
    }

    /** Writes the replay (or the cut part) to a temporary file, then lets the user choose where to save it. */
    private fun saveClipAs() {
        val part = selectedClip() ?: return
        val rotation = clip?.rotation ?: return
        if (!part.retain()) return
        saver.writeTempFile(part, rotation, audio) { result ->
            result.onSuccess { host.chooseSavePlace(it) }
                .onFailure { host.toast(activity.getString(R.string.saving_failed, it.message)) }
        }
    }

    // ---------------------------------------------------------------- gestures

    /**
     * On the replay video (also in the cut view): swipe left/right to scrub finely, tap to hide or
     * show the controls or the cut panel, double-tap to play/pause (in the cut view: play the
     * selected part).
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        val doubleTapMs = ViewConfiguration.getDoubleTapTimeout().toLong()
        val singleTap = Runnable { if (open) setControlsHidden(!controlsHidden) }
        b.playerView.setOnTouchListener(object : View.OnTouchListener {
            var downX = 0f
            var startMs = 0L
            var dragging = false
            var lastTapUp = 0L

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.x
                        startMs = replay.positionMs()
                        dragging = false
                    }

                    MotionEvent.ACTION_MOVE -> drag(v, e)
                    MotionEvent.ACTION_UP -> if (!dragging) {
                        tap()
                        v.performClick()
                    }
                }
                return true
            }

            private fun drag(v: View, e: MotionEvent) {
                if (!dragging && abs(e.x - downX) > slop) {
                    dragging = true
                    if (cutting) stopTrimPlayback() else replay.pause()
                    downX = e.x
                }
                if (dragging) replay.scrubTo(startMs + ((e.x - downX) / v.width * SWIPE_WINDOW_MS).roundToInt())
            }

            private fun tap() {
                val now = SystemClock.uptimeMillis()
                if (now - lastTapUp <= doubleTapMs) {
                    // Double tap: play/pause, and don't toggle the controls.
                    ui.removeCallbacks(singleTap)
                    lastTapUp = 0
                    // In the cut view: play or stop the selected part.
                    if (cutting) toggleTrimPlayback() else replay.togglePlay()
                } else {
                    lastTapUp = now
                    ui.postDelayed(singleTap, doubleTapMs)
                }
            }
        })
    }

    private companion object {
        /** Swiping across the full width of the video moves this much time. */
        const val SWIPE_WINDOW_MS = 4000f
        val SPEEDS = floatArrayOf(1f, 0.5f, 0.25f, 0.125f)

        /** The shortest part that can be cut out. */
        const val MIN_CUT_SECONDS = 0.2f
    }
}
