package io.github.kilian_m.refreeplay

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.widget.Toast
import java.io.IOException
import java.net.InetSocketAddress
import kotlin.math.max
import kotlin.math.min

/**
 * Camera phone: finds its main phone. It looks for the main phone's QR code in the camera picture,
 * joins the hotspot the code names, and opens the connection the video is sent over.
 *
 * Everything runs on the main thread, except [connect].
 */
class CameraPhoneLink(
    private val context: Context,
    private val ui: Handler,
    /** The camera preview, in which the QR code is looked for. */
    private val preview: SurfaceView,
    private val host: Host,
) {
    interface Host {
        val isCameraOnly: Boolean
        val cameraActive: Boolean

        /** The message on screen, or null if there is none. */
        val shownMessage: String?
        fun showMessage(text: String)
        fun hideMessage()
    }

    /** How far the camera phone got on its way to the main phone. */
    enum class Progress { LOOKING, JOINING, JOINED, LOST }

    // Read by the sender's thread when it connects.
    @Volatile
    private var hotspotClient: HotspotClient? = null

    @Volatile
    private var pairing: PairingInfo? = null
    private var joinState: HotspotClient.State? = null
    private var rejoinTried = false
    private var scanning = false
    private var scanThread: HandlerThread? = null
    private var scanBitmap: Bitmap? = null

    val progress: Progress
        get() = when {
            pairing == null || joinState == HotspotClient.State.UNAVAILABLE -> Progress.LOOKING
            joinState == HotspotClient.State.LOST -> Progress.LOST
            joinState == null -> Progress.JOINING
            else -> Progress.JOINED
        }

    private val scanTick = object : Runnable {
        override fun run() {
            if (!scanning) return
            val tick = this
            val thread = scanThread
            val w = preview.width
            val h = preview.height
            if (thread == null || !host.cameraActive || w <= 0 || h <= 0 || !preview.holder.surface.isValid) {
                ui.postDelayed(tick, SCAN_RETRY_MS)
                return
            }
            // A copy of the preview picture, at most 1920 pixels wide or high: the code is still
            // readable when it is small in the picture.
            val scale = min(1f, SCAN_MAX_PIXELS / max(w, h))
            val bw = (w * scale).toInt()
            val bh = (h * scale).toInt()
            val bmp = scanBitmap?.takeIf { it.width == bw && it.height == bh }
                ?: Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { scanBitmap = it }
            try {
                PixelCopy.request(preview, bmp, { result ->
                    val text = if (result == PixelCopy.SUCCESS) QrCodes.decode(bmp) else null
                    ui.post {
                        if (scanning && (text == null || !onQrText(text))) ui.postDelayed(tick, SCAN_INTERVAL_MS)
                    }
                }, Handler(thread.looper))
            } catch (e: IllegalArgumentException) {
                ui.postDelayed(tick, SCAN_RETRY_MS)
            }
        }
    }

    /**
     * Called regularly. A camera phone looks for the main phone's QR code in its picture whenever
     * it has no main phone to send to: when it was not paired yet, or the hotspot it knew is gone.
     * That also covers the time it tries to join a lost hotspot again: the main phone may be
     * showing a new code by then.
     */
    fun update() {
        val want = host.isCameraOnly && host.cameraActive && (progress == Progress.LOOKING || progress == Progress.LOST)
        if (want && !scanning) startScan() else if (!want && scanning) stopScan()
        // The camera clears messages when it starts, and the reason for scanning can change.
        val hint = scanHint()
        if (scanning && host.shownMessage != hint) host.showMessage(hint)
    }

    private fun scanHint(): String =
        context.getString(if (joinState == HotspotClient.State.LOST) R.string.hotspot_gone else R.string.scan_hint)

    private fun startScan() {
        if (scanning) return
        scanning = true
        host.showMessage(scanHint())
        if (scanThread == null) scanThread = HandlerThread("QrScan").apply { start() }
        ui.post(scanTick)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        ui.removeCallbacks(scanTick)
        host.hideMessage()
    }

    /** Handles a scanned code. Returns false if it is not a pairing code of this app. */
    fun onQrText(text: String): Boolean {
        val info = PairingInfo.parse(text) ?: return false
        pairing = info
        rejoinTried = false
        joinState = null
        stopScan()
        host.showMessage(context.getString(R.string.joining_hotspot))
        joinHotspot(info)
        return true
    }

    private fun joinHotspot(info: PairingInfo, timeoutMs: Int = 0) {
        val client = hotspotClient ?: HotspotClient(context).also { hotspotClient = it }
        try {
            client.join(info, timeoutMs) { state -> onJoinState(info, state) }
        } catch (e: Exception) {
            Log.w(TAG, "joining the hotspot failed", e)
            joinState = HotspotClient.State.UNAVAILABLE
        }
    }

    private fun onJoinState(info: PairingInfo, state: HotspotClient.State) {
        if (pairing !== info || !host.isCameraOnly) return
        Log.i(TAG, "hotspot ${info.ssid}: $state")
        joinState = state
        when (state) {
            HotspotClient.State.JOINED -> {
                rejoinTried = false
                host.hideMessage()
            }

            // Android does not rejoin on its own: ask once more, for a limited time. The camera
            // phone looks for a new code meanwhile (see update).
            HotspotClient.State.LOST -> if (!rejoinTried) {
                rejoinTried = true
                ui.postDelayed({
                    if (pairing === info && joinState == HotspotClient.State.LOST && host.isCameraOnly) {
                        joinHotspot(info, REJOIN_TIMEOUT_MS)
                    }
                }, REJOIN_DELAY_MS)
            } else {
                joinState = HotspotClient.State.UNAVAILABLE
            }

            // The camera phone scans again (see update); a toast says why.
            HotspotClient.State.UNAVAILABLE -> {
                host.hideMessage()
                Toast.makeText(context, R.string.join_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Sender thread: opens the connection to the main phone, over the hotspot's network. */
    fun connect(): StreamSender.Link {
        val info = pairing ?: throw IOException("not paired yet")
        val client = hotspotClient
        val network = client?.network ?: throw IOException("the main phone's hotspot is not joined")
        var failure: IOException? = null
        for (address in (listOfNotNull(client.gateway) + info.hosts).distinct()) {
            val s = network.socketFactory.createSocket()
            try {
                s.connect(InetSocketAddress(address, info.port), CONNECT_TIMEOUT_MS)
                return StreamSender.Link(s, info.token)
            } catch (e: IOException) {
                runCatching { s.close() }
                failure = e
            }
        }
        throw failure ?: IOException("the main phone's address is not known yet")
    }

    /** This phone stops being a camera phone: leaves the hotspot and forgets the main phone. */
    fun forget() {
        stopScan()
        hotspotClient?.leave()
        hotspotClient = null
        pairing = null
        joinState = null
    }

    /** The app's screen is closed for good. */
    fun destroy() {
        scanning = false
        ui.removeCallbacks(scanTick)
        scanThread?.quitSafely()
        hotspotClient?.leave()
    }

    private companion object {
        /** How long a camera phone tries to join a lost hotspot again before it gives up. */
        const val REJOIN_TIMEOUT_MS = 20_000
        const val REJOIN_DELAY_MS = 2000L
        const val CONNECT_TIMEOUT_MS = 1500
        const val SCAN_INTERVAL_MS = 150L
        const val SCAN_RETRY_MS = 300L
        const val SCAN_MAX_PIXELS = 1920f
    }
}
