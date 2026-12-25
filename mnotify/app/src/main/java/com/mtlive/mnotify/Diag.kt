package com.mtlive.mnotify

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Her süreç başlangıcında bildirim kanallarını, tanı günlüğünü ve çökme
 * yakalayıcıyı kurar. Yayın alıcıları servis olmadan da süreç başlatabildiği
 * için bu iş servislerin değil uygulamanın.
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Diag.init(this)
        Notif.init(this)
        Diag.log("süreç", "başladı, rol=${Prefs.role(this).ifBlank { "yok" }}, sürüm=${ApkShare.versionName(this)}")
        // Sürüm kimliği el sıkışmada gerekiyor; APK'yı orada okumak bağlantıyı geciktirmesin.
        kotlin.concurrent.thread { ApkShare.sha(this) }
    }
}

/**
 * Uygulamanın kendi tanı günlüğü ve sorun raporu.
 *
 * logcat kısa ömürlü: meşgul bir telefonda bir iki saatte dönüyor, süreç
 * ölünce de o sürecin satırlarını bulmak zorlaşıyor. Burada önemli olaylar
 * (bağlantı denemeleri, el sıkışma, kopmalar, hatalar, çökmeler) diske yazılıyor.
 *
 * Mesaj metni, kişi adı ve anahtar hiç yazılmıyor. Numara yazılan yer de yok;
 * yine de rapor paylaşılmadan önce [Scrub]'dan geçiyor.
 */
object Diag {
    private const val TAG = "MNotify"
    private const val KEEP = 1500
    private const val TRIM_AT = 2500

    private var file: File? = null
    private var count = 0
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val recent = HashMap<String, Long>()

    @Synchronized
    fun init(c: Context) {
        if (file != null) return
        val f = File(c.applicationContext.filesDir, "diag.log")
        file = f
        count = try {
            if (f.exists()) f.useLines { it.count() } else 0
        } catch (e: Exception) {
            0
        }
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { write("çöktü", "${t.name}: " + Log.getStackTraceString(e)) }
            prev?.uncaughtException(t, e)
        }
    }

    fun log(tag: String, text: String) {
        Log.i(TAG, "[$tag] $text")
        write(tag, text)
    }

    /**
     * İstisnanın türü ve mesajının başı. Mesaj kısaltılıyor: JSON ayrıştırma
     * hataları ayrıştırılamayan satırın tamamını, yani bir SMS'i taşıyabiliyor.
     */
    fun err(tag: String, what: String, e: Throwable?, withMessage: Boolean = true) {
        val m = if (withMessage) e?.message?.take(120)?.replace('\n', ' ').orEmpty() else ""
        log(tag, "$what: ${e?.javaClass?.simpleName ?: "?"}" + if (m.isNotBlank()) " - $m" else "")
    }

    /**
     * Aynı anahtarla son [quietMs] içinde yazıldıysa atlar. Bluetooth kapalıyken
     * dinleyici birkaç saniyede bir düşüyor, bağlanamayan istemci üç saniyede bir
     * deniyor; her seferini yazmak günlüğü bir saatte doldururdu.
     */
    fun throttled(key: String, tag: String, text: String, quietMs: Long = 10 * 60_000L) {
        val now = System.currentTimeMillis()
        synchronized(recent) {
            val last = recent[key]
            if (last != null && now - last < quietMs) return
            recent[key] = now
        }
        log(tag, text)
    }

    @Synchronized
    private fun write(tag: String, text: String) {
        val f = file ?: return
        try {
            f.appendText("${fmt.format(Date())} [$tag] $text\n")
            count += 1 + text.count { it == '\n' }
            if (count > TRIM_AT) {
                val keep = f.readLines().takeLast(KEEP)
                f.writeText(keep.joinToString("\n", postfix = "\n"))
                count = keep.size
            }
        } catch (e: Exception) {
        }
    }

    @Synchronized
    private fun tail(): String = try {
        file?.takeIf { it.exists() }?.readLines()?.takeLast(KEEP)?.joinToString("\n").orEmpty()
    } catch (e: Exception) {
        ""
    }

    // ------------------------------------------------------------- rapor

    /**
     * Bu telefonun raporu: durum özeti, uygulama günlüğü, logcat'teki uyarılar
     * ve çökmeler. Ayıklanmış döner. Disk ve süreç işi yapar; ana thread'de
     * çağrılmamalı.
     *
     * Uygulama logcat'te yalnızca kendi satırlarını görebiliyor (Android 4.1'den
     * beri), yani bu ek izin istemiyor ve başka uygulamaların günlüğünü taşımıyor.
     */
    fun report(c: Context): String {
        val sb = StringBuilder()
        sb.append("=== ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" ===\n")
        facts(c).forEach { (k, v) -> sb.append(k).append(": ").append(v).append('\n') }
        sb.append("\n--- Uygulama günlüğü ---\n").append(tail()).append('\n')
        sb.append("\n--- logcat: uyarılar ve hatalar ---\n")
            .append(logcat("-d", "-v", "threadtime", "-t", "800", "*:W")).append('\n')
        sb.append("\n--- logcat: çökmeler ---\n")
            .append(logcat("-d", "-b", "crash", "-v", "threadtime")).append('\n')
        return Scrub.text(sb.toString(), Prefs.key(c))
    }

    private fun logcat(vararg args: String): String = try {
        val p = ProcessBuilder(listOf("logcat") + args).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread {
            runCatching {
                p.inputStream.bufferedReader().forEachLine {
                    if (out.length < 400_000) out.append(it).append('\n')
                }
            }
        }
        reader.start()
        // logcat -d kendiliğinden biter; bitmezse rapor beklemesin.
        if (!p.waitFor(6, TimeUnit.SECONDS)) p.destroy()
        reader.join(2000)
        out.toString().ifBlank { "(boş)\n" }
    } catch (e: Exception) {
        "(okunamadı: ${e.javaClass.simpleName})\n"
    }

    private fun facts(c: Context): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        fun add(k: String, v: Any?) {
            out += k to (v?.toString() ?: "?")
        }
        val day = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        add("Zaman", day.format(Date()))
        add("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        add("Uygulama", ApkShare.version(c))
        add("Kuruldu", runCatching {
            day.format(Date(c.packageManager.getPackageInfo(c.packageName, 0).lastUpdateTime))
        }.getOrNull())
        val role = Prefs.role(c)
        add("Rol", role.ifBlank { "seçilmedi" })
        if (role == "client") {
            add(
                "Bağlantı",
                if (ClientService.connected) "bağlı (${ClientService.transport}) ${ClientService.peer}" else "yok"
            )
            add("Son hata", ClientService.authError ?: "-")
            add("SIM'li telefonun sürümü", ClientService.peerApp.ifBlank { "bilinmiyor" })
        }
        if (role == "client") {
            add("SIM'li telefonun yetenekleri", Remote.caps.sorted().joinToString(",").ifBlank { "bildirmiyor" })
            add("SIM'li telefonun yetkileri", Remote.flags.sorted().joinToString(",").ifBlank { "-" })
        }
        if (role == "server") {
            add("İstemciler", Bus.describe().ifBlank { "yok" })
            add("Bluetooth paylaşımı", Tether.status)
            add("SMS yazma", "varsayılan=${Sms.isDefault(c)} izin=${Sms.writeOp(c)}")
            add("Arama tarama rolü", Blocked.hasRole(c))
            add("Engellenen numara", Blocked.all(c).size)
            add("Bildirim erişimi", "${AppNotifs.access(c)}, iletilen uygulama ${AppNotifs.chosenCount(c)}")
            add("Zamanlanmış SMS", Scheduled.all(c).size)
            // Anahtar ve konu yazılmıyor, yalnızca hangi yolun kurulu olduğu.
            val f = Forward.config(c)
            add("İletim", "açık=${f.on} mod=${f.mode} telegram=${f.telegram} ntfy=${f.ntfy} bekleyen=${Forward.pending(c)}")
        }
        add("Shell", "${Adb.status} (${if (Adb.tls) "kablosuz hata ayıklama" else "TCP ${Adb.LEGACY_PORT}"})")
        add("Hızlı aktarım", "açık=${Prefs.fast(c)} izin=${FastAp.permitted(c)}")
        add(
            "Ayarlar",
            "port=${Prefs.port(c)} bt=${Prefs.bluetooth(c)} önceBt=${Prefs.btFirst(c)} " +
                    "ble=${Prefs.ble(c)} paylaşımıTut=${Prefs.keepTether(c)} elleAdres=${Prefs.host(c).ifBlank { "-" }} " +
                    "bulunan=${Prefs.found(c).ifBlank { "-" }} gün=${Prefs.historyDays(c)}"
        )
        add("İzinler", permissions(c))
        add(
            "Pil muafiyeti",
            c.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(c.packageName)
        )
        val nm = c.getSystemService(NotificationManager::class.java)
        add("Bildirimler", nm?.areNotificationsEnabled())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            add("Tam ekran bildirim", nm?.canUseFullScreenIntent())
        }
        add("Varsayılan SMS", Sms.isDefault(c))
        add("Uygulama kurma izni", c.packageManager.canRequestPackageInstalls())
        add("SIM", Sims.list(c).joinToString { "${it.slot + 1}:${it.label}" }.ifBlank { "yok ya da izin yok" })
        val bt = runCatching { c.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
        add(
            "Bluetooth", when {
                bt == null -> "yok"
                runCatching { bt.isEnabled }.getOrDefault(false) != true -> "kapalı"
                else -> "açık, LE ilanı " +
                        if (runCatching { bt.isMultipleAdvertisementSupported }.getOrDefault(false)) "var" else "yok"
            }
        )
        return out
    }

    private fun permissions(c: Context): String {
        val want = mutableListOf(
            Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS,
            Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.CALL_PHONE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) want += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            want += Manifest.permission.BLUETOOTH_CONNECT
            want += Manifest.permission.BLUETOOTH_SCAN
            want += Manifest.permission.BLUETOOTH_ADVERTISE
        }
        val missing = want.filter { c.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        return if (missing.isEmpty()) "hepsi var"
        else "eksik: " + missing.joinToString { it.substringAfterLast('.') }
    }

    /**
     * Paylaşılacak dosya: bu telefonun raporu, bağlıysa diğerininki de. Ağ ve
     * disk işi yapar, karşı tarafı 20 saniyeye kadar bekler; ana thread'de
     * çağrılmamalı.
     */
    fun bundle(c: Context): File {
        val parts = ArrayList<String>()
        parts += report(c)
        parts += askPeers(c)
        val dir = File(c.cacheDir, "share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val name = "mnotify-rapor-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".txt"
        return File(dir, name).apply { writeText(parts.joinToString("\n\n")) }
    }

    private fun askPeers(c: Context): List<String> {
        val head = "=== Diğer telefon ===\n"
        resetInbox()
        val req = msg("diag_req")
        val n = when (Prefs.role(c)) {
            "client" -> when {
                !ClientService.connected -> 0
                // Yüzlerce kilobayt; LE üzerinden dakikalar sürer.
                ClientService.transport == "ble" -> return listOf(head + "(Bluetooth LE üzerinden istenmiyor, çok yavaş)")
                ClientService.sendNow(req) -> 1
                else -> 0
            }

            "server" -> Bus.authed().filter { it.kind != "ble" }.count { it.write(req.toString()) }
            else -> 0
        }
        if (n == 0) return listOf(head + "(bağlı değil, raporu alınamadı)")
        val got = collect(n, 20_000).map { Scrub.text(it, Prefs.key(c)) }
        return if (got.size >= n) got
        else got + (head + "(20 saniyede cevap gelmedi; o telefondaki sürüm rapor desteklemiyor olabilir)")
    }

    // ------------------------------------------------------- karşı telefonun raporu

    /** Karşı telefonlardan gelen raporlar; [collect] boşaltır. */
    private val inbox = LinkedBlockingQueue<String>()

    /** Karşı telefondan "diag" geldi. */
    fun received(o: JSONObject) {
        inbox.offer(o.optString("text"))
    }

    /** Yeni bir istekten önce eski cevapları at; geç gelen bir cevap yeni rapora karışmasın. */
    fun resetInbox() = inbox.clear()

    /** En çok [expected] cevap, en çok [timeoutMs] bekler. */
    fun collect(expected: Int, timeoutMs: Long): List<String> {
        val out = ArrayList<String>()
        val until = System.currentTimeMillis() + timeoutMs
        while (out.size < expected) {
            val left = until - System.currentTimeMillis()
            if (left <= 0) break
            out += inbox.poll(left, TimeUnit.MILLISECONDS) ?: break
        }
        return out
    }
}
