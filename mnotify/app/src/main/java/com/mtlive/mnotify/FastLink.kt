package com.mtlive.mnotify

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetSocketAddress
import kotlin.concurrent.thread

/**
 * Hızlı aktarım: Bluetooth'la bağlıyken uygulama güncellemesi (~40 MB) dakikalar
 * sürüyor. SIM'li telefon geçici, yalnızca yerel bir WiFi ağı açar (internet
 * yok), şifresini kimliği doğrulanmış Bluetooth bağlantısından yollar; ikinci
 * telefon o ağa yalnızca bu uygulama için katılır, oturum oraya taşınır ve
 * aktarım saniyeler sürer. İş bitince ağ kapanır, oturum Bluetooth'a döner.
 *
 * Kısıtlar: SIM'li telefonda konum izni ve konum açık olmalı (Android 8-12),
 * ikinci telefonda yakındaki cihazlar izni (Android 13+); Android ikinci
 * telefonda her seferinde "bu ağa bağlansın mı" diye sorar. Ağ adı ve şifre
 * her açılışta yeni. Bazı telefonlar ana WiFi'a bağlıyken yerel ağ açamıyor
 * ya da açınca ana WiFi'dan düşüyor.
 */
object FastAp {
    private const val MAX_MS = 10 * 60_000L
    private val main = Handler(Looper.getMainLooper())

    private var res: WifiManager.LocalOnlyHotspotReservation? = null
    private var creds: Pair<String, String>? = null
    private val waiting = ArrayList<(JSONObject) -> Unit>()

    val active: Boolean get() = res != null

    private val limit = Runnable { stopNow("süre doldu") }

    fun permitted(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            c.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        else c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Android 12'ye kadar yerel ağ, konum servisi kapalıyken açılmıyor. */
    fun locationOk(c: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ||
                runCatching { c.getSystemService(LocationManager::class.java)?.isLocationEnabled == true }.getOrDefault(false)

    /** Ağı açar (açıksa aynısını verir); cevap "fast_ap" ya da "fast_err". */
    fun request(c: Context, reply: (JSONObject) -> Unit) = main.post { requestNow(c.applicationContext, reply) }

    fun stop(why: String) = main.post { stopNow(why) }

    @SuppressLint("MissingPermission")
    private fun requestNow(c: Context, reply: (JSONObject) -> Unit) {
        creds?.let { (ssid, pass) ->
            reply(msg("fast_ap", "ssid" to ssid, "pass" to pass))
            return
        }
        val why = when {
            !permitted(c) -> "SIM'li telefonda MNotify'a konum izni verilmemiş"
            !locationOk(c) -> "SIM'li telefonda konum kapalı"
            else -> null
        }
        if (why != null) {
            reply(msg("fast_err", "why" to why))
            return
        }
        waiting += reply
        if (waiting.size > 1) return
        val wm = c.getSystemService(WifiManager::class.java)
        try {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                    val cfg = credsOf(r)
                    if (cfg == null) {
                        runCatching { r.close() }
                        fail("ağ bilgisi okunamadı")
                        return
                    }
                    res = r
                    creds = cfg
                    main.postDelayed(limit, MAX_MS)
                    Diag.log("hızlı", "yerel WiFi açıldı")
                    val o = msg("fast_ap", "ssid" to cfg.first, "pass" to cfg.second)
                    waiting.toList().also { waiting.clear() }.forEach { it(o) }
                }

                override fun onStopped() {
                    Diag.log("hızlı", "yerel WiFi sistem tarafından kapatıldı")
                    res = null
                    creds = null
                }

                override fun onFailed(reason: Int) = fail(
                    when (reason) {
                        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "uygun kanal yok"
                        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
                            "telefon şu an yerel ağ açamıyor (hotspot ya da WiFi modu)"
                        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> "paylaşım bu telefonda yasak"
                        else -> "yerel ağ açılamadı ($reason)"
                    }
                )
            }, main)
        } catch (e: Exception) {
            fail("yerel ağ açılamadı: ${e.javaClass.simpleName}")
        }
    }

    private fun fail(why: String) {
        Diag.log("hızlı", why)
        val o = msg("fast_err", "why" to why)
        waiting.toList().also { waiting.clear() }.forEach { it(o) }
    }

    @Suppress("DEPRECATION")
    private fun credsOf(r: WifiManager.LocalOnlyHotspotReservation): Pair<String, String>? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val s = r.softApConfiguration
            val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) s.wifiSsid?.toString() else s.ssid
            ssid?.trim('"')?.let { it to (s.passphrase ?: return@runCatching null) }
        } else {
            val w = r.wifiConfiguration ?: return@runCatching null
            w.SSID.trim('"') to (w.preSharedKey?.trim('"') ?: return@runCatching null)
        }
    }.getOrNull()

    private fun stopNow(why: String) {
        main.removeCallbacks(limit)
        val r = res ?: return
        res = null
        creds = null
        runCatching { r.close() }
        Diag.log("hızlı", "yerel WiFi kapandı: $why")
    }
}

/**
 * İkinci telefon tarafı: SIM'li telefonun açtığı yerel ağa yalnızca bu
 * uygulama için katılır, oradan yeni bir oturum soketi açar.
 */
object FastJoin {
    const val LABEL = "hızlı WiFi"
    private const val WAIT_MS = 60_000
    private const val MAX_MS = 5 * 60_000L
    private val main = Handler(Looper.getMainLooper())

    private var cb: ConnectivityManager.NetworkCallback? = null
    private var app: Context? = null

    val active: Boolean get() = cb != null

    private val limit = Runnable { app?.let { release(it, "süre doldu") } }

    fun permitted(c: Context): Boolean = FastAp.permitted(c)

    fun join(c: Context, ssid: String, pass: String, port: Int, onLink: (Link) -> Unit, onFail: (String) -> Unit) {
        val ctx = c.applicationContext
        app = ctx
        if (!permitted(ctx)) {
            onFail(if (Build.VERSION.SDK_INT >= 33) "yakındaki cihazlar izni yok" else "konum izni yok")
            return
        }
        release(ctx, "yeni istek")
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(pass).build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var used = false

            override fun onAvailable(network: Network) {
                if (used) return
                used = true
                thread(name = "fast-join") {
                    val link = open(cm, network, port)
                    if (link == null) {
                        main.post { release(ctx, "sokete bağlanılamadı") }
                        onFail("yerel ağa girildi ama SIM'li telefona ulaşılamadı")
                    } else {
                        Prefs.setFastUsed(ctx, true)
                        Diag.log("hızlı", "yerel WiFi'a geçildi")
                        onLink(link)
                    }
                }
            }

            override fun onUnavailable() {
                cb = null
                onFail("ağa bağlanılamadı ya da onay verilmedi")
            }

            override fun onLost(network: Network) {
                main.post { release(ctx, "ağ gitti") }
            }
        }
        cb = callback
        main.postDelayed(limit, MAX_MS)
        try {
            cm.requestNetwork(req, callback, WAIT_MS)
            Diag.log("hızlı", "yerel WiFi'a katılma istendi")
        } catch (e: Exception) {
            cb = null
            onFail("istek reddedildi: ${e.javaClass.simpleName}")
        }
    }

    /** Ağ geçidi SIM'li telefonun kendisi; bulunamazsa Android'in yerel ağ varsayılanı. */
    private fun open(cm: ConnectivityManager, net: Network, port: Int): Link? {
        val lp = cm.getLinkProperties(net)
        val hosts = LinkedHashSet<String>()
        lp?.routes?.filter { it.isDefaultRoute }?.mapNotNull { it.gateway?.hostAddress }?.forEach { hosts += it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) lp?.dhcpServerAddress?.hostAddress?.let { hosts += it }
        // Ağ geçidi yoksa yerel adresin .1'i (Android'in yerel ağı 192.168.x.1 veriyor).
        lp?.linkAddresses?.mapNotNull { it.address as? Inet4Address }?.forEach {
            hosts += it.hostAddress!!.substringBeforeLast('.') + ".1"
        }
        hosts += "192.168.43.1"
        for (h in hosts) {
            val s = runCatching {
                net.socketFactory.createSocket().apply {
                    connect(InetSocketAddress(h, port), 3000)
                    keepAlive = true
                }
            }.getOrNull() ?: continue
            return TcpLink(s, LABEL)
        }
        return null
    }

    /** Biraz sonra bırak: son satırlar yerine ulaşsın. */
    fun releaseSoon(c: Context, why: String, ms: Long = 5000) =
        main.postDelayed({ release(c.applicationContext, why) }, ms)

    fun release(c: Context, why: String) {
        main.removeCallbacks(limit)
        val k = cb ?: return
        cb = null
        runCatching { c.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(k) }
        Diag.log("hızlı", "yerel WiFi bırakıldı: $why")
    }
}
