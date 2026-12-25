package com.mtlive.mnotify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * SIM'li telefonun kendi durumundan ikinci telefona uyarı: yeniden başladı,
 * şarjdan çıkarıldı, pili azaldı. Çantadaki telefonun kapanıp açıldığını ya
 * da şarjdan düştüğünü başka türlü fark etmek zor.
 *
 * Olaylar günlüğe yazılıyor (Bus.push): istemci o an bağlı değilse
 * bağlanınca alır; bildirimi yalnızca tazeyse açar.
 */
object PhoneWatch {
    private const val UNPLUG_QUIET_MS = 60_000L

    private var rx: BroadcastReceiver? = null
    private var lowSent = false
    private var lastUnplug = 0L

    /** Telefonun açıldığı an; saniye oynamasın diye dakikaya yuvarlı değil, karşılaştırma toleranslı. */
    fun bootAt(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    fun start(c: Context) {
        checkBoot(c)
        if (rx != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, i: Intent) {
                when (i.action) {
                    Intent.ACTION_POWER_DISCONNECTED -> unplugged(ctx)
                    Intent.ACTION_POWER_CONNECTED -> lowSent = false
                }
            }
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_POWER_CONNECTED)
        }
        // Sistem yayını; dışa açık kayıt Android 14'te zorunlu ama yalnızca sistem gönderebiliyor.
        ContextCompat.registerReceiver(c, r, f, ContextCompat.RECEIVER_EXPORTED)
        rx = r
    }

    fun stop(c: Context) {
        rx?.let { runCatching { c.unregisterReceiver(it) } }
        rx = null
    }

    /**
     * Servis her açılışta bakıyor; açılış anı kayıtlıdan iki dakikadan fazla
     * farklıysa telefon yeniden başlamış. Güncelleme ya da servisin yeniden
     * kurulması açılış anını değiştirmiyor, uyarı çıkmaz. İlk kurulumda da çıkmaz.
     */
    private fun checkBoot(c: Context) {
        val now = bootAt()
        val prev = Prefs.bootAt(c)
        Prefs.setBootAt(c, now)
        if (prev == 0L || kotlin.math.abs(now - prev) < 120_000) return
        Diag.log("telefon", "yeniden başlamış")
        Bus.push(c, msg("phone_event", "kind" to "boot", "at" to now, "batt" to battery(c)))
    }

    private fun unplugged(c: Context) {
        val now = System.currentTimeMillis()
        // Gevşek kablo saniyede bir takılıp çıkabiliyor.
        if (now - lastUnplug < UNPLUG_QUIET_MS) return
        lastUnplug = now
        Diag.log("telefon", "şarjdan çıkarıldı")
        Bus.push(c, msg("phone_event", "kind" to "unplug", "batt" to battery(c)))
    }

    /** Nabızla birlikte (20 sn) çağrılıyor. */
    fun onStatus(c: Context, batt: Int, charging: Boolean) {
        val (fire, sent) = PhoneEvents.lowStep(batt, charging, lowSent)
        lowSent = sent
        if (fire) {
            Diag.log("telefon", "pil azaldı: %$batt")
            Bus.push(c, msg("phone_event", "kind" to "low", "batt" to batt))
        }
    }

    private fun battery(c: Context): Int = runCatching {
        c.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }.getOrDefault(-1)
}

/** Saf kurallar ve istemcideki bildirim metni; JVM testinde çalışıyor. */
object PhoneEvents {
    const val LOW = 15
    const val LOW_RESET = 25

    /**
     * Pil uyarısı: %[LOW] ve altına inince bir kez; şarja takılınca ya da
     * %[LOW_RESET]'e çıkınca yeniden kurulur, eşikte oynayan pil uyarı yağdırmaz.
     * Dönen: (şimdi uyar, yeni "uyarıldı" durumu).
     */
    fun lowStep(batt: Int, charging: Boolean, sent: Boolean): Pair<Boolean, Boolean> = when {
        batt < 0 -> false to sent
        charging || batt >= LOW_RESET -> false to false
        batt <= LOW && !sent -> true to true
        else -> false to sent
    }

    /** (başlık, metin); tanınmayan olay için null (yeni sunucu, eski istemci). */
    fun text(kind: String, batt: Int): Pair<String, String>? {
        val pct = if (batt >= 0) "Pil %$batt" else ""
        return when (kind) {
            "boot" -> "SIM'li telefon yeniden başladı" to
                    listOf("Çağrı ve SMS aktarımı yeniden çalışıyor", pct).filter { it.isNotBlank() }.joinToString(" · ")
            "unplug" -> "SIM'li telefon şarjdan çıkarıldı" to pct.ifBlank { "Şarj kablosu çıktı" }
            "low" -> "SIM'li telefonun pili azaldı" to (pct.ifBlank { "Pil az" } + " · şarja takılmalı")
            else -> null
        }
    }
}
