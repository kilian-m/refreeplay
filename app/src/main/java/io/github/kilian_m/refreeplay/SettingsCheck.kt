package io.github.kilian_m.refreeplay

import android.content.res.Resources

/** Settings as chosen in the dialog, before they are checked and applied. */
data class SettingsDraft(
    val cameraKey: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val quality: Int,
    val replayText: String,
    val delayText: String,
    /** Prefs.MODE_… */
    val mode: Int,
) {
    val replaySeconds: Float? get() = parseSeconds(replayText)
    val delaySeconds: Float? get() = parseSeconds(delayText)

    /** The bitrate of this phone's own video with these settings. */
    val bitrate: Int get() = estimateBitrate(width, height, fps, quality)
}

/** Why settings can't be used. */
sealed interface SettingsProblem {
    data class ReplayLength(val min: Float, val max: Float) : SettingsProblem
    data class Delay(val max: Float) : SettingsProblem
    data class DelayLongerThanReplay(val delay: Float, val replay: Float) : SettingsProblem

    /** A buffer of [seconds] would [need] more bytes than the [budget]; only [fittingSeconds] fit. */
    data class Memory(
        val seconds: Float,
        val need: Long,
        val budget: Long,
        /** The budget is one camera's share of the memory. */
        val shared: Boolean,
        val fittingSeconds: Int,
    ) : SettingsProblem

    /** In one or two sentences. */
    fun text(res: Resources): String = when (this) {
        is ReplayLength -> res.getString(R.string.problem_replay_length, formatSeconds(min), formatSeconds(max))
        is Delay -> res.getString(R.string.problem_delay, formatSeconds(max))
        is DelayLongerThanReplay -> res.getString(R.string.problem_delay_longer, formatSeconds(delay), formatSeconds(replay))
        is Memory -> res.getString(
            if (shared) R.string.problem_memory_each else R.string.problem_memory,
            formatSeconds(seconds), res.formatBytes(need), res.formatBytes(budget), fittingSeconds,
        )
    }
}

object SettingsCheck {
    /**
     * What is wrong with [d] on a main phone; null if it is fine. [bitrates] are those of all
     * videos the phone would keep, each in a buffer of at most [budget] bytes.
     */
    fun problem(d: SettingsDraft, bitrates: List<Int>, budget: Long, shared: Boolean): SettingsProblem? {
        if (d.mode == Prefs.MODE_CAMERA) return null // a camera phone keeps no video
        val replay = d.replaySeconds
        val delay = d.delaySeconds
        val minS = BufferSizing.MIN_SECONDS
        val maxS = BufferSizing.MAX_SECONDS
        if (replay == null || replay < minS || replay > maxS) return SettingsProblem.ReplayLength(minS, maxS)
        if (delay == null || delay < 0f || delay > maxS) return SettingsProblem.Delay(maxS)
        if (delay > replay) return SettingsProblem.DelayLongerThanReplay(delay, replay)
        val seconds = BufferSizing.bufferSeconds(replay, delay)
        for (bitrate in bitrates) {
            val need = BufferSizing.bytesFor(bitrate, seconds)
            if (need > budget) {
                return SettingsProblem.Memory(seconds, need, budget, shared, BufferSizing.secondsFitting(budget, bitrate).toInt())
            }
        }
        return null
    }
}
