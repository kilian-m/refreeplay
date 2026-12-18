package io.github.kilian_m.refreeplay

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.util.Log
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import kotlin.math.min

/**
 * Main phone: opens the hotspot the camera phones join and shows the QR code that tells them how.
 * The code stays on screen (once asked for) until a camera phone connects or it is tapped away.
 *
 * Must be created before the activity is started: it registers for the answer to Android's
 * permission question.
 */
class PairPanel(
    private val activity: AppCompatActivity,
    private val ui: Handler,
    private val panel: View,
    private val qrImage: ImageView,
    private val text: TextView,
    private val host: Host,
) {
    interface Host {
        val isMain: Boolean
        val inReplay: Boolean

        /** Where the camera phones connect to; null while this phone waits for none. */
        val receiver: StreamReceiver?

        /** Cameras this phone keeps video of, its own included. */
        val cameraCount: Int

        /** Shows a message; with [autoHideMs] above 0 it disappears by itself. */
        fun showMessage(text: String, autoHideMs: Long)
    }

    private var hotspot: HotspotHost? = null
    private var credentials: HotspotHost.Credentials? = null
    private var starting = false
    private var permissionAsked = false
    private var wanted = false
    private var shownQrText: String? = null

    /** Testing only: writes the QR code's text to the log. */
    var logPairing = false

    /** Android's permission for opening the hotspot. */
    private val permissionLauncher =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startHotspot() else host.showMessage(activity.getString(R.string.hotspot_permission_needed), 0)
        }

    init {
        panel.setOnClickListener { hide() }
    }

    /** Opens the hotspot (the first time) and shows the QR code. */
    fun show() {
        wanted = true
        startHotspot()
        update()
    }

    fun hide() {
        wanted = false
        update()
    }

    /** Closes the hotspot. */
    fun stop() {
        hotspot?.stop()
        hotspot = null
        credentials = null
        starting = false
        wanted = false
        shownQrText = null
    }

    /** Asks for Android's permission first if needed. */
    private fun startHotspot(retry: Boolean = true) {
        if (!host.isMain || credentials != null || starting) return
        val permission =
            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        if (ContextCompat.checkSelfPermission(activity, permission) != PackageManager.PERMISSION_GRANTED) {
            if (!permissionAsked) {
                permissionAsked = true
                permissionLauncher.launch(permission)
            } else {
                hide()
            }
            return
        }
        starting = true
        val hotspotHost = hotspot ?: HotspotHost(activity).also { hotspot = it }
        hotspotHost.start(
            started = { c ->
                starting = false
                credentials = c
                Log.i(TAG, "hotspot started: ${c.ssid} (${c.security})")
                update()
                // The hotspot's address can appear a moment later; it is part of the code.
                ui.postDelayed({ update() }, RETRY_MS)
            },
            failed = { msg ->
                credentials = null
                Log.w(TAG, "hotspot: $msg")
                if (retry && host.isMain) {
                    // Try once more: when the app's screen was just rebuilt, Android may still be
                    // closing the hotspot of the old one and refuses a second request.
                    ui.postDelayed({
                        starting = false
                        if (!activity.isDestroyed) startHotspot(retry = false)
                    }, RETRY_MS)
                } else {
                    starting = false
                    hide()
                    if (host.isMain && !host.inReplay) {
                        host.showMessage(activity.getString(R.string.hotspot_retry_hint, msg), FAILURE_SHOWN_MS)
                    }
                }
            },
        )
    }

    /** Shows the QR code for camera phones, or hides it. */
    fun update() {
        val r = host.receiver
        if (!host.isMain || host.inReplay || !wanted || r == null) {
            panel.isVisible = false
            return
        }
        val c = credentials
        if (c == null) {
            qrImage.isVisible = false
            text.setText(R.string.hotspot_starting)
        } else {
            val code = PairingInfo(c.ssid, c.passphrase, c.security, HotspotHost.localAddresses(), r.port, r.token).toText()
            if (code != shownQrText) {
                val dm = activity.resources.displayMetrics
                qrImage.setImageBitmap(QrCodes.encode(code, (min(dm.widthPixels, dm.heightPixels) * QR_SHARE).toInt()))
                shownQrText = code
                if (logPairing) Log.i(TAG, "pairing: $code")
            }
            qrImage.isVisible = true
            text.text = listOfNotNull(
                activity.getString(R.string.pair_instructions, c.ssid),
                activity.getString(R.string.pair_many_warning).takeIf { host.cameraCount > 1 },
                activity.getString(R.string.pair_tap_to_close),
            ).joinToString("\n")
        }
        panel.isVisible = true
    }

    private companion object {
        const val RETRY_MS = 1500L
        const val FAILURE_SHOWN_MS = 8000L

        /** Size of the QR code, as a share of the screen's shorter side. */
        const val QR_SHARE = 0.55f
    }
}
