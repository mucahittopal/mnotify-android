package com.mtlive.mnotify

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.lang.reflect.InvocationTargetException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SIM'li telefonda Bluetooth internet paylaşımını açık tutar.
 *
 * Android paylaşım anahtarını kalıcı saklamıyor: Bluetooth kapanıp açılınca,
 * Bluetooth yığını yeniden başlayınca ya da telefon yeniden açılınca paylaşım
 * kapalı gelir. Gizli BluetoothPan.setBluetoothTethering çağrısıyla geri
 * açılıyor; Android 10'da (LG) BLUETOOTH_ADMIN yetiyor. Android 13'ten
 * itibaren çağrı sistem iznine bağlandı; orada [status] bunu söyler, başka
 * bir şey yapılmaz.
 *
 * Anahtar açıkken paylaşımı kullanıcı kapatsa da geri açılır; kapatmak için
 * önce Ayarlar'daki anahtar kapatılmalı.
 *
 * Paylaşım kapanınca ikinci telefonun bağlantısı düşer ve geri açılması onu
 * kendiliğinden bağlamaz: Android bu bağlantıyı yalnızca internet alan
 * taraftan başlatabiliyor.
 */
object Tether {
    /** BluetoothProfile.PAN; Android 13'e kadar gizli sabit. */
    private const val PAN = 5
    private const val PAN_STATE = "android.bluetooth.pan.profile.action.CONNECTION_STATE_CHANGED"
    private const val PAN_ROLE = "android.bluetooth.pan.extra.LOCAL_ROLE"
    private const val ROLE_PANU = 2
    private const val EVERY_MS = 60_000L

    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var app: Context? = null
    private var adapter: BluetoothAdapter? = null
    private var rx: BroadcastReceiver? = null

    @Volatile
    private var pan: BluetoothProfile? = null

    /** Son bakışta açık mıydı; Bluetooth açıkken kapanırsa günlüğe düşer. */
    private var wasOn: Boolean? = null

    /** Çağrı bu cihazda çalışmıyor: bir daha denenmez. */
    private var unsupported = false
    private var restored = 0
    private var lastRestore = 0L

    /** Bekçi çalışıyor mu (anahtar açık ve servis ayakta). */
    val active: Boolean get() = app != null

    /** Ayarlar ekranında ve sorun raporunda gösterilen tek satır. */
    @Volatile
    var status = "Kapalı"
        private set

    private val tick = object : Runnable {
        override fun run() {
            check("periyodik")
            main.postDelayed(this, EVERY_MS)
        }
    }

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            pan = proxy
            check("profil hazır")
        }

        override fun onServiceDisconnected(profile: Int) {
            pan = null
        }
    }

    /** Ana thread'de çağrılmalı. */
    fun start(c: Context) {
        if (app != null) return
        val ctx = c.applicationContext
        val ad = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        if (ad == null) {
            status = "Bu telefonda Bluetooth yok"
            return
        }
        app = ctx
        adapter = ad
        unsupported = false
        wasOn = null
        status = "Bekleniyor"
        val ok = try {
            ad.getProfileProxy(ctx, listener, PAN)
        } catch (e: Exception) {
            Diag.err("paylaşım", "profil alınamadı", e)
            false
        }
        if (!ok) status = "Bluetooth paylaşım profili alınamadı"

        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = onEvent(i)
        }
        val f = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(PAN_STATE)
        }
        // İkisi de korumalı sistem yayını; başka uygulama gönderemez.
        ContextCompat.registerReceiver(ctx, r, f, ContextCompat.RECEIVER_EXPORTED)
        rx = r
        main.postDelayed(tick, EVERY_MS)
        Diag.log("paylaşım", "izleniyor")
    }

    fun stop() {
        val ctx = app ?: return
        main.removeCallbacks(tick)
        rx?.let { runCatching { ctx.unregisterReceiver(it) } }
        rx = null
        pan?.let { p -> runCatching { adapter?.closeProfileProxy(PAN, p) } }
        pan = null
        adapter = null
        app = null
        status = "Kapalı"
    }

    private fun onEvent(i: Intent) {
        when (i.action) {
            BluetoothAdapter.ACTION_STATE_CHANGED ->
                when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                    BluetoothAdapter.STATE_OFF -> {
                        Diag.log("paylaşım", "Bluetooth kapandı")
                        status = "Bluetooth kapalı"
                        wasOn = null
                    }
                    // Profil yeniden bağlanınca da bakılıyor; bu yedek.
                    BluetoothAdapter.STATE_ON -> {
                        Diag.log("paylaşım", "Bluetooth açıldı")
                        main.postDelayed({ check("Bluetooth açıldı") }, 3000)
                    }
                }

            PAN_STATE -> {
                // Bu telefon başka bir cihazdan internet alıyorsa bizi ilgilendirmez.
                if (i.getIntExtra(PAN_ROLE, 0) == ROLE_PANU) return
                when (i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                    BluetoothProfile.STATE_CONNECTED -> Diag.log("paylaşım", "bir cihaz internete bağlandı")
                    BluetoothProfile.STATE_DISCONNECTED -> Diag.log("paylaşım", "bir cihazın internet bağlantısı koptu")
                }
                main.postDelayed({ check("bağlantı değişti") }, 1000)
            }
        }
    }

    private fun check(why: String) {
        val p = pan ?: return
        if (unsupported) return
        if (adapter?.isEnabled != true) {
            status = "Bluetooth kapalı"
            return
        }
        val on = call(p, "isTetheringOn") as? Boolean ?: return
        if (on) {
            wasOn = true
            status = describe(p)
            return
        }
        Diag.log(
            "paylaşım",
            if (wasOn == true) "Bluetooth açıkken kapandı ($why), geri açılıyor"
            else "kapalı bulundu ($why), açılıyor"
        )
        wasOn = false
        if (call(p, "setBluetoothTethering", true) == null) return
        main.postDelayed({
            if (call(p, "isTetheringOn") == true) {
                restored++
                lastRestore = System.currentTimeMillis()
                wasOn = true
                status = describe(p)
                Diag.log("paylaşım", "açıldı")
            } else {
                status = "Açılamadı"
                Diag.log("paylaşım", "açma çağrısı etkisiz kaldı")
            }
        }, 1500)
    }

    private fun describe(p: BluetoothProfile): String {
        val n = runCatching { p.connectedDevices.size }.getOrNull()
        val who = when (n) {
            null -> ""
            0 -> " · bağlı cihaz yok"
            else -> " · $n cihaz bağlı"
        }
        val back = if (restored == 0) "" else
            " · $restored kez geri açıldı, son " +
                    SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date(lastRestore))
        return "Açık$who$back"
    }

    /**
     * Gizli metotlar yansımayla. Bulunamazsa ya da izin reddedilirse bir daha
     * denenmez. Başarılı void çağrı Unit döner, hata null.
     */
    private fun call(p: BluetoothProfile, name: String, arg: Boolean? = null): Any? = try {
        if (arg == null) p.javaClass.getMethod(name).invoke(p)
        else {
            p.javaClass.getMethod(name, Boolean::class.javaPrimitiveType).invoke(p, arg)
            Unit
        }
    } catch (e: InvocationTargetException) {
        val cause = e.cause ?: e
        if (cause is SecurityException) {
            unsupported = true
            status = "Android izin vermiyor"
            Diag.err("paylaşım", "$name reddedildi", cause)
        } else {
            Diag.err("paylaşım", "$name hata verdi", cause)
        }
        null
    } catch (e: ReflectiveOperationException) {
        unsupported = true
        status = "Bu Android sürümünde uygulama açamıyor"
        Diag.err("paylaşım", "$name kullanılamıyor", e)
        null
    }
}
