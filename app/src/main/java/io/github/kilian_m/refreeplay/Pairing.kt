package io.github.kilian_m.refreeplay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Everything the camera phone needs to reach the main phone: the main phone's hotspot and where
 * its [StreamReceiver] listens. The main phone shows it as a QR code; the camera phone scans it.
 */
data class PairingInfo(
    val ssid: String,
    val passphrase: String,
    /** [WPA2], [WPA3] or [OPEN]. */
    val security: String,
    /** Addresses of the main phone to try, after the hotspot's own gateway address. */
    val hosts: List<String>,
    val port: Int,
    val token: String,
) {
    fun toText(): String = "$SCHEME://$AUTHORITY?" + listOf(
        "v" to "1",
        "s" to ssid,
        "p" to passphrase,
        "t" to security,
        "h" to hosts.joinToString(","),
        "port" to port.toString(),
        "k" to token,
    ).joinToString("&") { (key, value) -> key + "=" + encode(value) }

    companion object {
        const val WPA2 = "WPA2"
        const val WPA3 = "WPA3"
        const val OPEN = "OPEN"
        private const val SCHEME = "refreeplay"
        private const val AUTHORITY = "pair"
        private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        /** The pairing described by a scanned QR code, or null if it is not one of ours. */
        fun parse(text: String): PairingInfo? = runCatching {
            val prefix = "$SCHEME://$AUTHORITY?"
            if (!text.startsWith(prefix)) return null
            val query = HashMap<String, String>()
            for (part in text.substring(prefix.length).substringBefore('#').split('&')) {
                val key = decode(part.substringBefore('='))
                if (key !in query) query[key] = decode(part.substringAfter('=', ""))
            }
            val port = query.getValue("port").toInt()
            if (port !in 1..65535) return null
            PairingInfo(
                ssid = query.getValue("s"),
                passphrase = query["p"] ?: "",
                security = query["t"] ?: WPA2,
                // Only plain addresses: a host name would be looked up, possibly somewhere else.
                hosts = (query["h"] ?: "").split(',').filter { IPV4.matches(it) },
                port = port,
                token = query.getValue("k"),
            )
        }.getOrNull()

        // Written by hand, not with android.net.Uri, so that it runs in a plain unit test.
        // Spaces travel as %20; a "+" is read as a space, as earlier versions of the app wrote none.
        private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        private fun decode(value: String): String = URLDecoder.decode(value, "UTF-8")
    }
}

/**
 * Main phone: opens a Wi-Fi hotspot that only serves this app (no internet is shared), for the
 * camera phone to join. Android chooses its name and password; they are different every time.
 */
class HotspotHost(context: Context) {
    class Credentials(val ssid: String, val passphrase: String, val security: String)

    private val res = context.resources
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var generation = 0

    /** Starts the hotspot. Exactly one of the callbacks is called, on the main thread. */
    @SuppressLint("MissingPermission")
    fun start(started: (Credentials) -> Unit, failed: (String) -> Unit) {
        val gen = ++generation
        try {
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                    if (gen != generation) {
                        r.close()
                        return
                    }
                    reservation = r
                    val c = credentials(r)
                    if (c == null) failed(res.getString(R.string.hotspot_no_credentials)) else started(c)
                }

                override fun onStopped() {
                    if (gen == generation) {
                        reservation = null
                        failed(res.getString(R.string.hotspot_switched_off))
                    }
                }

                override fun onFailed(reason: Int) {
                    if (gen != generation) return
                    failed(
                        res.getString(
                            when (reason) {
                                ERROR_NO_CHANNEL -> R.string.hotspot_no_channel
                                ERROR_INCOMPATIBLE_MODE -> R.string.hotspot_incompatible
                                ERROR_TETHERING_DISALLOWED -> R.string.hotspot_disallowed
                                else -> R.string.hotspot_failed
                            }
                        )
                    )
                }
            }, main)
        } catch (e: Exception) {
            // Missing permission, location switched off, or a request that is still open.
            failed(res.getString(R.string.hotspot_failed_reason, e.message))
        }
    }

    @Suppress("DEPRECATION")
    private fun credentials(r: WifiManager.LocalOnlyHotspotReservation): Credentials? {
        if (Build.VERSION.SDK_INT >= 30) {
            val c = r.softApConfiguration
            val ssid = c.ssid ?: return null
            val security = when (c.securityType) {
                SoftApConfiguration.SECURITY_TYPE_OPEN -> PairingInfo.OPEN
                SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> PairingInfo.WPA3
                else -> PairingInfo.WPA2 // also the WPA2/WPA3 mixed mode
            }
            return Credentials(ssid, c.passphrase ?: "", security)
        }
        val c = r.wifiConfiguration ?: return null
        val ssid = c.SSID ?: return null
        val key = c.preSharedKey
        return Credentials(ssid, key ?: "", if (key.isNullOrEmpty()) PairingInfo.OPEN else PairingInfo.WPA2)
    }

    fun stop() {
        generation++
        runCatching { reservation?.close() }
        reservation = null
    }

    companion object {
        /** This phone's private IPv4 addresses, Wi-Fi interfaces first. */
        fun localAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.contains("wlan") || it.name.contains("ap")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
                .distinct()
                .take(4)
        }.getOrDefault(emptyList())
    }
}

/** Camera phone: joins the main phone's hotspot. Android asks the user to confirm the connection. */
class HotspotClient(context: Context) {
    enum class State { JOINED, LOST, UNAVAILABLE }

    private val app = context.applicationContext
    private val cm = app.getSystemService(ConnectivityManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** The hotspot's network while joined. Connections to the main phone must be opened on it. */
    @Volatile
    var network: Network? = null
        private set

    /** The address of the phone that runs the hotspot, once known. */
    @Volatile
    var gateway: String? = null
        private set

    /**
     * Asks Android to join the hotspot. [onState] is called on the main thread. With [timeoutMs],
     * the attempt ends as [State.UNAVAILABLE] after that time; without, it waits (the first time
     * Android asks the user, who may take a while).
     */
    fun join(info: PairingInfo, timeoutMs: Int = 0, onState: (State) -> Unit) {
        leave()
        val specifier = WifiNetworkSpecifier.Builder().setSsid(info.ssid).apply {
            when (info.security) {
                PairingInfo.OPEN -> Unit
                PairingInfo.WPA3 -> setWpa3Passphrase(info.passphrase)
                else -> setWpa2Passphrase(info.passphrase)
            }
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                if (callback !== this) return
                network = n
                holdWifiLock()
                onState(State.JOINED)
            }

            override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                if (callback !== this) return
                gateway = lp.routes.firstNotNullOfOrNull { r -> (r.gateway as? Inet4Address)?.takeIf { !it.isAnyLocalAddress } }?.hostAddress
                    ?: if (Build.VERSION.SDK_INT >= 30) lp.dhcpServerAddress?.hostAddress else null
            }

            override fun onLost(n: Network) {
                if (callback !== this) return
                network = null
                gateway = null
                onState(State.LOST)
            }

            override fun onUnavailable() {
                if (callback !== this) return
                network = null
                onState(State.UNAVAILABLE)
            }
        }
        callback = cb
        if (timeoutMs > 0) cm.requestNetwork(request, cb, main, timeoutMs) else cm.requestNetwork(request, cb, main)
    }

    /** Keeps Wi-Fi out of its power-saving mode, which delays packets. */
    private fun holdWifiLock() {
        if (wifiLock != null) return
        wifiLock = runCatching {
            wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "refreeplay:stream").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
    }

    fun leave() {
        callback?.let { cb -> runCatching { cm.unregisterNetworkCallback(cb) } }
        callback = null
        network = null
        gateway = null
        runCatching { wifiLock?.release() }
        wifiLock = null
    }
}

object QrCodes {
    /** A black-on-white QR code of [sizePx] × [sizePx] pixels for [text]. */
    fun encode(text: String, sizePx: Int): Bitmap {
        val hints = mapOf(EncodeHintType.MARGIN to 2)
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h) { i -> if (matrix.get(i % w, i / w)) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    /** The text of a QR code visible in [bitmap], or null if there is none. */
    fun decode(bitmap: Bitmap): String? {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val image = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, h, pixels)))
        return try {
            QRCodeReader().decode(image, mapOf(DecodeHintType.TRY_HARDER to true)).text
        } catch (_: ReaderException) {
            null
        }
    }
}
