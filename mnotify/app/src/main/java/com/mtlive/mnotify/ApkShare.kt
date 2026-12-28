package com.mtlive.mnotify

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.IntentCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Uygulamanın kendisini köprü üzerinden diğer telefona gönderip kurdurmak.
 *
 * Bilgisayarda tek USB yuvası var; yeni sürümü bir telefona kablo ile kurup
 * diğerine buradan geçirmek kabloyu takıp çıkarmayı ortadan kaldırıyor.
 *
 * Akış (iki yönde de aynı, rol fark etmiyor):
 *   gönderen  apk_offer {sha, size, ver}
 *   alan      apk_want  {sha, ok, why}
 *   gönderen  apk_chunk {sha, off, d}  ... apk_end {sha, size}
 *   alan      apk_state {stage, detail}
 *
 * Güvenlik: yalnızca el sıkışmayı geçmiş, yani anahtarı bilen karşı taraf
 * teklif yapabiliyor. Alan taraf boyutu, SHA-256'yı, paket adını ve imzayı
 * kendisininkiyle karşılaştırıyor; sistem de aynı imzayla imzalanmamış bir
 * güncellemeyi zaten kurmuyor.
 *
 * Sürüm numarası (versionCode) her derlemede aynı kaldığı için sürüm kimliği
 * APK'nın SHA-256'sı.
 */
object ApkShare {
    private const val CHUNK = 48 * 1024
    private const val MAX = 200L * 1024 * 1024

    private val enc = Base64.getEncoder()
    private val dec = Base64.getDecoder()

    /** Ayarlar ekranındaki durum satırı; boşsa gösterilmez. */
    @Volatile
    var status = ""
        private set

    /** Son gönderdiğimiz APK; karşı taraf bu kimlikle bağlanınca kurulmuş demektir. */
    @Volatile
    var sentSha = ""
        private set

    private val sending = AtomicBoolean(false)

    // ------------------------------------------------------------ kendi APK'mız

    fun versionName(c: Context): String = runCatching {
        c.packageManager.getPackageInfo(c.packageName, 0).versionName
    }.getOrNull() ?: "?"

    /** "1.0 (3fa2c9d1)" */
    fun version(c: Context): String = "${versionName(c)} (${sha(c).take(8)})"

    private var shaKey = ""
    private var shaVal = ""

    /**
     * Kurulu APK'nın SHA-256'sı. Paket her kurulumda başka bir dizine
     * yerleştiği için önbellek yol + kurulum zamanıyla anahtarlanıyor; ~40 MB'ı
     * her süreç başlangıcında yeniden okumamak için diske de yazılıyor.
     */
    @Synchronized
    fun sha(c: Context): String {
        val ai = c.applicationInfo
        val key = ai.sourceDir + "|" + runCatching {
            c.packageManager.getPackageInfo(c.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        if (key == shaKey && shaVal.isNotBlank()) return shaVal
        val sp = c.getSharedPreferences("mnotify_apk", Context.MODE_PRIVATE)
        var v = if (sp.getString("key", "") == key) sp.getString("sha", "").orEmpty() else ""
        if (v.isBlank()) {
            v = runCatching { sha256(File(ai.sourceDir)) }.getOrDefault("")
            if (v.isNotBlank()) sp.edit().putString("key", key).putString("sha", v).apply()
        }
        shaKey = key
        shaVal = v
        return v
    }

    private fun sha256(f: File): String = sha256(f.inputStream())

    private fun sha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        input.use {
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ------------------------------------------------------ hızlı WiFi yolu

    /** Sunucu: bu cihazlar hızlı WiFi'dan bağlanınca güncelleme önerilecek (cihaz adı -> son geçerlilik). */
    private val auto = ConcurrentHashMap<String, Long>()

    fun expect(device: String) {
        auto[device] = System.currentTimeMillis() + 5 * 60_000L
    }

    fun takeAuto(device: String): Boolean = (auto.remove(device) ?: 0L) > System.currentTimeMillis()

    /**
     * "Bu sürümü gönder" düğmesi. Hızlı aktarım açıksa ve karşı taraf
     * Bluetooth'tan bağlıysa önce geçici yerel WiFi kurulur (FastLink.kt),
     * teklif oradan gider; olmazsa mevcut bağlantıdan. Ağ işi, ana thread'de değil.
     */
    fun send(c: Context, role: String) {
        val mine = sha(c)
        if (role == "client") {
            if (Prefs.fast(c) && ClientService.transport == "bt" && Remote.has("fast")) {
                ClientService.fastThen = "apk"
                setStatus(c, "Hızlı WiFi isteniyor")
                if (ClientService.send(msg("fast_req"))) return
                ClientService.fastThen = ""
            }
            offer(c, ClientService.transport) { ClientService.sendNow(it) }
            return
        }
        Bus.authed().filter { it.app != mine }.forEach { p ->
            if (Prefs.fast(c) && p.kind == "bt" && "fast" in p.caps) {
                expect(p.device)
                setStatus(c, "Hızlı WiFi açılıyor")
                FastAp.request(c) { r ->
                    if (r.optString("t") == "fast_ap") Bus.to(p, r.put("then", "apk"))
                    else {
                        auto.remove(p.device)
                        setStatus(c, "Hızlı WiFi olmadı (${r.optString("why")}), Bluetooth'tan gönderiliyor")
                        thread { offer(c, p.kind) { p.write(it.toString()) } }
                    }
                }
            } else offer(c, p.kind) { p.write(it.toString()) }
        }
    }

    /** İkinci telefon yerel ağa giremedi; sunucu teklifi eski yoldan yapsın. */
    fun fastFailed(c: Context, device: String, why: String, write: (JSONObject) -> Boolean) {
        if (!takeAuto(device)) return
        setStatus(c, "Hızlı WiFi olmadı" + (if (why.isBlank()) "" else " ($why)") + ", Bluetooth'tan gönderiliyor")
        thread { offer(c, "bt", write) }
    }

    // --------------------------------------------------------------- gönderen

    /**
     * Bu telefondaki sürümü karşıya önerir. [write] satırı eşzamanlı yazar ve
     * başarısını döner; ağ işi yaptığı için ana thread'de çağrılmamalı.
     */
    fun offer(c: Context, kind: String, write: (JSONObject) -> Boolean): Boolean {
        if (kind == "ble") {
            setStatus(c, "Bluetooth LE çok yavaş, WiFi ya da klasik Bluetooth gerekiyor")
            return false
        }
        if (!c.applicationInfo.splitSourceDirs.isNullOrEmpty()) {
            setStatus(c, "Bu kurulum parçalı (Android Studio), tek APK olarak gönderilemez")
            return false
        }
        val f = File(c.applicationInfo.sourceDir)
        val ok = write(msg("apk_offer", "sha" to sha(c), "size" to f.length(), "ver" to versionName(c)))
        setStatus(c, if (ok) "Diğer telefona soruldu" else "Bağlantı yok")
        return ok
    }

    /** Karşı taraf teklife cevap verdi; kabul ettiyse dosya ayrı bir thread'de akar. */
    fun onWant(c: Context, o: JSONObject, write: (JSONObject) -> Boolean) {
        if (!o.optBoolean("ok")) {
            setStatus(c, "Diğer telefon almadı: " + o.optString("why").ifBlank { "sebep yok" })
            return
        }
        val sha = sha(c)
        if (o.optString("sha") != sha) return
        if (!sending.compareAndSet(false, true)) return
        thread(name = "apk-out") {
            try {
                stream(c, sha, write)
            } finally {
                sending.set(false)
            }
        }
    }

    private fun stream(c: Context, sha: String, write: (JSONObject) -> Boolean) {
        val f = File(c.applicationInfo.sourceDir)
        val size = f.length()
        var off = 0L
        var shown = -1
        val t0 = SystemClock.elapsedRealtime()
        Diag.log("apk", "gönderiliyor ${sha.take(8)}, $size bayt")
        try {
            f.inputStream().buffered(CHUNK).use { input ->
                val buf = ByteArray(CHUNK)
                while (true) {
                    var n = 0
                    while (n < buf.size) {
                        val r = input.read(buf, n, buf.size - n)
                        if (r < 0) break
                        n += r
                    }
                    if (n == 0) break
                    val d = enc.encodeToString(if (n == buf.size) buf else buf.copyOf(n))
                    if (!write(msg("apk_chunk", "sha" to sha, "off" to off, "d" to d))) {
                        fail(c, "Gönderim yarıda kesildi (bağlantı koptu)")
                        return
                    }
                    off += n
                    val pct = (off * 100 / size).toInt()
                    if (pct != shown) {
                        shown = pct
                        status = "Gönderiliyor %$pct"
                        Notif.apk(c, "Güncelleme gönderiliyor", "%$pct", pct, ongoing = true)
                    }
                    if (n < buf.size) break
                }
            }
        } catch (e: Exception) {
            Diag.err("apk", "okunamadı", e)
            fail(c, "APK okunamadı")
            return
        }
        if (!write(msg("apk_end", "sha" to sha, "size" to off))) {
            fail(c, "Gönderim yarıda kesildi (bağlantı koptu)")
            return
        }
        sentSha = sha
        val took = rate(off, t0)
        Diag.log("apk", "gönderildi: $took")
        setStatus(c, "Gönderildi ($took), diğer telefon doğruluyor")
        Notif.apk(c, "Güncelleme gönderildi", "Diğer telefon kuruyor")
    }

    /** Karşı tarafın kurulum aşamaları. */
    fun onState(c: Context, o: JSONObject) {
        val detail = o.optString("detail")
        Diag.log("apk", "karşı taraf: ${o.optString("stage")} $detail")
        setStatus(c, "Diğer telefon: $detail")
        if (o.optString("stage") in setOf("failed", "confirm")) {
            Notif.apk(c, "Güncelleme", "Diğer telefon: $detail")
        }
    }

    /** Karşı taraf yeni kimliğiyle bağlandı; gönderdiğimiz sürüm kurulmuş. */
    fun peerConnected(c: Context, peerSha: String) {
        if (sentSha.isNotBlank() && peerSha == sentSha) {
            sentSha = ""
            setStatus(c, "Diğer telefon güncellendi")
            Notif.apk(c, "Güncelleme", "Diğer telefon yeni sürümle bağlandı")
        }
    }

    /**
     * "41,8 MB, 12,3 sn, 3,40 MB/sn": hızlı WiFi ile Bluetooth'u karşılaştırmak
     * için. Bluetooth ~0,12 MB/sn; tek ondalıkla 0,1'e yuvarlanıyordu.
     */
    private fun rate(bytes: Long, t0: Long): String {
        val ms = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1)
        val mb = bytes / 1_000_000.0
        return String.format(Locale.forLanguageTag("tr"), "%.1f MB, %.1f sn, %.2f MB/sn", mb, ms / 1000.0, mb * 1000 / ms)
    }

    private fun fail(c: Context, why: String) {
        Diag.log("apk", "hata: $why")
        setStatus(c, why)
        Notif.apk(c, "Güncelleme", why)
    }

    fun setStatus(c: Context, s: String) {
        status = s
        Stores.changed()
    }

    // ------------------------------------------------------------------ alan

    private var inSha = ""
    private var inSize = 0L
    private var inGot = 0L
    private var inOut: FileOutputStream? = null
    private var inShown = -1
    private var inT0 = 0L

    /** Alan taraftan gönderene durum yollamak için; teklif geldiğinde ayarlanır. */
    @Volatile
    private var reply: ((JSONObject) -> Boolean)? = null

    private fun incoming(c: Context) = File(File(c.cacheDir, "apk").apply { mkdirs() }, "gelen.apk")

    @Synchronized
    fun onOffer(c: Context, o: JSONObject, kind: String, write: (JSONObject) -> Boolean) {
        val sha = o.optString("sha")
        val size = o.optLong("size")
        val why = when {
            kind == "ble" -> "Bluetooth LE üzerinden alınmıyor"
            !sha.matches(Regex("[0-9a-f]{64}")) -> "geçersiz teklif"
            sha == sha(c) -> "bu sürüm zaten kurulu"
            size <= 0 || size > MAX -> "boyut uygun değil"
            c.cacheDir.usableSpace < size * 3 -> "yer yok"
            else -> null
        }
        if (why != null) {
            Diag.log("apk", "teklif reddedildi: $why")
            write(msg("apk_want", "sha" to sha, "ok" to false, "why" to why))
            return
        }
        // Yarım kalmış bir önceki aktarım varsa baştan.
        runCatching { inOut?.close() }
        val f = incoming(c)
        f.delete()
        inOut = FileOutputStream(f)
        inSha = sha
        inSize = size
        inGot = 0
        inShown = -1
        inT0 = SystemClock.elapsedRealtime()
        reply = write
        Diag.log("apk", "teklif kabul: ${sha.take(8)} ${o.optString("ver")} $size bayt")
        setStatus(c, "Diğer telefondan güncelleme alınıyor")
        write(msg("apk_want", "sha" to sha, "ok" to true))
    }

    @Synchronized
    fun onChunk(c: Context, o: JSONObject) {
        val out = inOut ?: return
        if (o.optString("sha") != inSha) return
        if (o.optLong("off", -1) != inGot) {
            abort(c, "parçalar sırasız geldi")
            return
        }
        val d = try {
            dec.decode(o.optString("d"))
        } catch (e: Exception) {
            abort(c, "bozuk parça")
            return
        }
        if (inGot + d.size > inSize) {
            abort(c, "beklenenden büyük")
            return
        }
        try {
            out.write(d)
        } catch (e: Exception) {
            abort(c, "diske yazılamadı")
            return
        }
        inGot += d.size
        val pct = (inGot * 100 / inSize).toInt()
        if (pct != inShown) {
            inShown = pct
            status = "Alınıyor %$pct"
            Notif.apk(c, "Güncelleme alınıyor", "%$pct", pct, ongoing = true)
        }
    }

    @Synchronized
    fun onEnd(c: Context, o: JSONObject) {
        val out = inOut ?: return
        if (o.optString("sha") != inSha) return
        inOut = null
        runCatching { out.fd.sync() }
        runCatching { out.close() }
        val f = incoming(c)
        val sha = inSha
        if (inGot != inSize || o.optLong("size") != inSize) {
            abort(c, "eksik geldi")
            return
        }
        Diag.log("apk", "alındı: ${rate(inGot, inT0)}")
        // Doğrulama ve kurulum saniyeler sürebiliyor; okuma döngüsü beklemesin.
        thread(name = "apk-install") { verifyAndInstall(c, f, sha) }
    }

    private fun verifyAndInstall(c: Context, f: File, sha: String) {
        val why = try {
            when {
                sha256(f) != sha -> "SHA-256 tutmuyor"
                else -> checkPackage(c, f)
            }
        } catch (e: Exception) {
            Diag.err("apk", "doğrulanamadı", e)
            "doğrulanamadı"
        }
        if (why != null) {
            synchronized(this) { abort(c, why) }
            return
        }
        report(c, "installing", "Kuruluyor")
        Notif.apk(c, "Güncelleme", "Kuruluyor")
        try {
            install(c, f)
        } catch (e: Exception) {
            Diag.err("apk", "kurulum başlatılamadı", e)
            report(c, "failed", "Kurulum başlatılamadı: ${e.javaClass.simpleName}")
            Notif.apk(c, "Güncelleme", "Kurulum başlatılamadı")
        }
    }

    /** null: uygun. Paket adı ve imza bu uygulamanınkiyle aynı olmalı. */
    @Suppress("DEPRECATION")
    private fun checkPackage(c: Context, f: File): String? {
        val pm = c.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val theirs = pm.getPackageArchiveInfo(f.path, flags) ?: return "APK okunamadı"
        if (theirs.packageName != c.packageName) return "başka bir uygulama (${theirs.packageName})"
        val mine = signers(pm.getPackageInfo(c.packageName, flags))
        val other = signers(theirs)
        // Arşivden imza okunamayan sürümler var; o durumda karar sistemde.
        if (mine.isNotEmpty() && other.isNotEmpty() && mine.intersect(other).isEmpty()) {
            return "imza farklı (başka bir bilgisayarda derlenmiş)"
        }
        return null
    }

    private fun signers(pi: PackageInfo?): Set<String> {
        val si = pi?.signingInfo ?: return emptySet()
        val list = if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        return list.orEmpty().map { s ->
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    /**
     * Android 12 ve sonrasında uygulama kendi güncellemesini kullanıcıya
     * sormadan kurabiliyor (UPDATE_PACKAGES_WITHOUT_USER_ACTION). Android 10'da
     * bu yok; sistem onay ekranı açılıyor, [InstallReceiver] onu bildirime bağlıyor.
     */
    private fun install(c: Context, f: File) {
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(c.packageName)
        params.setSize(f.length())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("base.apk", 0, f.length()).use { out ->
                f.inputStream().use { it.copyTo(out, 64 * 1024) }
                s.fsync(out)
            }
            val cb = PendingIntent.getBroadcast(
                c, id,
                Intent(c, InstallReceiver::class.java).setAction(InstallReceiver.ACTION),
                // Sistem sonucu niyetin içine yazıyor; değiştirilebilir olmalı.
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            Diag.log("apk", "kurulum oturumu $id gönderildi")
            s.commit(cb.intentSender)
        }
        f.delete()
    }

    private fun abort(c: Context, why: String) {
        runCatching { inOut?.close() }
        inOut = null
        incoming(c).delete()
        report(c, "failed", "Alınamadı: $why")
        Notif.apk(c, "Güncelleme alınamadı", why)
    }

    /** Durumu hem burada gösterir hem gönderene yollar (ağ işi, ayrı thread). */
    fun report(c: Context, stage: String, detail: String) {
        Diag.log("apk", "$stage: $detail")
        setStatus(c, detail)
        val r = reply ?: return
        thread { runCatching { r(msg("apk_state", "stage" to stage, "detail" to detail)) } }
    }

    // ----------------------------------------------------- kurulum sonucu

    fun needsUser(c: Context, confirm: Intent) {
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        report(c, "confirm", "Onay bekliyor: o telefonda bildirime dokunun")
        Notif.clearApk(c)
        // Ekran açıksa onay doğrudan gelsin; arka plandan etkinlik başlatmak
        // yasak olduğundan aksi halde bildirim.
        val started = MainActivity.visible && runCatching { c.startActivity(confirm) }.isSuccess
        if (!started) Notif.confirmInstall(c, confirm)
    }

    fun installed(c: Context) {
        report(c, "done", "Kuruldu")
        Notif.apk(c, "Güncelleme", "Kuruldu")
    }

    fun failed(c: Context, why: String) {
        report(c, "failed", "Kurulamadı: $why")
        Notif.apk(c, "Güncelleme kurulamadı", why)
    }
}

/**
 * PackageInstaller oturumunun sonucu. Kendi güncellememiz başarıyla
 * kurulduğunda süreç öldürüldüğü için başarı çoğu zaman buraya hiç gelmiyor;
 * gönderen taraf bunu yeni sürümle yeniden bağlanmamızdan anlıyor.
 */
class InstallReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "com.mtlive.mnotify.INSTALL_RESULT"
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != ACTION) return
        val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (st) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(i, Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm != null) ApkShare.needsUser(c, confirm)
                else ApkShare.failed(c, "onay ekranı açılamadı")
            }

            PackageInstaller.STATUS_SUCCESS -> ApkShare.installed(c)
            PackageInstaller.STATUS_FAILURE_ABORTED -> ApkShare.failed(c, "kullanıcı vazgeçti")
            else -> ApkShare.failed(
                c, i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)?.take(160) ?: "kod $st"
            )
        }
    }
}
