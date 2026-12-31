package com.mtlive.mnotify

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import io.github.muntashirakon.adb.AdbAuthenticationFailedException
import io.github.muntashirakon.adb.android.AdbMdns
import org.bouncycastle.asn1.ASN1EncodableVector
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Shizuku'suz shell yetkisi: uygulama telefonun kendi adbd'sine bir adb
 * istemcisi gibi bağlanıyor (Tether ve EZcall'daki yol, libadb-android ile).
 * Bağlantı shell kullanıcısı (uid 2000) olarak komut çalıştırıyor; normal
 * uygulamanın alamadığı izinleri kendine verebiliyor.
 *
 * İki yol:
 *  - Android 11+: kablosuz hata ayıklama. Bir kez eşleşme koduyla eşleşilir;
 *    sonra WiFi açık ve kablosuz hata ayıklama açıkken bağlanılır.
 *  - Android 10 ve öncesi (LG): kablosuz hata ayıklama yok. Bilgisayardan
 *    `adb tcpip 5555` çalıştırılınca adbd 5555'i dinliyor, uygulama
 *    127.0.0.1:5555'e bağlanıyor; ilk seferde telefonda "USB hata ayıklamaya
 *    izin ver" sorusu çıkar. Telefon yeniden başlayınca tcpip modu kapanır.
 *
 * Verilen izinler (app-op, rol, bildirim erişimi) kalıcı; yani çoğu kurulum
 * bir kez yeter. Shell'e ağdan komut gelmez: yalnızca bu dosyadaki sabit
 * komutlar çalışıyor, istemci yalnızca "kurulumu çalıştır" diyebiliyor.
 */
class Adb private constructor(private val ctx: Context) : AbsAdbConnectionManager() {
    private val keyFile = File(ctx.filesDir, "adb_key.pk8")
    private val certFile = File(ctx.filesDir, "adb_cert.der")
    private val key: PrivateKey
    private val cert: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(10, TimeUnit.SECONDS)
        if (!keyFile.exists() || !certFile.exists()) generate()
        key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
        cert = CertificateFactory.getInstance("X.509").generateCertificate(certFile.inputStream())
    }

    /**
     * adbd istemciyi bu anahtar ve öz imzalı sertifikayla hatırlıyor.
     * Sertifika X.509 yapısı elle (ASN.1) kuruluyor, imza Android'in kendi
     * RSA'sıyla; Android'de sertifika üreten açık bir API yok.
     */
    private fun generate() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val name = X500Name("CN=MNotify")
        val now = System.currentTimeMillis()
        val alg = AlgorithmIdentifier(PKCSObjectIdentifiers.sha256WithRSAEncryption, DERNull.INSTANCE)
        val tbs = V3TBSCertificateGenerator().apply {
            setSerialNumber(ASN1Integer(BigInteger.valueOf(now)))
            setSignature(alg)
            setIssuer(name)
            setSubject(name)
            setStartDate(Time(Date(now - 86_400_000L)))
            setEndDate(Time(Date(now + 20L * 365 * 86_400_000L)))
            setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(kp.public.encoded))
        }.generateTBSCertificate()
        val sig = Signature.getInstance("SHA256withRSA").run {
            initSign(kp.private)
            update(tbs.encoded)
            sign()
        }
        val der = DERSequence(ASN1EncodableVector().apply {
            add(tbs)
            add(alg)
            add(DERBitString(sig))
        }).encoded
        // Ayrıştırılabildiğini görmeden diske yazma.
        CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
        keyFile.writeBytes(kp.private.encoded)
        certFile.writeBytes(der)
    }

    override fun getPrivateKey(): PrivateKey = key
    override fun getCertificate(): Certificate = cert
    override fun getDeviceName(): String = "mnotify"

    private fun discover(type: String, timeoutSec: Long): Pair<String, Int>? {
        var found: Pair<String, Int>? = null
        val latch = CountDownLatch(1)
        val mdns = AdbMdns(ctx, type) { addr: InetAddress?, port: Int ->
            if (addr != null && port > 0) {
                found = (addr.hostAddress ?: "127.0.0.1") to port
                latch.countDown()
            }
        }
        mdns.start()
        latch.await(timeoutSec, TimeUnit.SECONDS)
        mdns.stop()
        return found
    }

    /** Son bağlanamamanın nedeni; kullanıcıya gösterilir. */
    var lastFail = ""
        private set

    /**
     * Bağlı değilse bağlanır. [allowPrompt] yalnızca kullanıcı bu telefonun
     * başındayken (Ayarlar'daki düğme) doğru: anahtar tanınmıyorsa telefonda
     * onay sorusu açar. İkinci telefondan tetiklenen kurulum soru açmaz.
     */
    @Synchronized
    fun ensure(allowPrompt: Boolean = false): Boolean {
        if (isConnected) return true
        lastFail = ""
        connecting = true
        val ok = try {
            if (tls) {
                runCatching { autoConnect(ctx, 10_000) }.getOrDefault(false) ||
                        connectRsa("127.0.0.1", LEGACY_PORT, allowPrompt)
            } else connectRsa("127.0.0.1", LEGACY_PORT, allowPrompt)
        } finally {
            connecting = false
        }
        mode = if (!ok) "" else if (tls && Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", 0) == 1)
            "kablosuz hata ayıklama" else "TCP $LEGACY_PORT"
        return ok
    }

    /**
     * Bağlanma ya da eşleşme sürüyor. Kütüphane bağlanırken bir kilidi
     * tutuyor ve isConnected da o kilidi bekliyor: sunucunun nabzı ("adb"
     * bayrağı için) bağlanma bitene kadar takılıyor, Bluetooth oturumu
     * düşüyordu (LG, 25 Ara 2026). Bu sürerken [connected] beklemeden "hayır" der.
     */
    @Volatile
    private var connecting = false

    /**
     * Eski usul, RSA anahtarlı bağlantı (`adb tcpip` ile açılan port).
     *
     * Anahtar telefonda kayıtlıysa soru çıkmadan bağlanır. Kayıtlı değilse
     * anahtar gönderilir ve telefonda "USB hata ayıklamaya izin ver" sorusu
     * açılır. LG'nin Android 10 adbd'si soru onaylanınca "yetkilendirildi"
     * diyor ama soruyu açan bağlantıya bağlantı kabulünü (CNXN) hiç yollamıyor
     * (25 Ara 2026, iki kez görüldü; bağlantı 60 sn asılı kaldı). Bu yüzden o
     * bağlantı beklenmiyor: onaydan sonra anahtar kayıtlı olacağı için soru
     * açmayan yeni bağlantılarla yoklanıyor. Soruda "Her zaman izin ver"
     * işaretlenmezse anahtar kaydolmaz ve bu yol tutmaz.
     */
    private fun connectRsa(host: String, port: Int, allowPrompt: Boolean): Boolean {
        fun quiet(sec: Long): Result<Boolean> {
            setThrowOnUnauthorised(true)
            setTimeout(sec, TimeUnit.SECONDS)
            val r = runCatching { connect(host, port) }
            if (r.getOrNull() != true) runCatching { disconnect() }
            return r
        }

        val first = quiet(10)
        if (first.getOrNull() == true) return true
        if (first.exceptionOrNull() !is AdbAuthenticationFailedException) {
            lastFail = "port"
            return false
        }
        if (!allowPrompt) {
            lastFail = "anahtar"
            return false
        }

        // Anahtarı gönder; telefonda soru açılır. Bağlantı açık kalıyor:
        // düzgün çalışan adbd'lerde onay bu bağlantıya da gelebilir.
        Diag.log("adb", "anahtar tanınmıyor, telefonda onay sorusu açıldı")
        setStatus("Onay bekleniyor: telefondaki soruda \"Her zaman izin ver\"i işaretleyip onayla")
        setThrowOnUnauthorised(false)
        setTimeout(3, TimeUnit.SECONDS)
        if (runCatching { connect(host, port) }.getOrNull() == true) return true
        val asking = adbConnection
        try {
            val until = System.currentTimeMillis() + PROMPT_WAIT_MS
            while (System.currentTimeMillis() < until) {
                Thread.sleep(2_500)
                if (quiet(8).getOrNull() == true) {
                    Diag.log("adb", "onaylandı")
                    return true
                }
            }
            Diag.log("adb", "onay gelmedi")
            lastFail = "onay"
            return false
        } finally {
            if (asking != null && asking !== adbConnection) {
                thread(name = "adb-close", isDaemon = true) { runCatching { asking.close() } }
            }
        }
    }

    /** Komutun çıktısı (stdout + stderr). PTY'siz; uzun süren komut beklenmez. */
    @Synchronized
    fun run(cmd: String): String {
        check(ensure()) { "adb bağlı değil" }
        openStream("shell,raw:$cmd").use { s ->
            val input = s.openInputStream()
            val out = StringBuilder()
            val buf = ByteArray(4096)
            while (out.length < 64_000) {
                val n = try {
                    input.read(buf)
                } catch (e: Exception) {
                    -1
                }
                if (n < 0) break
                out.append(String(buf, 0, n))
            }
            return out.toString()
        }
    }

    /**
     * Süren iki yönlü akış (çağrı sesi yardımcısı). Aynı bağlantıda ayrı bir
     * kanal; açık kalması [run] komutlarını engellemiyor.
     */
    @Synchronized
    fun open(cmd: String): AdbStream {
        check(ensure()) { "adb bağlı değil" }
        return openStream("shell,raw:$cmd")
    }

    @Synchronized
    fun pairCode(input: String): String {
        val (code, port) = AdbRules.parsePairing(input) ?: return "Kod 6 haneli olmalı (gerekirse 123456:37811)"
        val (host, p) = if (port != null) "127.0.0.1" to port
        else discover(AdbMdns.SERVICE_TYPE_TLS_PAIRING, 15) ?: return "Eşleşme servisi bulunamadı; " +
                "Ayarlar'da \"Eşleşme koduyla cihaz eşle\" penceresi açık kalmalı (ya da kodun yanına :port yaz)"
        connecting = true
        return try {
            if (pair(host, p, code)) "Eşleşti" else "Kod kabul edilmedi (yanlış ya da süresi doldu)"
        } catch (e: Exception) {
            "Eşleşilemedi: ${e.javaClass.simpleName}" + (e.message?.let { " - ${it.take(80)}" } ?: "")
        } finally {
            connecting = false
        }
    }

    companion object {
        const val LEGACY_PORT = 5555
        private const val LISTENER = ".NotifListener"
        private const val PROMPT_WAIT_MS = 60_000L

        /** Android 11+ kablosuz hata ayıklama (TLS); öncesi yalnızca TCP. */
        val tls: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

        @Volatile
        private var instance: Adb? = null

        /** Ayarlar ekranındaki durum satırı ve son çıktı. */
        @Volatile
        var status = "Bağlı değil"
            private set

        @Volatile
        var mode = ""
            private set

        @Volatile
        var output = ""
            private set

        @Volatile
        var busy = false
            private set

        fun get(c: Context): Adb = instance ?: synchronized(this) {
            instance ?: Adb(c.applicationContext).also { instance = it }
        }

        /** Nabızdan da okunuyor; bağlanma sürerken beklemez (bkz. [Adb.connecting]). */
        val connected: Boolean get() = instance?.let { !it.connecting && it.isConnected } == true

        /**
         * Bağlantıyı bırak; sıradaki [get] baştan kurar. Yeniden başlamış bir
         * adbd'ye asılı kalmış bağlantı kendiliğinden düzelmiyor (Tether'deki gibi).
         */
        private fun reset() {
            val old = synchronized(this) { instance.also { instance = null } } ?: return
            thread(name = "adb-close", isDaemon = true) { runCatching { old.close() } }
        }

        private fun setStatus(s: String) {
            status = s
            Stores.changed()
        }

        /** Arka planda bir iş: aynı anda tek. Biter bitmez [output] dolar. */
        fun job(c: Context, what: String, work: (Adb) -> String) {
            if (busy) return
            busy = true
            setStatus("$what…")
            thread(name = "adb") {
                val text = try {
                    work(get(c))
                } catch (e: Throwable) {
                    Diag.err("adb", what, e)
                    "Olmadı: ${e.javaClass.simpleName}" + (e.message?.let { " - ${it.take(120)}" } ?: "")
                }
                if (!connected) reset()
                output = Scrub.text(text, Prefs.key(c))
                busy = false
                setStatus(if (connected) "Bağlı ($mode)" else "Bağlı değil")
            }
        }

        /** Bağlan ve rolün kurulumunu çalıştır. */
        fun connectAndSetup(c: Context) = job(c, "Bağlanılıyor") { adb ->
            if (!adb.ensure(allowPrompt = true)) {
                when {
                    adb.lastFail == "onay" -> "Onay gelmedi. Tekrar dene; telefonda çıkan \"USB hata ayıklamaya izin ver\" " +
                            "sorusunda \"Her zaman izin ver\" işaretli olmalı (işaretsiz onay bu yolda işe yaramıyor)."
                    tls -> "Bağlanılamadı. Kablosuz hata ayıklama açık ve WiFi bağlı mı? İlk kez ise önce eşleş."
                    else -> "Bağlanılamadı: port $LEGACY_PORT kapalı. Telefon bilgisayara takılıyken bir kez " +
                            "`adb tcpip $LEGACY_PORT` çalıştır (telefon yeniden başlayınca kapanır), sonra tekrar dene."
                }
            } else {
                Diag.log("adb", "bağlandı ($mode)")
                setup(c, adb)
            }
        }

        /** Eşleşme kodu bildirimden geldi. */
        fun pairAndSetup(c: Context, input: String) = job(c, "Eşleşiliyor") { adb ->
            val r = adb.pairCode(input)
            pairNotice(c, r)
            if (r != "Eşleşti") r
            else if (!adb.ensure()) "Eşleşti ama bağlanılamadı; birkaç saniye sonra Bağlan'a bas."
            else {
                Diag.log("adb", "eşleşti ve bağlandı")
                "Eşleşti.\n" + setup(c, adb)
            }
        }

        fun probe(c: Context) = job(c, "Yetki sınanıyor") { adb ->
            if (!adb.ensure()) "Bağlı değil"
            else {
                val apk = c.applicationInfo.sourceDir
                adb.run("CLASSPATH=$apk app_process /system/bin ${ShellMain::class.java.name} probe 2>&1").trim()
                    .ifBlank { "(çıktı yok)" }
            }
        }

        /** Sunucuya istemciden gelen "shell_setup"; sonucu metin olarak döner. Ağ işi. */
        fun remoteSetup(c: Context): String = try {
            val adb = get(c)
            if (!adb.ensure()) {
                val why = adb.lastFail
                reset()
                "SIM'li telefonda shell bağlantısı yok" + when {
                    why == "anahtar" -> ": bu uygulamanın anahtarı orada onaylanmamış. SIM'li telefonda Ayarlar → " +
                            "Shell yetkisi → Bağlan ve kur ile bir kez onayla."
                    !tls -> " (bilgisayardan `adb tcpip $LEGACY_PORT` gerekiyor)"
                    else -> ""
                }
            } else setup(c, adb).also { Stores.changed() }
        } catch (e: Throwable) {
            reset()
            "Olmadı: ${e.javaClass.simpleName}"
        }

        /**
         * Role göre sabit izin listesi. Her adımın sonucu Android'e sorularak
         * doğrulanıyor; komut çıktısı yalnızca hata varsa gösteriliyor.
         */
        private fun setup(c: Context, adb: Adb): String {
            val pkg = c.packageName
            val lines = ArrayList<String>()
            fun step(name: String, cmd: String, ok: () -> Boolean) {
                val out = runCatching { adb.run("$cmd 2>&1").trim() }.getOrElse { "çalışmadı: ${it.javaClass.simpleName}" }
                // Bazı ayarlar komut döndükten biraz sonra yansıyor (bildirim erişimi emülatörde ~1 sn).
                var good = false
                for (i in 0 until 8) {
                    good = runCatching(ok).getOrDefault(false)
                    if (good) break
                    Thread.sleep(400)
                }
                lines += (if (good) "✓ " else "✗ ") + name + if (!good && out.isNotBlank()) " ($out)".take(160) else ""
            }
            fun granted(p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
            val wifiPerms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            else listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

            if (Prefs.role(c) == "server") {
                step("SMS yazma (Okundu, silme)", "appops set $pkg WRITE_SMS allow") { Sms.canWrite(c) }
                step("Bildirim erişimi", "cmd notification allow_listener $pkg/$pkg$LISTENER") { AppNotifs.access(c) }
                step("Arama tarama rolü (engelleme)", "cmd role add-role-holder android.app.role.CALL_SCREENING $pkg") {
                    Blocked.hasRole(c)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    step("Tam zamanlı alarm (zamanlanmış SMS)", "appops set $pkg SCHEDULE_EXACT_ALARM allow") {
                        c.getSystemService(android.app.AlarmManager::class.java).canScheduleExactAlarms()
                    }
                }
            }
            wifiPerms.forEach { p ->
                step("Hızlı aktarım izni (${p.substringAfterLast('.')})", "pm grant $pkg $p") { granted(p) }
            }
            step("Pil kısıtlamasından muaf", "dumpsys deviceidle whitelist +$pkg") {
                c.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(pkg)
            }
            Diag.log("adb", "kurulum: " + lines.count { it.startsWith("✓") } + "/" + lines.size)
            // İstemciler yeni durumu nabzı beklemeden görsün.
            if (Prefs.role(c) == "server") {
                Bus.volatilePush(AppNotifs.json(c))
                Bus.volatilePush(Blocked.json(c))
            }
            return lines.joinToString("\n")
        }

        // ---------------------------------------------- eşleşme bildirimi (Android 11+)

        /**
         * Kod Ayarlar'daki pencerede görünüyor; uygulamaya geçince pencere
         * kapanıp kod geçersizleşiyor. O yüzden kod bildirimin içine yazılıyor:
         * pencere açık kalıyor.
         */
        fun startPairing(c: Context) {
            pairNotice(c, null)
            val dev = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { c.startActivity(dev) }
            setStatus("Kablosuz hata ayıklama → Eşleşme koduyla cihaz eşle; kodu bildirime yaz")
        }

        private fun pairNotice(c: Context, result: String?) {
            val nm = c.getSystemService(android.app.NotificationManager::class.java)
            if (result == "Eşleşti") {
                nm.notify(
                    Notif.ID_ADB, NotificationCompat.Builder(c, Notif.PHONE_CH)
                        .setSmallIcon(R.drawable.ic_stat_bridge)
                        .setContentTitle("Shell yetkisi")
                        .setContentText("Eşleşti; kurulum çalışıyor")
                        .setAutoCancel(true)
                        .build()
                )
                return
            }
            val input = RemoteInput.Builder(AdbPairReceiver.KEY).setLabel("6 haneli kod").build()
            val pi = PendingIntent.getBroadcast(
                c, Notif.ID_ADB, Intent(c, AdbPairReceiver::class.java).setAction(AdbPairReceiver.ACTION),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            nm.notify(
                Notif.ID_ADB, NotificationCompat.Builder(c, Notif.PHONE_CH)
                    .setSmallIcon(R.drawable.ic_stat_bridge)
                    .setContentTitle("Kablosuz hata ayıklama eşleşmesi")
                    .setContentText(result ?: "\"Eşleşme koduyla cihaz eşle\"deki kodu buraya yaz")
                    .setOnlyAlertOnce(true)
                    .addAction(
                        NotificationCompat.Action.Builder(R.drawable.ic_stat_bridge, "Kodu yaz", pi)
                            .addRemoteInput(input).build()
                    )
                    .build()
            )
        }
    }
}

/** Eşleşme bildiriminin kod alanı. */
class AdbPairReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "com.mtlive.mnotify.ADB_PAIR"
        const val KEY = "code"
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != ACTION) return
        val text = RemoteInput.getResultsFromIntent(i)?.getCharSequence(KEY)?.toString().orEmpty()
        Adb.pairAndSetup(c, text)
    }
}

/** Saf Kotlin ayrıştırma; JVM testinde çalışsın diye ayrı. */
object AdbRules {
    /** "123456", "123456:37811", "123456 37811" -> (kod, port?); geçersizse null. */
    fun parsePairing(input: String): Pair<String, Int?>? {
        val parts = input.trim().split(':', ' ', '\n').filter { it.isNotBlank() }
        val code = parts.firstOrNull()?.filter(Char::isDigit) ?: return null
        if (code.length != 6) return null
        val port = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1024..65535 }
        if (parts.size > 1 && port == null) return null
        return code to port
    }
}
