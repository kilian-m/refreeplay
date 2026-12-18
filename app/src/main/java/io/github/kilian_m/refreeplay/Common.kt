package io.github.kilian_m.refreeplay

import android.content.res.Resources
import kotlin.math.abs
import kotlin.math.roundToInt

/** Tag of all log lines of the app. */
const val TAG = "ReFreePlay"

/** Seconds without needless decimals: "20" or "2.5". */
fun formatSeconds(v: Float): String =
    if (abs(v - v.roundToInt()) < 0.05f) v.roundToInt().toString() else "%.1f".format(v)

/** Parses a number of seconds ("2.5" or "2,5"); null if it is not a number. */
fun parseSeconds(text: String): Float? = text.trim().replace(',', '.').toFloatOrNull()

fun Resources.formatBytes(b: Long): String =
    if (b >= 1_000_000_000L) getString(R.string.bytes_gb, b / 1e9) else getString(R.string.bytes_mb, b / 1_000_000)

/** "1920×1080  (1080p)" */
fun Resources.sizeLabel(width: Int, height: Int): String {
    val name = if (height == 2160) getString(R.string.size_4k) else getString(R.string.size_lines, height)
    return getString(R.string.size_label, width, height, name)
}
