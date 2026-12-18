package io.github.kilian_m.refreeplay

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import io.github.kilian_m.refreeplay.databinding.ActivityMainBinding
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * The app's one screen. It runs the capture pipeline (camera → encoder → buffer, or → main phone)
 * and the live picture, and decides what is on screen ([screen]). The parts with a job of their
 * own are separate: [ReplayScreen], [SettingsDialogs], [PairPanel], [CameraPhoneLink],
 * [StatusLine] and [ClipSaver].
 */
class MainActivity :
    AppCompatActivity(),
    SurfaceHolder.Callback,
    CameraController.Listener,
    StreamReceiver.Listener,
    ReplayScreen.Host,
    SettingsDialogs.Host,
    PairPanel.Host,
    CameraPhoneLink.Host {

    private companion object {
        /** How often the status line and the replay's time display are brought up to date. */
        const val TICK_MS = 40L

        /** A replay's clip up to this size gets memory of its own, see [prepareClip]. */
        const val REPLAY_COPY_LIMIT = 256L shl 20

        /** Below this a buffer is of no use. */
        const val MIN_BUFFER_BYTES = 16L shl 20

        /** Sound is kept this much longer than video, so that every clip finds its sound. */
        const val AUDIO_MARGIN_US = 10_000_000L

        /** More encoder failures than this within [ENCODER_FAILURE_WINDOW_MS] end the recording. */
        const val MAX_ENCODER_FAILURES = 3
        const val ENCODER_FAILURE_WINDOW_MS = 60_000L
    }

    private lateinit var b: ActivityMainBinding
    override lateinit var prefs: Prefs
        private set
    override lateinit var catalog: CameraCatalog
        private set
    private lateinit var camera: CameraController
    private lateinit var viewer: DelayedViewer
    private lateinit var saver: ClipSaver
    private lateinit var status: StatusLine
    private lateinit var replayScreen: ReplayScreen
    private lateinit var settings: SettingsDialogs
    private lateinit var pairPanel: PairPanel
    private lateinit var cameraLink: CameraPhoneLink

    private val ui = Handler(Looper.getMainLooper())

    /** What is on screen. Setting it shows and hides the views that belong to it. */
    override var screen = Screen.LIVE
        set(value) {
            field = value
            render()
        }
    override val inReplay: Boolean get() = screen != Screen.LIVE

    /** Main phone: this phone's own camera. */
    private val ownFeed = Feed(null, 0)

    /** Main phone: all cameras, [ownFeed] first, then the camera phones in the order they joined. */
    override val feeds = arrayListOf(ownFeed)
    override val cameraCount: Int get() = feeds.size

    /** Main phone: the camera on the live screen. */
    private var shownFeed = ownFeed

    // Capture pipeline
    override var config: CaptureConfig? = null
        private set
    private var encoder: VideoEncoder? = null

    /** The camera and the encoder should be running (they wait for the preview surface). */
    private var wantRunning = false
    override var cameraActive = false
        private set

    /** A system dialog (e.g. "Save as") is on top: keep the buffered video while the app is paused. */
    private var keepBufferWhilePaused = false
    private var surfaceReady = false
    private var surfaceW = 0
    private var surfaceH = 0

    /** Main phone: the microphone's sound, kept as long as the video and saved with it. */
    private val audio = AudioRecorder { msg -> ui.post { onAudioProblem(msg) } }
    private var audioProblemTold = false

    // Video stream. Camera phone: the encoder's output goes through [sender] to the main phone.
    // Main phone: [receiver] hands what the camera phones send to their feeds' buffers.
    private var sender: StreamSender? = null
    override var receiver: StreamReceiver? = null
        private set

    /** Cameras of the camera phones, as they told; kept by camera phone id (it arrives before its video). */
    private val peerCapabilities = HashMap<String, CameraRemote.Capabilities>()

    /** What this phone's cameras can do, as text for the main phone; worked out once. */
    private var capabilitiesText: String? = null

    // Permissions asked for in this run of the app.
    private var cameraAsked = false
    private var microphoneAsked = false

    // Delayed view
    private var delaySurface: Surface? = null
    private var viewerRunning = false

    /** The message on screen tells how long the delayed picture still takes. */
    private var showingDelayWait = false

    // Saving
    private var pendingSaveFile: File? = null
    private var quickSaving = false

    private val encoderFailures = ArrayDeque<Long>()

    // Testing only, see [applyIntentSettings].
    private var selfTest = false
    private var estimateScale = 1f
    private var replayCopyLimit = REPLAY_COPY_LIMIT
    private var budgetLimit = Long.MAX_VALUE

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            // Only a real "no" is remembered: Android answers nothing at all when its question was
            // interrupted, and "Only this time" is asked again at the next start.
            if (result[Manifest.permission.RECORD_AUDIO] == false) {
                prefs.microphoneDenied = true
                toast(getString(R.string.sound_denied))
            }
            if (hasPermission(Manifest.permission.CAMERA)) startPipeline()
            else showMessage(getString(R.string.camera_permission_needed))
        }

    /** Opens the system "Save as" dialog; the user picks folder (or cloud drive) and file name. */
    private val saveAsLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
            val file = pendingSaveFile
            pendingSaveFile = null
            if (uri != null && file != null) saver.copyTo(file, uri) { replayScreen.closeTrim() }
        }

    private val ticker = object : Runnable {
        override fun run() {
            updateStatus()
            cameraLink.update()
            if (inReplay) replayScreen.update()
            ui.postDelayed(this, TICK_MS)
        }
    }

    private val hideMessageLater = Runnable { hideMessage() }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            // Also catches 180° turns, which do not trigger a configuration change.
            updateDelayTransform()
            applyPreviewAspect()
            // The main phone must know how the camera is held now.
            localVideoInfo()?.let { sender?.setMeta(it) }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = Prefs(this)
        catalog = CameraCatalog(this)
        camera = CameraController(this).also { it.listener = this }
        viewer = DelayedViewer { seconds -> ui.post { onDelayStatus(seconds) } }
        saver = ClipSaver(this, ui, ::toast)
        status = StatusLine(resources)
        replayScreen = ReplayScreen(this, b, prefs, saver, ui, this)
        settings = SettingsDialogs(this, this)
        pairPanel = PairPanel(this, ui, b.pairPanel, b.qrImage, b.pairText, this)
        cameraLink = CameraPhoneLink(this, ui, b.previewView, this)

        b.previewView.holder.addCallback(this)
        setupLiveControls()
        setupDelayView()
        setupLiveGestures()

        onBackPressedDispatcher.addCallback(this) {
            when (screen) {
                Screen.CUTTING -> replayScreen.closeTrim()
                Screen.REPLAY -> exitReplay()
                Screen.LIVE -> finish()
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            // Everything stays clear of the camera cutout and of Android's navigation buttons
            // (at the bottom, or at a side in landscape).
            val c = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.navigationBars())
            v.setPadding(c.left, c.top, c.right, c.bottom)
            insets
        }

        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, ui)
        applyIntentSettings(intent)
        logCapabilities()
        // Fresh start (not a rotation or return from the background): warn again if the
        // stored settings need more memory than this phone can safely give.
        if (savedInstanceState == null) ui.post { settings.warnIfStoredSettingsTooLarge() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntentSettings(intent)
    }

    /**
     * Optional launch extras, handy for testing over adb, e.g.
     * `adb shell am start -n io.github.kilian_m.refreeplay/.MainActivity --ef replay 30 --ef delay 3`
     */
    private fun applyIntentSettings(intent: Intent?) {
        val ex = intent?.extras ?: return
        if (ex.containsKey("camera")) prefs.cameraKey = ex.getString("camera")
        if (ex.containsKey("w")) prefs.width = ex.getInt("w")
        if (ex.containsKey("h")) prefs.height = ex.getInt("h")
        if (ex.containsKey("fps")) prefs.fps = ex.getInt("fps")
        if (ex.containsKey("quality")) prefs.quality = ex.getInt("quality")
        if (ex.containsKey("replay")) prefs.replaySeconds = ex.getFloat("replay")
        if (ex.containsKey("delay")) prefs.delaySeconds = ex.getFloat("delay")
        // Testing only (not stored): scales the memory estimate, e.g. 0.5 to check that the buffer grows.
        if (ex.containsKey("estimateScale")) estimateScale = ex.getFloat("estimateScale")
        // The extras below choose where the camera's video goes, which any other app could do
        // too by starting this one. So they only work in a debug build (gradlew assembleDebug).
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
        if (ex.containsKey("mode")) prefs.mode = ex.getInt("mode") // --ei mode 0 (main phone), 1 (camera phone)
        // Not stored:
        // - logPairing: the main phone writes the QR code's text to the log
        // - pair: a camera phone pairs with that text without scanning
        // - share: the main phone shows the QR code, as "Add a camera phone" in the settings does
        // - selfTest: the main phone also connects to itself as a camera phone (same picture twice)
        if (ex.containsKey("logPairing")) pairPanel.logPairing = ex.getBoolean("logPairing")
        if (ex.containsKey("selfTest")) selfTest = ex.getBoolean("selfTest")
        // - copyMb: replay clips above this size stay in the buffer instead of getting a copy
        // - budgetMb: the most memory all buffers together may use
        if (ex.containsKey("copyMb")) replayCopyLimit = ex.getInt("copyMb").toLong() shl 20
        if (ex.containsKey("budgetMb")) budgetLimit = ex.getInt("budgetMb").toLong() shl 20
        ex.getString("pair")?.let { text -> ui.post { if (isCameraOnly) cameraLink.onQrText(text) } }
        if (ex.getBoolean("share", false)) ui.post { addCameraPhone() }
    }

    private fun logCapabilities() {
        runCatching {
            for (cam in catalog.cameras()) {
                Log.i(TAG, "camera ${cam.key}: ${cam.label.trim()}")
                for (s in catalog.resolutions(cam)) {
                    val fps = catalog.fpsOptions(cam, s).joinToString(" ") {
                        it.fps.toString() + (if (it.unofficial) "?" else "")
                    }
                    Log.i(TAG, "   ${s.width}x${s.height}: $fps")
                }
            }
            Log.i(TAG, "RAM %.1f GB, max buffer %d MB".format(BufferSizing.totalRam(this) / 1e9, BufferSizing.maxBytes(this) shr 20))
        }.onFailure { Log.w(TAG, "capability dump failed", it) }
    }

    override fun onResume() {
        super.onResume()
        showOnlyNavigationBar()
        ui.post(ticker)
        applyOrientationLayout()
        startForMode()
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(ticker)
        if (inReplay) replayScreen.pause()
        stopViewer()
        if (keepBufferWhilePaused || inReplay) {
            // A system dialog (e.g. "Save as") is on top, or a replay (which reads from the buffer)
            // is shown: stop the camera, but keep the encoder and the buffered video.
            wantRunning = false
            pauseCamera()
        } else {
            stopPipeline()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        viewer.stop()
        replayScreen.release()
        camera.shutdown()
        releaseEncoder()
        cameraLink.destroy()
        stopSharing()
        ownFeed.buffer.release()
        saver.shutdown()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) showOnlyNavigationBar()
    }

    /**
     * Hides the status bar. Android's navigation buttons (back, home, recent apps) stay, so the
     * app can be left like any other; the layout keeps clear of them (see the insets listener).
     */
    private fun showOnlyNavigationBar() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** A dialog was closed: Android showed its status bar while it was open. */
    override fun onDialogClosed() = showOnlyNavigationBar()

    // ---------------------------------------------------------------- roles (main phone / camera phone)

    /** The role that is set up now; follows Prefs.mode in [startForMode]. */
    private var activeMode = -1
    override val isMain: Boolean get() = activeMode == Prefs.MODE_MAIN
    override val isCameraOnly: Boolean get() = activeMode == Prefs.MODE_CAMERA

    /** A display delay only exists where the video is watched. */
    private fun displayDelay(): Float = if (isCameraOnly) 0f else prefs.delaySeconds

    /** This phone's camera video as the other end needs to know it; null while no camera is set up. */
    private fun localVideoInfo(): StreamMeta? = config?.let {
        StreamMeta(it.width, it.height, it.fps, it.targetBitrate, it.rotationFor(displayRotationDegrees()), it.front)
    }

    /** What is known about a camera's video: from this phone's camera, or as a camera phone announced it. */
    private fun feedInfo(feed: Feed): StreamMeta? = if (feed.peer == null) localVideoInfo() else feed.remoteMeta

    /** The video of the camera on the live screen. */
    private fun videoInfo(): StreamMeta? = feedInfo(shownFeed)

    private fun feedOf(peer: StreamReceiver.Peer): Feed? = feeds.firstOrNull { it.peer === peer }

    /** Main phone with several cameras: shows the next one on the live screen. */
    private fun switchLiveFeed() {
        if (feeds.size < 2 || inReplay) return
        showFeed(feeds[(feeds.indexOf(shownFeed) + 1) % feeds.size])
    }

    private fun showFeed(feed: Feed) {
        shownFeed = feed
        stopViewer()
        if (showingDelayWait) hideMessage()
        render()
        updateDelayTransform()
        maybeStartViewer()
    }

    /** Starts what this phone's role needs, after ending what an earlier role left running. */
    private fun startForMode() {
        if (activeMode != prefs.mode) {
            leaveMode(activeMode)
            activeMode = prefs.mode
        }
        render()
        val cameraAllowed = hasPermission(Manifest.permission.CAMERA)
        val ask = ArrayList<String>()
        if (!cameraAllowed && !cameraAsked) ask.add(Manifest.permission.CAMERA)
        // The main phone records the sound. Whoever says no to the microphone gets videos without
        // sound and is not asked again at every start.
        if (isMain && (cameraAllowed || ask.isNotEmpty()) && !hasPermission(Manifest.permission.RECORD_AUDIO) &&
            !microphoneAsked && !prefs.microphoneDenied
        ) {
            microphoneAsked = true
            ask.add(Manifest.permission.RECORD_AUDIO)
        }
        if (ask.isNotEmpty()) {
            // Recording starts when the question is answered.
            cameraAsked = true
            permissionLauncher.launch(ask.toTypedArray())
        } else if (cameraAllowed) {
            startPipeline()
            keepBufferWhilePaused = false
        }
    }

    private fun hasPermission(name: String): Boolean =
        ContextCompat.checkSelfPermission(this, name) == PackageManager.PERMISSION_GRANTED

    private fun leaveMode(old: Int) {
        if (inReplay) exitReplay()
        stopPipeline()
        when (old) {
            Prefs.MODE_MAIN -> stopSharing()
            Prefs.MODE_CAMERA -> cameraLink.forget()
        }
        ownFeed.buffer.release()
        audio.clear()
        config = null
        hideMessage()
        pairPanel.update()
    }

    // ---------------------------------------------------------------- main phone: camera phones

    /** Opens the hotspot for camera phones (the first time) and shows the QR code they scan. */
    override fun addCameraPhone() {
        if (!isMain || !ensureReceiver()) return
        pairPanel.show()
    }

    private fun ensureReceiver(): Boolean {
        if (receiver != null) return true
        receiver = try {
            StreamReceiver(this)
        } catch (e: Exception) {
            showMessage(getString(R.string.receiver_failed, e.message))
            return false
        }
        return true
    }

    /** Ends the connections to all camera phones and forgets them and their video. */
    private fun stopSharing() {
        receiver?.close()
        receiver = null
        pairPanel.stop()
        peerCapabilities.clear()
        for (f in feeds) if (f !== ownFeed) f.buffer.release()
        feeds.retainAll { it === ownFeed }
        shownFeed = ownFeed
    }

    /** Connection thread: waits until the main thread has prepared the camera phone's buffer. */
    override fun onStreamFormat(peer: StreamReceiver.Peer, meta: StreamMeta, format: MediaFormat): FrameSink? {
        val sink = AtomicReference<FrameSink?>()
        val done = CountDownLatch(1)
        ui.post {
            try {
                if (!isDestroyed && isMain && receiver != null) sink.set(prepareForStream(peer, meta, format))
            } finally {
                done.countDown()
            }
        }
        done.await(5, TimeUnit.SECONDS)
        return sink.get()
    }

    override fun onStreamMeta(peer: StreamReceiver.Peer, meta: StreamMeta) {
        ui.post {
            // Only how the camera is held may change here; a different video is set up in prepareForStream.
            val feed = feedOf(peer) ?: return@post
            if (feed.remoteMeta?.sameVideo(meta) == true) {
                feed.remoteMeta = meta
                if (feed === shownFeed) updateDelayTransform()
            }
        }
    }

    override fun onCapabilities(peer: StreamReceiver.Peer, json: String) {
        val caps = CameraRemote.parseCapabilities(json) ?: return
        ui.post { peerCapabilities[peer.id] = caps }
    }

    override fun capabilitiesOf(feed: Feed): CameraRemote.Capabilities? = feed.peer?.let { peerCapabilities[it.id] }

    override fun sendChoice(feed: Feed, choice: CameraRemote.Choice): Boolean {
        val peer = feed.peer ?: return false
        return receiver?.sendConfig(peer, CameraRemote.choiceText(choice)) == true
    }

    /**
     * A camera phone (re)connected. A new one gets its own buffer and a share of the memory. If a
     * known one sends the same video as before, its buffered video is kept and continues;
     * otherwise its buffer is set up for the new video. Returns the buffer for its frames.
     */
    private fun prepareForStream(peer: StreamReceiver.Peer, meta: StreamMeta, format: MediaFormat): FrameSink? {
        var feed = feedOf(peer)
        val same = feed != null && feed.remoteMeta?.sameVideo(meta) == true && feed.buffer.capacityBytes > 0 &&
            StreamProtocol.sameCodecConfig(feed.buffer.currentFormat(), format)
        Log.i(TAG, "camera phone ${peer.name} connected: ${meta.width}x${meta.height} ${meta.fps} fps, " +
            "${meta.bitrate / 1000} kbit/s, rotation ${meta.rotation}" + if (same) " (continues)" else "")
        if (feed != null && same) {
            feed.remoteMeta = meta
            feed.buffer.continueAfterGap()
            if (feed === shownFeed) updateDelayTransform()
            return feed.buffer
        }
        if (inReplay) exitReplay()
        stopViewer()
        if (feed == null) {
            feed = Feed(peer, feeds.size)
            feeds.add(feed)
            // One more camera shares the memory: size the buffers of the others anew.
            reconfigureBuffers()
            // Show what just arrived.
            shownFeed = feed
            pairPanel.hide()
            toast(getString(R.string.camera_connected, feed.name(resources), peer.name))
            if (feeds.size > 2) settings.warnAboutManyCameras()
        }
        feed.remoteMeta = meta
        val ok = configureBuffer(feed.buffer, meta.bitrate, resetFormat = true)
        if (ok) feed.buffer.setFormat(format)
        hideMessage()
        render()
        updateDelayTransform()
        maybeStartViewer()
        return if (ok) feed.buffer else null
    }

    // ---------------------------------------------------------------- camera phone

    /** Sender thread, self test: opens the connection to the receiver on this phone. */
    private fun connectLocal(port: Int, token: String): StreamSender.Link {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(StreamReceiver.LOCALHOST, port), 2000)
        } catch (e: IOException) {
            runCatching { s.close() }
            throw e
        }
        return StreamSender.Link(s, token)
    }

    /** A sender for this phone's camera video, with what the main phone needs to set the camera from there. */
    private fun newSender(cfg: CaptureConfig, meta: StreamMeta, connect: () -> StreamSender.Link): StreamSender {
        val link = StreamSender(meta, prefs.deviceId, Build.MODEL ?: "Phone", connect)
        val cameras = capabilitiesText ?: CameraRemote.describeCameras(catalog).also { capabilitiesText = it }
        link.setCapabilities(CameraRemote.capabilities(cameras, cfg, prefs.quality))
        link.onConfigRequest = { json -> ui.post { applyRemoteConfig(json) } }
        return link
    }

    /** The main phone changed this camera phone's camera settings. */
    private fun applyRemoteConfig(json: String) {
        if (isDestroyed || !(isCameraOnly || selfTest)) return
        val c = CameraRemote.parseChoice(json) ?: return
        Log.i(TAG, "camera settings from the main phone: ${c.cameraKey} ${c.width}x${c.height} ${c.fps} fps, quality ${c.quality}")
        prefs.cameraKey = c.cameraKey
        prefs.width = c.width
        prefs.height = c.height
        prefs.fps = c.fps
        prefs.quality = c.quality.coerceIn(0, 2)
        toast(getString(R.string.remote_settings_changed))
        if (inReplay) exitReplay()
        restartPipeline()
    }

    // ---------------------------------------------------------------- capture pipeline

    private fun displayRotationDegrees(): Int {
        val rotation = if (Build.VERSION.SDK_INT >= 30) {
            display?.rotation ?: Surface.ROTATION_90
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun startPipeline() {
        wantRunning = true
        val cfg = try {
            catalog.resolve(prefs)
        } catch (e: Exception) {
            showMessage(e.message ?: getString(R.string.camera_setup_failed))
            return
        }
        config = cfg
        Log.i(TAG, "start: camera ${cfg.camera.key} ${cfg.width}x${cfg.height} preview " +
            "${cfg.previewWidth}x${cfg.previewHeight} ${cfg.fps} fps range=${cfg.fpsRange} sensor=${cfg.sensorOrientation}")
        applyPreviewAspect()
        updateDelayTransform()
        b.previewView.holder.setFixedSize(cfg.previewWidth, cfg.previewHeight)
        maybeStartCamera()
    }

    /** Starts encoder + camera once the preview surface exists with the requested size. */
    private fun maybeStartCamera() {
        if (!wantRunning || cameraActive) return
        val cfg = config ?: return
        if (!surfaceReady || surfaceW != cfg.previewWidth || surfaceH != cfg.previewHeight) return
        var enc = encoder
        if (enc != null && enc.config != cfg) {
            releaseEncoder()
            enc = null
        }
        if (enc == null) enc = startEncoder(cfg) ?: return
        status.reset()
        cameraActive = true
        camera.start(cfg, b.previewView.holder.surface, enc.inputSurface)
        // Sound is recorded while the camera runs, on the main phone only.
        if (isMain && hasPermission(Manifest.permission.RECORD_AUDIO)) audio.start()
    }

    /** Sets up the encoder and where its video goes. Returns null (and tells the user) if that fails. */
    private fun startEncoder(cfg: CaptureConfig): VideoEncoder? {
        val meta = localVideoInfo() ?: return null
        val link: StreamSender?
        val sink: FrameSink
        if (isCameraOnly) {
            // The main phone keeps the video; this phone only sends it.
            ownFeed.buffer.release()
            link = newSender(cfg, meta, cameraLink::connect)
            sink = link
        } else {
            if (!configureBuffer(ownFeed.buffer, cfg.targetBitrate, resetFormat = true)) return null
            // Self test: the video also goes to this phone's own receiver, as from a camera phone.
            val r = if (selfTest && ensureReceiver()) receiver else null
            link = r?.let { newSender(cfg, meta) { connectLocal(it.port, it.token) } }
            sink = if (link != null) TeeSink(ownFeed.buffer, link) else ownFeed.buffer
        }
        val enc = try {
            lateinit var created: VideoEncoder
            created = VideoEncoder(cfg, sink) { detail -> ui.post { onEncoderError(created, detail) } }
            created
        } catch (e: Exception) {
            link?.close()
            showMessage(getString(R.string.encoder_unsupported, cfg.width, cfg.height, cfg.fps))
            return null
        }
        link?.onKeyFrameRequest = enc::requestKeyFrame
        sender = link
        enc.start()
        encoder = enc
        return enc
    }

    private fun onAudioProblem(message: String) {
        Log.w(TAG, "no sound: $message")
        if (audioProblemTold) return
        audioProblemTold = true
        toast(getString(R.string.no_sound, message))
    }

    /** Seconds the buffer keeps: the replay length (and enough for the display delay). */
    override val bufferSeconds: Float
        get() = BufferSizing.bufferSeconds(prefs.replaySeconds, prefs.delaySeconds)

    /** Memory one buffer may use: the safe maximum, shared by all cameras whose video this phone keeps. */
    override val bufferBudget: Long
        get() = min(BufferSizing.maxBytes(this), budgetLimit) / feeds.size

    /** Sizes all buffers in use anew (another length, or another share of the memory). Discards their video. */
    private fun reconfigureBuffers() {
        if (isCameraOnly) return // keeps no video
        for (feed in feeds) {
            val bitrate = if (feed === ownFeed) config?.targetBitrate?.takeIf { encoder != null } else feed.remoteMeta?.bitrate
            if (bitrate != null) configureBuffer(feed.buffer, bitrate, resetFormat = false)
        }
    }

    /** Sizes [target] for video of [bitrate]. Discards the video it holds. */
    private fun configureBuffer(target: FrameRingBuffer, bitrate: Int, resetFormat: Boolean): Boolean {
        val seconds = bufferSeconds
        val durationUs = (seconds * 1_000_000).toLong()
        audio.keepUs = durationUs + AUDIO_MARGIN_US
        // Reserve up to the safe maximum, but start with the estimated need; the buffer grows only if
        // the real bitrate is higher (unused memory is never touched, so it costs nothing).
        val estimate = (BufferSizing.bytesFor(bitrate, seconds) * estimateScale).toLong()
        var capacity = bufferBudget
        while (true) {
            try {
                target.configure(capacity, min(estimate, capacity), durationUs, resetFormat)
                Log.i(TAG, "buffer: %.1f s, %d MB estimated, up to %d MB".format(seconds, min(estimate, capacity) shr 20, capacity shr 20))
                requestKeyFrame()
                return true
            } catch (e: Throwable) {
                Log.w(TAG, "buffer allocation of ${capacity shr 20} MB failed", e)
                capacity /= 2
                if (capacity < MIN_BUFFER_BYTES) {
                    showMessage(getString(R.string.not_enough_buffer_memory))
                    return false
                }
            }
        }
    }

    /** Stops only the camera; the encoder and the buffered video are kept. */
    private fun pauseCamera() {
        camera.stop()
        audio.stop()
        cameraActive = false
    }

    private fun stopCapture() {
        stopViewer()
        pauseCamera()
        releaseEncoder()
    }

    private fun releaseEncoder() {
        encoder?.release()
        encoder = null
        sender?.close()
        sender = null
    }

    /** Asks all encoders for a key frame: this phone's own and, over their connections, the camera phones'. */
    private fun requestKeyFrame() {
        receiver?.requestKeyFrame()
        encoder?.requestKeyFrame()
    }

    private fun stopPipeline() {
        wantRunning = false
        stopCapture()
    }

    private fun restartPipeline() {
        stopPipeline()
        startPipeline()
    }

    /**
     * The encoder can fail at runtime, e.g. when Android reclaims it under memory pressure.
     * Restart recording (this clears the buffer); give up after repeated failures.
     */
    private fun onEncoderError(failed: VideoEncoder, detail: String) {
        if (failed !== encoder || !wantRunning) return
        val msg = getString(R.string.encoder_error, detail)
        Log.w(TAG, msg)
        if (inReplay) exitReplay() // restarting clears the buffer the replay reads from
        val now = SystemClock.elapsedRealtime()
        while (encoderFailures.isNotEmpty() && now - encoderFailures.first() > ENCODER_FAILURE_WINDOW_MS) encoderFailures.removeFirst()
        encoderFailures.addLast(now)
        if (encoderFailures.size > MAX_ENCODER_FAILURES) {
            stopPipeline()
            showMessage(getString(R.string.encoder_stopped, msg))
            return
        }
        toast(getString(R.string.encoder_restarted))
        restartPipeline()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
        surfaceW = width
        surfaceH = height
        maybeStartCamera()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        // Keep the encoder and buffer while a picker is open or a replay is shown (it reads from the buffer).
        if (keepBufferWhilePaused || inReplay) pauseCamera() else stopCapture()
    }

    override fun onCameraRunning() {
        if (!showingDelayWait) hideMessage()
        maybeStartViewer()
    }

    override fun onCameraError(message: String) {
        Log.w(TAG, "camera error: $message")
        showMessage(message)
    }

    // ---------------------------------------------------------------- what is on screen

    /**
     * Shows and hides everything according to the [screen] and what the live screen has to show.
     * The only place that decides which views are visible.
     */
    private fun render() {
        val live = screen == Screen.LIVE
        val delayed = displayDelay() > 0f
        val decoded = liveFromBuffer()
        b.topBar.isVisible = live
        b.btnFeed.isVisible = isMain && feeds.size > 1
        b.btnFeed.text = shownFeed.switchLabel(resources)
        // A camera phone has nothing to replay or save.
        b.liveActions.isVisible = live && !isCameraOnly
        // No picture of a camera phone before it connects (the view would show an old one). This
        // phone's own delayed picture must not wait for the camera: right after the app starts
        // the camera isn't set up yet, and a view that is gone never gets the surface to draw on.
        b.delayView.isVisible = live && decoded && (shownFeed === ownFeed || videoInfo() != null)
        b.delayBadge.isVisible = live && delayed
        b.delayBadge.text = getString(R.string.delay_badge, formatSeconds(prefs.delaySeconds))
        // The live preview is hidden by moving it off-screen (an invisible SurfaceView would stop the camera).
        b.previewContainer.translationX = if (!live || decoded) 100_000f else 0f
        pairPanel.update()
        replayScreen.render(screen)
        if (live && !delayed && showingDelayWait) hideMessage()
    }

    /**
     * The live screen shows video decoded from a buffer: a camera phone's picture, and any picture
     * with a display delay. Otherwise it shows this phone's camera preview directly.
     */
    private fun liveFromBuffer(): Boolean = !isCameraOnly && (shownFeed !== ownFeed || prefs.delaySeconds > 0f)

    // ---------------------------------------------------------------- layout

    /** The camera image is rotated relative to the buffer in portrait: swap the aspect ratio. */
    private fun applyPreviewAspect() {
        val cfg = config ?: return
        if (cfg.rotationFor(displayRotationDegrees()) % 180 != 0) {
            b.previewView.setAspect(cfg.previewHeight, cfg.previewWidth)
        } else {
            b.previewView.setAspect(cfg.previewWidth, cfg.previewHeight)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientationLayout()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** Adapts the layout to portrait or landscape without restarting the camera. */
    private fun applyOrientationLayout() {
        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        applyPreviewAspect()
        updateDelayTransform()

        b.topBar.orientation = if (portrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        b.topBar.gravity = if (portrait) Gravity.START else Gravity.CENTER_VERTICAL
        (b.statusText.layoutParams as LinearLayout.LayoutParams).apply {
            marginStart = if (portrait) 0 else dp(10)
            topMargin = if (portrait) dp(8) else 0
            b.statusText.layoutParams = this
        }

        // Buttons in one row at the bottom: centred in portrait, bottom left in landscape. Not at the
        // middle of the screen, where a half-folded foldable phone has its fold.
        val buttonWidth = dp(if (portrait) 160 else 168)
        val bottomGap = if (portrait) 32 else 10
        b.liveActions.orientation = LinearLayout.HORIZONTAL
        (b.liveActions.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = if (portrait) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.BOTTOM or Gravity.START
            marginStart = if (portrait) 0 else dp(10)
            marginEnd = 0
            bottomMargin = dp(bottomGap)
            b.liveActions.layoutParams = this
        }
        b.btnQuickSave.layoutParams = b.btnQuickSave.layoutParams.apply { width = buttonWidth }
        b.btnBig.layoutParams = b.btnBig.layoutParams.apply { width = buttonWidth }
        // Delay badge: below the buttons in landscape, above them in portrait (clear of the status line).
        (b.delayBadge.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = if (portrait) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.BOTTOM or Gravity.END
            val m = dp(14)
            // In portrait: above the buttons (their gap to the bottom, their height, and some room).
            setMargins(m, m, if (portrait) m else dp(20), if (portrait) dp(bottomGap + 56 + 20 + 12) else m)
            b.delayBadge.layoutParams = this
        }

        b.buttonRows.orientation = if (portrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        for (group in listOf(b.groupTransport, b.groupExtras)) {
            (group.layoutParams as LinearLayout.LayoutParams).apply {
                width = if (portrait) LinearLayout.LayoutParams.MATCH_PARENT else 0
                weight = if (portrait) 0f else 1f
                group.layoutParams = this
            }
        }
        // The buttons of the cut panel too: with the style's wide padding, "Save as…" doesn't fit
        // in a third of a narrow screen.
        for (group in listOf(b.groupTransport, b.groupExtras, b.trimButtons)) {
            for (i in 0 until group.childCount) {
                (group.getChildAt(i) as? MaterialButton)?.apply {
                    isSingleLine = true
                    textSize = if (portrait) 16f else 18f
                    setPadding(dp(4), paddingTop, dp(4), paddingBottom)
                }
            }
        }
        b.frameText.isVisible = !portrait
    }

    // ---------------------------------------------------------------- live screen

    private fun setupLiveControls() {
        b.btnBig.setOnClickListener { triggerReplay() }
        b.btnQuickSave.setOnClickListener { quickSaveBuffer() }
        b.btnSettings.setOnClickListener { settings.show() }
        b.delayBadge.setOnClickListener { settings.show() }
        b.btnFeed.setOnClickListener { switchLiveFeed() }
    }

    /** Live preview: pinch to zoom, double-tap resets the zoom. */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupLiveGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!inReplay) camera.setZoom(camera.zoomRatio * detector.scaleFactor)
                return true
            }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!inReplay) camera.setZoom(1f)
                return true
            }
        })
        b.previewContainer.setOnTouchListener { _, e ->
            scale.onTouchEvent(e)
            tap.onTouchEvent(e)
            true
        }
    }

    private fun updateStatus() {
        b.statusText.text = status.text(
            StatusLine.Input(
                cameraOnly = isCameraOnly,
                own = localVideoInfo().takeIf { encoder != null },
                encodedFrames = encoder?.framesEncoded ?: 0,
                sender = sender,
                feeds = feeds,
                shown = shownFeed,
                zoom = camera.zoomRatio,
                replaySeconds = prefs.replaySeconds,
                link = cameraLink.progress,
            )
        )
    }

    // ---------------------------------------------------------------- delayed view

    private fun setupDelayView() {
        b.delayView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                delaySurface = Surface(st)
                updateDelayTransform()
                maybeStartViewer()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                updateDelayTransform()
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                stopViewer()
                delaySurface?.release()
                delaySurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
    }

    private fun maybeStartViewer() {
        if (!liveFromBuffer() || inReplay || viewerRunning) return
        val surface = delaySurface ?: return
        if (shownFeed !== ownFeed) {
            if (shownFeed.remoteMeta == null) return
        } else if (encoder == null || !cameraActive) {
            return
        }
        viewer.start(shownFeed.buffer, surface, (displayDelay() * 1e9).toLong())
        viewerRunning = true
        updateDelayTransform()
    }

    private fun stopViewer() {
        if (!viewerRunning) return
        viewer.stop()
        viewerRunning = false
    }

    /** The delayed view tells how long it still waits ([waitSeconds]), or that it plays (null). */
    private fun onDelayStatus(waitSeconds: Double?) {
        if (displayDelay() <= 0f || inReplay) return
        if (waitSeconds == null) {
            if (showingDelayWait) hideMessage()
            return
        }
        val delayUs = (prefs.delaySeconds * 1e6).toLong()
        val shown = shownFeed.buffer
        if (shown.limitedByMemory && shown.bufferedUs() < delayUs) {
            showMessage(getString(R.string.delay_too_long))
        } else {
            showMessage(getString(R.string.delay_starts_in, max(1, ceil(waitSeconds).toInt())))
        }
        showingDelayWait = true
    }

    /** Rotates, mirrors (front camera) and fits the decoded video into the TextureView. */
    private fun updateDelayTransform() {
        val info = videoInfo() ?: return
        val vw = b.delayView.width.toFloat()
        val vh = b.delayView.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val bw = info.width.toFloat()
        val bh = info.height.toFloat()
        val rot = info.rotation
        val cw = if (rot % 180 != 0) bh else bw
        val ch = if (rot % 180 != 0) bw else bh
        val s = min(vw / cw, vh / ch)
        val m = Matrix()
        m.setScale(bw / vw, bh / vh) // undo the default stretch to the view size
        m.postTranslate(-bw / 2f, -bh / 2f)
        m.postRotate(rot.toFloat())
        m.postScale(if (info.front) -s else s, s)
        m.postTranslate(vw / 2f, vh / 2f)
        b.delayView.setTransform(m)
    }

    // ---------------------------------------------------------------- replay

    /**
     * Opens the replay screen with the last replay length. Recording goes on meanwhile; what the
     * replay shows is kept until it is closed (see [prepareClip]).
     * With several cameras there is a clip of each, to switch between while watching.
     */
    private fun triggerReplay() {
        if (inReplay || isCameraOnly) return
        val seconds = prefs.replaySeconds
        // The replay is played from memory (no file is written), so it opens at once.
        val t0 = SystemClock.elapsedRealtime()
        val clips = feeds.mapNotNull { prepareClip(it, seconds) }
        // Start with the camera that was on screen, if it has video.
        val first = clips.firstOrNull { it.feed === shownFeed } ?: clips.firstOrNull()
        if (first == null) {
            toast(getString(R.string.nothing_recorded))
            return
        }
        // The sound up to now, for saving parts of this replay later.
        val sound = audio.clip()
        stopViewer()
        Log.i(TAG, "replay %.1fs: %d frames, %d kB, prepared in %d ms".format(
            seconds, first.snapshot.frames.size, first.mp4.length / 1000, SystemClock.elapsedRealtime() - t0) +
            (if (clips.size > 1) ", ${clips.size} cameras, ends " +
                clips.joinToString { "%d ms".format((clips.maxOf { c -> c.endNs } - it.endNs) / 1_000_000) } + " before the last" else ""))
        hideMessage()
        replayScreen.open(clips, first, sound)
    }

    /**
     * The last [seconds] of a camera as a clip, or null if it has no video.
     *
     * The clip must outlast the recording that goes on while it is watched. Up to
     * [REPLAY_COPY_LIMIT] it gets memory of its own, which takes a moment. A larger one stays where
     * it is, pinned: the buffer then records into memory it has spare, and only stops recording
     * when none is left.
     */
    private fun prepareClip(feed: Feed, seconds: Float): ReplayClip? {
        val info = feedInfo(feed) ?: return null
        val source = feed.buffer
        val pinned = source.snapshot((seconds * 1_000_000).toLong()) ?: return null
        if (pinned.frames.size < 2) {
            pinned.release()
            return null
        }
        var snap: ReplaySnapshot = pinned
        if (pinned.totalBytes <= replayCopyLimit) {
            val copy = runCatching { source.copyOf(pinned) }.getOrNull()
            if (copy != null) {
                pinned.release()
                snap = copy
            }
        }
        return try {
            ReplayClip(feed, VirtualMp4(snap, info.rotation), info.rotation)
        } catch (e: Exception) {
            Log.w(TAG, "could not prepare the replay", e)
            snap.release()
            null
        }
    }

    /** Back to the live screen. */
    override fun exitReplay() {
        if (!inReplay) return
        replayScreen.close()
        screen = Screen.LIVE
        maybeStartViewer()
    }

    // ---------------------------------------------------------------- saving

    /** A clip was written to [file]: the user chooses where it is saved. */
    override fun chooseSavePlace(file: File) {
        pendingSaveFile = file
        keepBufferWhilePaused = true
        try {
            saveAsLauncher.launch(saver.fileName())
        } catch (e: Exception) {
            keepBufferWhilePaused = false
            toast(getString(R.string.no_file_picker, e.message))
        }
    }

    /**
     * Quick save of the whole buffer (live / delay screen): straight into Movies/ReFreePlay.
     * With camera phones, every camera gets its own video, named after it, all with this phone's sound.
     */
    private fun quickSaveBuffer() {
        if (quickSaving) return
        val now = Date()
        val clips = feeds.mapNotNull { feed ->
            val info = feedInfo(feed) ?: return@mapNotNull null
            val snap = feed.buffer.snapshot(feed.buffer.durationUs) ?: return@mapNotNull null
            if (snap.frames.size < 2) {
                snap.release()
                return@mapNotNull null
            }
            val suffix = if (feeds.size > 1) feed.name(resources) else ""
            ClipSaver.GalleryClip(snap, info.rotation, saver.fileName(now, suffix))
        }
        if (clips.isEmpty()) {
            toast(getString(R.string.nothing_recorded))
            return
        }
        quickSaving = true
        saver.saveToGallery(clips, audio.clip()) { quickSaving = false }
    }

    // ---------------------------------------------------------------- keys

    private fun isTriggerKey(keyCode: Int) = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_CAMERA -> true

        else -> false
    }

    /**
     * Volume keys / Bluetooth remotes: on the live screen any key starts a replay;
     * on the replay screen Volume Down goes back, other keys play/pause.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isTriggerKey(keyCode)) return super.onKeyDown(keyCode, event)
        if (event.repeatCount > 0) return true
        when {
            !inReplay -> triggerReplay()
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN -> exitReplay()
            else -> replayScreen.togglePlay()
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (isTriggerKey(keyCode)) true else super.onKeyUp(keyCode, event)

    // ---------------------------------------------------------------- settings

    /** Applies the settings from the dialog, or explains why they can't be used. */
    override fun applySettings(d: SettingsDraft) {
        val modeChanged = d.mode != prefs.mode
        if (d.mode == Prefs.MODE_CAMERA) {
            // A camera phone has no settings of its own: it only changes its role.
            if (modeChanged) changeMode(d.mode)
            return
        }
        val captureChanged = d.cameraKey != (config?.camera?.key ?: prefs.cameraKey) ||
            d.width != prefs.width || d.height != prefs.height || d.fps != prefs.fps || d.quality != prefs.quality
        val durationsChanged = d.replaySeconds != prefs.replaySeconds || d.delaySeconds != prefs.delaySeconds
        if (!modeChanged && !captureChanged && !durationsChanged) return // nothing changed
        val problem = settings.problem(d)
        if (problem != null) {
            settings.showNotApplied(problem, d)
            return
        }
        // Both are numbers: the check above passed.
        val replay = d.replaySeconds ?: return
        val delay = d.delaySeconds ?: return
        if (!modeChanged && !captureChanged) {
            applyDurations(replay, delay)
            return
        }
        prefs.cameraKey = d.cameraKey
        prefs.width = d.width
        prefs.height = d.height
        prefs.fps = d.fps
        prefs.quality = d.quality
        // Restarting creates a new buffer anyway.
        prefs.replaySeconds = replay
        prefs.delaySeconds = delay
        if (modeChanged) {
            changeMode(d.mode)
        } else {
            if (inReplay) exitReplay()
            hideMessage()
            render()
            restartPipeline()
        }
    }

    /** This phone becomes a main phone or a camera phone. */
    private fun changeMode(mode: Int) {
        if (inReplay) exitReplay()
        hideMessage()
        prefs.mode = mode
        startForMode()
    }

    /** Stores new durations; resizes the buffer if its length changed, restarts the delayed view if needed. */
    private fun applyDurations(replaySeconds: Float, delaySeconds: Float) {
        val oldBuffer = bufferSeconds
        val oldDelay = prefs.delaySeconds
        prefs.replaySeconds = replaySeconds
        prefs.delaySeconds = delaySeconds
        if (bufferSeconds == oldBuffer && delaySeconds == oldDelay) {
            render()
            return
        }
        if (inReplay) exitReplay()
        stopViewer()
        if (bufferSeconds != oldBuffer) reconfigureBuffers()
        render()
        maybeStartViewer()
    }

    // ---------------------------------------------------------------- messages

    /** The message on screen, or null if there is none. */
    override val shownMessage: String?
        get() = if (b.messageText.isVisible) b.messageText.text.toString() else null

    override fun showMessage(text: String) = showMessage(text, 0)

    /** Shows a message over the picture; with [autoHideMs] above 0 it disappears by itself. */
    override fun showMessage(text: String, autoHideMs: Long) {
        ui.removeCallbacks(hideMessageLater)
        b.messageText.text = text
        b.messageText.isVisible = true
        if (autoHideMs > 0) ui.postDelayed(hideMessageLater, autoHideMs)
    }

    override fun hideMessage() {
        ui.removeCallbacks(hideMessageLater)
        showingDelayWait = false
        b.messageText.isVisible = false
    }

    override fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}
