package io.github.kilian_m.refreeplay

import android.text.Editable
import android.text.TextWatcher
import android.util.Size
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.kilian_m.refreeplay.databinding.DialogSettingsBinding
import kotlin.math.min

/**
 * The settings dialogs. A main phone sets everything here, also for its camera phones (under
 * "More cameras"). A camera phone only has the choice to become a main phone again.
 *
 * Changes are applied when a dialog is closed; settings that can't work (e.g. not enough memory)
 * are rejected with a short explanation.
 */
class SettingsDialogs(private val activity: AppCompatActivity, private val host: Host) {
    interface Host {
        val prefs: Prefs
        val catalog: CameraCatalog

        /** The camera setup in use; null while no camera is set up. */
        val config: CaptureConfig?
        val isMain: Boolean
        val feeds: List<Feed>

        /** Seconds each buffer keeps now. */
        val bufferSeconds: Float

        /** Memory one buffer may use now. */
        val bufferBudget: Long

        /** Applies checked settings. */
        fun applySettings(d: SettingsDraft)
        fun addCameraPhone()

        /** What a camera phone's cameras can do; null until it told. */
        fun capabilitiesOf(feed: Feed): CameraRemote.Capabilities?

        /** Sends camera settings to a camera phone. False if it is not connected. */
        fun sendChoice(feed: Feed, choice: CameraRemote.Choice): Boolean
        fun toast(text: String)

        /** A dialog was closed (Android shows its status bar while one is open). */
        fun onDialogClosed()
    }

    private val res = activity.resources
    private val prefs get() = host.prefs
    private val catalog get() = host.catalog

    private fun spinnerAdapter(items: List<String>) =
        ArrayAdapter(activity, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun qualityAdapter() = spinnerAdapter(res.getStringArray(R.array.quality_names).toList())

    private fun dialog() = MaterialAlertDialogBuilder(activity)

    // ---------------------------------------------------------------- memory

    /** The bitrates of all videos this phone would keep with the settings [d]: its own camera's and the camera phones'. */
    private fun keptBitrates(d: SettingsDraft): List<Int> =
        listOf(d.bitrate) + (if (host.isMain) host.feeds.filter { it.peer != null }.mapNotNull { it.remoteMeta?.bitrate } else emptyList())

    /** Memory each kept video may use with the settings [d]: all cameras share the safe maximum. */
    private fun budgetFor(d: SettingsDraft): Long =
        BufferSizing.maxBytes(activity) / (if (host.isMain && d.mode == Prefs.MODE_MAIN) host.feeds.size else 1)

    /** Why [d] can't be used; null if it is fine. */
    fun problem(d: SettingsDraft): SettingsProblem? {
        val budget = budgetFor(d)
        return SettingsCheck.problem(d, keptBitrates(d), budget, shared = budget < BufferSizing.maxBytes(activity))
    }

    /** The line under the settings: how much memory they need. */
    private fun memoryInfo(d: SettingsDraft): String {
        val bitrates = keptBitrates(d)
        val budget = budgetFor(d)
        val parts = ArrayList<String>()
        val replay = d.replaySeconds
        val delay = d.delaySeconds
        if (replay != null && delay != null) {
            val needs = bitrates.map { BufferSizing.bytesFor(it, BufferSizing.bufferSeconds(replay, delay)) }
            val memory = res.getString(R.string.memory_info, res.formatBytes(needs.sum()), res.formatBytes(BufferSizing.maxBytes(activity)))
            parts += if (needs.any { it > budget }) memory + "  " + res.getString(R.string.memory_too_much) else memory
        }
        val longest = min(bitrates.minOf { BufferSizing.secondsFitting(budget, it) }, BufferSizing.MAX_SECONDS)
        parts += res.getString(R.string.max_seconds, longest)
        if (host.feeds.size > 1 && host.isMain) parts += res.getString(R.string.cameras_share, host.feeds.size)
        return parts.joinToString(SEPARATOR)
    }

    // ---------------------------------------------------------------- this phone

    /** Shows the settings, as stored or as [initial] (after they were rejected). */
    fun show(initial: SettingsDraft? = null) {
        val cams = runCatching { catalog.cameras() }.getOrDefault(emptyList())
        if (cams.isEmpty()) {
            host.toast(res.getString(R.string.no_camera))
            return
        }
        val b = DialogSettingsBinding.inflate(activity.layoutInflater)
        val cur = host.config
        var wantW = initial?.width ?: cur?.width ?: prefs.width
        var wantH = initial?.height ?: cur?.height ?: prefs.height
        var wantFps = initial?.fps ?: cur?.fps ?: prefs.fps
        var sizes: List<Size> = emptyList()
        var fpsList: List<FpsOption> = emptyList()

        /** What to do after the dialog was closed and its settings were applied. */
        var afterwards: (() -> Unit)? = null

        fun draft(): SettingsDraft {
            val size = sizes.getOrNull(b.spResolution.selectedItemPosition)
            return SettingsDraft(
                cameraKey = cams[b.spCamera.selectedItemPosition].key,
                width = size?.width ?: wantW,
                height = size?.height ?: wantH,
                fps = fpsList.getOrNull(b.spFps.selectedItemPosition)?.fps ?: wantFps,
                quality = b.spQuality.selectedItemPosition,
                replayText = b.etReplay.text.toString(),
                delayText = b.etDelay.text.toString(),
                mode = b.spMode.selectedItemPosition,
            )
        }

        fun updateInfo() {
            val complete = sizes.getOrNull(b.spResolution.selectedItemPosition) != null &&
                fpsList.getOrNull(b.spFps.selectedItemPosition) != null
            b.infoText.text = when {
                b.spMode.selectedItemPosition == Prefs.MODE_CAMERA -> res.getString(R.string.camera_phone_settings_info)
                !complete -> res.getString(R.string.no_frame_rate)
                else -> memoryInfo(draft())
            }
        }

        fun fillFps() {
            val size = sizes.getOrNull(b.spResolution.selectedItemPosition)
            val cam = cams[b.spCamera.selectedItemPosition]
            fpsList = if (size == null) emptyList() else catalog.fpsOptions(cam, size)
            fillAndSelect(b.spFps, fpsList.map { catalog.label(it) }, fpsList.indexOfFirst { it.fps == wantFps })
            updateInfo()
        }

        fun fillSizes() {
            sizes = catalog.resolutions(cams[b.spCamera.selectedItemPosition])
            fillAndSelect(b.spResolution, sizes.map { res.sizeLabel(it.width, it.height) }, preferredSize(sizes.map { it.width to it.height }, wantW, wantH))
            fillFps()
        }

        fun showGroups() {
            // What the dialog shows follows the choice; the rows of connected camera phones only
            // exist while this phone really is a main phone.
            val main = b.spMode.selectedItemPosition == Prefs.MODE_MAIN
            b.groupCamera.isVisible = main
            b.groupDurations.isVisible = main
            b.cameraPhones.isVisible = main && host.isMain
            b.btnAddCamera.isVisible = main && host.isMain
            b.modeHint.setText(if (main) R.string.mode_main_hint else R.string.mode_camera_hint)
        }

        b.etReplay.setText(initial?.replayText ?: formatSeconds(prefs.replaySeconds))
        b.etDelay.setText(initial?.delayText ?: formatSeconds(prefs.delaySeconds))
        b.spMode.adapter = spinnerAdapter(listOf(res.getString(R.string.mode_main), res.getString(R.string.mode_camera)))
        b.spMode.setSelection(initial?.mode ?: prefs.mode)
        showGroups()
        b.spMode.onItemSelectedListener = SimpleItemSelected {
            showGroups()
            updateInfo()
        }
        b.spCamera.adapter = spinnerAdapter(cams.map { it.label })
        val camKey = initial?.cameraKey ?: cur?.camera?.key ?: prefs.cameraKey
        b.spCamera.setSelection(cams.indexOfFirst { it.key == camKey }.coerceAtLeast(0))
        b.spQuality.adapter = qualityAdapter()
        b.spQuality.setSelection((initial?.quality ?: prefs.quality).coerceIn(0, 2))
        fillSizes()

        b.spCamera.onItemSelectedListener = SimpleItemSelected { fillSizes() }
        b.spResolution.onItemSelectedListener = SimpleItemSelected { pos ->
            sizes.getOrNull(pos)?.let {
                wantW = it.width
                wantH = it.height
            }
            fillFps()
        }
        b.spFps.onItemSelectedListener = SimpleItemSelected { pos ->
            fpsList.getOrNull(pos)?.let { wantFps = it.fps }
            updateInfo()
        }
        b.spQuality.onItemSelectedListener = SimpleItemSelected { updateInfo() }
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updateInfo()
        }
        b.etReplay.addTextChangedListener(watcher)
        b.etDelay.addTextChangedListener(watcher)

        val dialog = dialog()
            .setTitle(R.string.settings)
            .setView(b.root)
            .setOnDismissListener {
                host.onDialogClosed()
                if (!activity.isFinishing && !activity.isDestroyed) {
                    host.applySettings(draft())
                    afterwards?.invoke()
                }
            }
            .create()

        // One row per camera phone: its name and state, and a button for its camera settings.
        for (feed in host.feeds) {
            val peer = feed.peer ?: continue
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(activity).apply {
                text = res.getString(if (peer.connected) R.string.peer_row else R.string.peer_row_offline, feed.name(res), peer.name)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                setText(R.string.camera_settings)
                setOnClickListener {
                    afterwards = { showForCameraPhone(feed) }
                    dialog.dismiss()
                }
            })
            b.cameraPhones.addView(row)
        }
        b.btnAddCamera.setOnClickListener {
            afterwards = { host.addCameraPhone() }
            dialog.dismiss()
        }
        dialog.show()
    }

    // ---------------------------------------------------------------- a camera phone

    /** Main phone: the camera settings of one camera phone. They are sent to it when the dialog is closed. */
    private fun showForCameraPhone(feed: Feed) {
        val peer = feed.peer ?: return
        val caps = host.capabilitiesOf(feed)
        if (caps == null || caps.cameras.isEmpty()) {
            host.toast(res.getString(R.string.no_capabilities_yet, feed.name(res)))
            return
        }
        val d = res.displayMetrics.density
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * d).toInt(), (8 * d).toInt(), (24 * d).toInt(), 0)
        }
        fun row(label: Int): Spinner {
            box.addView(TextView(activity).apply {
                setText(label)
                setPadding(0, (8 * d).toInt(), 0, 0)
            })
            return Spinner(activity).also { box.addView(it, LinearLayout.LayoutParams.MATCH_PARENT, (48 * d).toInt()) }
        }
        val spCamera = row(R.string.label_camera)
        val spResolution = row(R.string.label_resolution)
        val spFps = row(R.string.label_frame_rate)
        val spQuality = row(R.string.label_quality)
        val info = TextView(activity).apply { setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt()) }
        box.addView(info)

        val current = caps.current
        var wantW = current.width
        var wantH = current.height
        var wantFps = current.fps
        fun camera() = caps.cameras[spCamera.selectedItemPosition.coerceIn(0, caps.cameras.size - 1)]
        fun mode() = camera().modes.getOrNull(spResolution.selectedItemPosition)
        fun choice(): CameraRemote.Choice? {
            val m = mode() ?: return null
            val f = m.fps.getOrNull(spFps.selectedItemPosition) ?: return null
            return CameraRemote.Choice(camera().key, m.width, m.height, f.fps, spQuality.selectedItemPosition)
        }

        /** Why the choice can't be used; null if it is fine. */
        fun problem(c: CameraRemote.Choice): String? {
            val seconds = host.bufferSeconds
            val need = BufferSizing.bytesFor(estimateBitrate(c.width, c.height, c.fps, c.quality), seconds)
            val budget = host.bufferBudget
            return if (need <= budget) null
            else res.getString(R.string.problem_memory_remote, formatSeconds(seconds), res.formatBytes(need), res.formatBytes(budget))
        }
        fun updateInfo() {
            val c = choice()
            info.text = when {
                c == null -> res.getString(R.string.no_frame_rate)
                problem(c) != null -> res.getString(R.string.needs_too_much)
                else -> ""
            }
        }
        fun fillFps() {
            val rates = mode()?.fps ?: emptyList()
            fillAndSelect(spFps, rates.map { it.label }, rates.indexOfFirst { it.fps == wantFps })
            updateInfo()
        }
        fun fillSizes() {
            val modes = camera().modes
            fillAndSelect(spResolution, modes.map { res.sizeLabel(it.width, it.height) }, preferredSize(modes.map { it.width to it.height }, wantW, wantH))
            fillFps()
        }
        spCamera.adapter = spinnerAdapter(caps.cameras.map { it.label })
        spCamera.setSelection(caps.cameras.indexOfFirst { it.key == current.cameraKey }.coerceAtLeast(0))
        spQuality.adapter = qualityAdapter()
        spQuality.setSelection(current.quality.coerceIn(0, 2))
        fillSizes()
        spCamera.onItemSelectedListener = SimpleItemSelected { fillSizes() }
        spResolution.onItemSelectedListener = SimpleItemSelected {
            mode()?.let {
                wantW = it.width
                wantH = it.height
            }
            fillFps()
        }
        spFps.onItemSelectedListener = SimpleItemSelected {
            mode()?.fps?.getOrNull(it)?.let { f -> wantFps = f.fps }
            updateInfo()
        }
        spQuality.onItemSelectedListener = SimpleItemSelected { updateInfo() }

        dialog()
            .setTitle(res.getString(R.string.peer_row, feed.name(res), peer.name))
            .setView(ScrollView(activity).apply { addView(box) })
            .setOnDismissListener {
                host.onDialogClosed()
                val c = choice()
                if (activity.isFinishing || activity.isDestroyed || c == null || c == current) return@setOnDismissListener
                val why = problem(c)
                when {
                    why != null -> dialog()
                        .setTitle(R.string.settings_not_applied)
                        .setMessage(why)
                        .setPositiveButton(android.R.string.ok, null)
                        .setOnDismissListener { host.onDialogClosed() }
                        .show()

                    host.sendChoice(feed, c) -> host.toast(res.getString(R.string.sent_to, feed.name(res)))
                    else -> host.toast(res.getString(R.string.peer_not_connected, feed.name(res)))
                }
            }
            .show()
    }

    // ---------------------------------------------------------------- warnings

    /** Tells why the settings [d] were not applied, and offers to change them. */
    fun showNotApplied(problem: SettingsProblem, d: SettingsDraft) {
        dialog()
            .setTitle(R.string.settings_not_applied)
            .setMessage(problem.text(res))
            .setPositiveButton(R.string.change_settings) { _, _ -> show(d) }
            .setNegativeButton(R.string.discard_changes, null)
            .setOnDismissListener { host.onDialogClosed() }
            .show()
    }

    /**
     * Stored settings can need more memory than is safe (set by an older version, on another
     * phone, or via launch extras). They are not changed automatically: the user is warned at
     * every fresh start and can change them or continue anyway.
     */
    fun warnIfStoredSettingsTooLarge() {
        if (activity.isFinishing || activity.isDestroyed) return
        val stored = SettingsDraft(
            cameraKey = prefs.cameraKey ?: "",
            width = prefs.width,
            height = prefs.height,
            fps = prefs.fps,
            quality = prefs.quality,
            replayText = formatSeconds(prefs.replaySeconds),
            delayText = formatSeconds(prefs.delaySeconds),
            mode = prefs.mode,
        )
        val problem = problem(stored) ?: return
        dialog()
            .setTitle(R.string.check_settings_title)
            .setMessage(res.getString(R.string.check_settings_message, problem.text(res)))
            .setPositiveButton(R.string.change_settings) { _, _ -> show() }
            .setNegativeButton(R.string.continue_anyway, null)
            .setOnDismissListener { host.onDialogClosed() }
            .show()
    }

    fun warnAboutManyCameras() {
        dialog()
            .setTitle(R.string.many_cameras_title)
            .setMessage(R.string.many_cameras_message)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { host.onDialogClosed() }
            .show()
    }

    // ---------------------------------------------------------------- helpers

    /** Fills a spinner and selects entry [index], if there is one. */
    private fun fillAndSelect(spinner: Spinner, items: List<String>, index: Int) {
        spinner.adapter = spinnerAdapter(items)
        if (index >= 0) spinner.setSelection(index)
    }

    /** The index of the wanted picture size among [sizes] (width to height), else of 1080p, else -1. */
    private fun preferredSize(sizes: List<Pair<Int, Int>>, width: Int, height: Int): Int {
        val wanted = sizes.indexOf(width to height)
        return if (wanted >= 0) wanted else sizes.indexOf(1920 to 1080)
    }

    private class SimpleItemSelected(val onSelected: (Int) -> Unit) : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = onSelected(position)
        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
    }

    private companion object {
        const val SEPARATOR = "  ·  "
    }
}
