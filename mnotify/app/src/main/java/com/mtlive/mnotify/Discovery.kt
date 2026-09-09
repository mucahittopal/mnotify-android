package com.mtlive.mnotify

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** mDNS servis tipi. Sondaki nokta NsdManager'ın beklediği biçim. */
const val NSD_TYPE = "_mnotify._tcp."
private const val NSD_NAME = "MNotify"

/**
 * Sunucunun aynı WiFi ağındaki ilanı.
 *
 * Hotspot senaryosunda sunucu ağ geçidi olduğu için adresi tahmin edilebiliyor,
 * ama ortak bir ağda (ev WiFi'ı) sunucunun IP'si router tarafından veriliyor ve
 * değişebiliyor. QR eşleşmede adresi taşıyor; ilan ise o adres bayatladığında
 * istemcinin kendini onarmasını sağlıyor.
 */
class Advertiser(private val ctx: Context) {

    private var manager: NsdManager? = null
    private var listener: NsdManager.RegistrationListener? = null

    fun start(port: Int) {
        stop()
        val m = ctx.getSystemService(NsdManager::class.java) ?: return
        val info = NsdServiceInfo().apply {
            serviceName = NSD_NAME
            serviceType = NSD_TYPE
            setPort(port)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(s: NsdServiceInfo) {}
            override fun onRegistrationFailed(s: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(s: NsdServiceInfo) {}
            override fun onUnregistrationFailed(s: NsdServiceInfo, e: Int) {}
        }
        runCatching { m.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }
            .onSuccess {
                manager = m
                listener = l
            }
    }

    fun stop() {
        val m = manager
        val l = listener
        if (m != null && l != null) runCatching { m.unregisterService(l) }
        manager = null
        listener = null
    }
}

/**
 * Ağda sunucuyu arar, ilk çözülen adres-port çiftini döner. Verilen süre
 * dolduğunda null döner ve çağıran bilinen adreslere devam eder.
 *
 * Bağlantı döngüsü zaten kendi thread'inde olduğu için burada bloklamak sorun
 * değil; keşif geri çağrı tabanlı olduğundan sonuç bir latch ile bekleniyor.
 */
@Suppress("DEPRECATION")
fun discover(ctx: Context, timeoutMs: Long = 7000): Pair<String, Int>? {
    val nsd = ctx.getSystemService(NsdManager::class.java) ?: return null
    val result = AtomicReference<Pair<String, Int>?>(null)
    val latch = CountDownLatch(1)

    // API 34+ resolveService yerine callback API'sini öneriyor ama eskisi hâlâ
    // çalışıyor ve minSdk 29'da tek yol o. Aynı anda tek çözümleme yapılıyor,
    // aksi halde "listener already in use" hatası veriyor.
    val busy = java.util.concurrent.atomic.AtomicBoolean(false)

    val discovery = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(t: String) {}
        override fun onDiscoveryStopped(t: String) {}
        override fun onStartDiscoveryFailed(t: String, e: Int) = latch.countDown()
        override fun onStopDiscoveryFailed(t: String, e: Int) {}
        override fun onServiceLost(s: NsdServiceInfo) {}

        override fun onServiceFound(s: NsdServiceInfo) {
            // Ad çakışırsa sistem sonuna sayı ekliyor ("MNotify (2)"), tam
            // eşitlik aramak o durumda ilanı gözden kaçırır.
            if (s.serviceName?.startsWith(NSD_NAME) != true) return
            if (!busy.compareAndSet(false, true)) return
            nsd.resolveService(s, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, e: Int) {
                    busy.set(false)
                }

                override fun onServiceResolved(si: NsdServiceInfo) {
                    val h = si.host?.hostAddress
                    if (!h.isNullOrBlank() && si.port in 1..65535) {
                        result.set(h to si.port)
                        latch.countDown()
                    }
                    busy.set(false)
                }
            })
        }
    }

    return try {
        nsd.discoverServices(NSD_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        result.get()
    } catch (e: Exception) {
        null
    } finally {
        runCatching { nsd.stopServiceDiscovery(discovery) }
    }
}
