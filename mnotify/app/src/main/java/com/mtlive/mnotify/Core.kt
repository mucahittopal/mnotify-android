package com.mtlive.mnotify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

const val DEFAULT_PORT = 8765

/**
      * Protokol sürümü. İki taraf eşit değilse el sıkışma reddedilir.
      *
      * 2: kuyruk oynatmasında gönderilen olaylar "replay" ile işaretleniyor.
      */
const val PROTO = 2

/**
 * RFCOMM servis kaydının UUID'si. Sabit ve bu uygulamaya özel; istemci eşleşmiş
 * cihazlarda bu UUID'yi arayarak sunucuyu buluyor.
 */
val MNOTIFY_UUID: UUID = UUID.fromString("f47b8d20-7c3a-4e6f-9b21-5a0c1d3e8f42")

fun msg(t: String, vararg kv: Pair<String, Any?>): JSONObject {
    val o = JSONObject().put("t", t).put("ts", System.currentTimeMillis())
    kv.forEach { o.put(it.first, it.second) }
    return o
}

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("mnotify", Context.MODE_PRIVATE)

    fun role(c: Context): String = p(c).getString("role", "") ?: ""
    fun setRole(c: Context, r: String) = p(c).edit().putString("role", r).apply()

    fun host(c: Context): String = p(c).getString("host", "") ?: ""
    fun setHost(c: Context, h: String) = p(c).edit().putString("host", h).apply()

    fun port(c: Context): Int = p(c).getInt("port", DEFAULT_PORT)
    fun setPort(c: Context, v: Int) = p(c).edit().putInt("port", v).apply()

    fun key(c: Context): String = p(c).getString("key", "") ?: ""

    /**
     * Anahtar diske hemen yazılıyor (apply değil commit). apply asenkron
     * yazıyor; süreç arada ölürse anahtar kaybolur ve sunucu bir sonraki
     * açılışta yenisini üretir - eşleşme sessizce bozulur.
     */
    fun setKey(c: Context, k: String) {
        p(c).edit().putString("key", Auth.normalize(k)).commit()
    }

    /**
     * Sunucu tarafı: anahtar yoksa üret.
     *
     * Yalnızca ServerService.onCreate çağırır. Arayüz anahtarı üretmez, sadece
     * okur; iki ayrı yerin üretebilmesi anahtarın beklenmedik anda değişmesine
     * açık kapı bırakıyordu.
     */
    @Synchronized
    fun orCreateKey(c: Context): String {
        val k = key(c)
        if (k.isNotBlank()) return k
        val fresh = Auth.newKey()
        setKey(c, fresh)
        return fresh
    }

    /** İstemci tarafı: sunucudan alınan son olayın sıra numarası. */
    fun seq(c: Context): Long = p(c).getLong("seq", 0)
    fun setSeq(c: Context, v: Long) = p(c).edit().putLong("seq", v).apply()

    fun historyDays(c: Context): Int = p(c).getInt("days", 3)
    fun setHistoryDays(c: Context, v: Int) = p(c).edit().putInt("days", v).apply()

    /** Bluetooth RFCOMM taşıyıcısı kullanılsın mı. */
    fun bluetooth(c: Context): Boolean = p(c).getBoolean("bt", true)
    fun setBluetooth(c: Context, v: Boolean) = p(c).edit().putBoolean("bt", v).apply()

    /**
     * Bluetooth önce denensin mi. Radyo olarak en az tüketen yol o, ama menzil
     * kısa ve bant genişliği düşük; kapatılırsa WiFi öne geçer.
     */
    fun btFirst(c: Context): Boolean = p(c).getBoolean("btfirst", true)
    fun setBtFirst(c: Context, v: Boolean) = p(c).edit().putBoolean("btfirst", v).apply()

    /**
     * mDNS ile bulunan sunucu adresi. Elle girilen [host] önceliklidir; bu
     * yalnızca sunucunun IP'si değiştiğinde kendini onaran yedek.
     */
    fun found(c: Context): String = p(c).getString("found", "") ?: ""
    fun setFound(c: Context, v: String) = p(c).edit().putString("found", v).apply()

    /**
     * En son başarıyla bağlanılan Bluetooth cihazının adresi. Eşleşmiş cihaz
     * listesi uzunsa her seferinde hepsini denemek dakikalar sürüyor.
     */
    fun btDevice(c: Context): String = p(c).getString("btdev", "") ?: ""
    fun setBtDevice(c: Context, v: String) = p(c).edit().putString("btdev", v).apply()

    /**
     * Deneysel Bluetooth LE taşıyıcısı. Varsayılan kapalı: pil kazancı
     * ölçülmedi, iki telefonda da açılması gerekiyor. Bkz. Ble.kt.
     */
    fun ble(c: Context): Boolean = p(c).getBoolean("ble", false)
    fun setBle(c: Context, v: Boolean) = p(c).edit().putBoolean("ble", v).apply()

    /**
     * Sunucu tarafı: istemcilere bildirilen son çağrı kaydı satırı. -1 henüz
     * hiç bakılmadı demek; ilk bakışta mevcut kayıtlar geçmiş sayılıp atlanır.
     */
    /**
     * Sunucu tarafı: Bluetooth internet paylaşımı kapandıkça geri açılsın mı.
     * Varsayılan kapalı; açıkken paylaşımı kapatmak isteyen önce bunu kapatmalı.
     * Bkz. Tether.kt.
     */
    fun keepTether(c: Context): Boolean = p(c).getBoolean("tether", false)
    fun setKeepTether(c: Context, v: Boolean) = p(c).edit().putBoolean("tether", v).apply()

    fun callLogId(c: Context): Long = p(c).getLong("calllog", -1L)
    fun setCallLogId(c: Context, v: Long) = p(c).edit().putLong("calllog", v).apply()
}

/**
 * Paylaşılan anahtarla challenge-response doğrulama. Anahtarın kendisi ağdan
 * hiç geçmez: sunucu rastgele bir nonce yollar, istemci HMAC-SHA256 ile imzalar.
 *
 * Bu şifreleme değil, trafik hala düz JSON. Amacı aynı ağdaki yabancı bir
 * cihazın bağlanıp SMS göndermesini engellemek.
 */
object Auth {
    private val rnd = SecureRandom()

    /** Kullanıcı elle yazacağı için karıştırılmayan alfabe: I, O, 0, 1 yok. */
    private const val ALPHA = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    fun newKey(): String = (1..8).map { ALPHA[rnd.nextInt(ALPHA.length)] }.joinToString("")

    /** Boşluk ve harf büyüklüğü farkını yut. İki tarafta da aynı şekilde uygulanır. */
    fun normalize(k: String): String = k.trim().replace(" ", "").uppercase()

    // java.util.Base64 API 26'dan beri var (minSdk 29). android.util.Base64
    // yerine bunu kullanmak Auth'u saf JVM kodu yapıyor, yani test edilebilir.
    private val b64: Base64.Encoder = Base64.getEncoder()

    fun nonce(): String = b64.encodeToString(ByteArray(18).also { rnd.nextBytes(it) })

    fun mac(key: String, nonce: String): String {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(normalize(key).toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return b64.encodeToString(m.doFinal(nonce.toByteArray(Charsets.UTF_8)))
    }

    /** Zamanlama sızıntısı olmasın diye erken çıkmayan karşılaştırma. */
    fun equal(a: String, b: String): Boolean {
        val x = a.toByteArray(Charsets.UTF_8)
        val y = b.toByteArray(Charsets.UTF_8)
        if (x.size != y.size) return false
        var r = 0
        for (i in x.indices) r = r or (x[i].toInt() xor y[i].toInt())
        return r == 0
    }
}

/**
 * Sunucudan çıkan olayların kalıcı günlüğü. İstemci bağlı değilken gelen SMS ve
 * çağrılar buraya yazılır, istemci bağlanınca kaldığı yerden devam eder.
 *
 * Her satır bir JSON nesnesi, içinde artan "seq" alanı bulunur.
 */
object Journal {
    private const val KEEP = 500
    private const val TRIM_AT = 900

    private var file: File? = null
    private var seq = 0L
    private var count = 0

    @Synchronized
    fun ensure(c: Context) {
        if (file != null) return
        val f = File(c.applicationContext.filesDir, "journal.jsonl")
        file = f
        try {
            val lines = if (f.exists()) f.readLines().filter { it.isNotBlank() } else emptyList()
            count = lines.size
            seq = lines.lastOrNull()?.let { JSONObject(it).optLong("seq", 0) } ?: 0L
        } catch (e: Exception) {
            count = 0
            seq = 0L
        }
    }

    /** Olaya sıra numarası basar ve diske yazar. Numara geri döner. */
    @Synchronized
    fun append(o: JSONObject): Long {
        val f = file ?: return 0L
        seq++
        o.put("seq", seq)
        try {
            f.appendText(o.toString() + "\n")
            // Satır sayısı bellekte tutuluyor; her olayda dosyayı baştan okumak
            // gelen her SMS için gereksiz bir tam dosya taraması demekti.
            count++
            if (count > TRIM_AT) trim(f)
        } catch (e: Exception) {
        }
        return seq
    }

    /** Son yazılan olayın sıra numarası. İstemci geride mi, ilerde mi anlar. */
    @Synchronized
    fun current(): Long = seq

    /** since'ten sonraki olaylar, eskiden yeniye sıralanmış. */
    @Synchronized
    fun since(n: Long): List<JSONObject> = try {
        file?.readLines().orEmpty()
            .filter { it.isNotBlank() }
            .mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .filter { it.optLong("seq") > n }
    } catch (e: Exception) {
        emptyList()
    }

    @Synchronized
    fun clear() {
        try {
            file?.writeText("")
        } catch (e: Exception) {
        }
        seq = 0
        count = 0
    }

    private fun trim(f: File) {
        try {
            val keep = f.readLines().filter { it.isNotBlank() }.takeLast(KEEP)
            f.writeText(keep.joinToString("\n", postfix = "\n"))
            count = keep.size
        } catch (e: Exception) {
        }
    }
}

object Bus {
    class Peer(private val out: PrintWriter, val kind: String) {
        @Volatile
        var authed = false

        /** El sıkışmada istemcinin bildirdiği cihaz adı. Sunucu ekranında görünür. */
        @Volatile
        var name = ""

        /** İstemcinin kurulu APK'sının SHA-256'sı; eski sürümler bildirmiyor. */
        @Volatile
        var app = ""

        /**
         * PrintWriter IOException fırlatmaz, hatayı kendi içinde bayrakla tutar.
         * Başarı bu yüzden checkError() ile sorulur; aksi halde kopmuş istemci
         * listede kalır ve her olayda boşa yazılır.
         */
        fun write(s: String): Boolean = synchronized(out) {
            out.println(s)
            out.flush()
            !out.checkError()
        }
    }

    private val peers = Collections.synchronizedList(mutableListOf<Peer>())

    fun add(p: Peer) {
        peers.add(p)
    }

    fun remove(p: Peer) {
        peers.remove(p)
    }

    fun authedCount(): Int = synchronized(peers) { peers.count { it.authed } }

    /** Bağlı istemcilerin cihaz adları. Aynı anda birden fazla istemci olabilir. */
    fun names(): List<String> = synchronized(peers) {
        peers.filter { it.authed }.map { it.name.ifBlank { "istemci" } }
    }

    fun authed(): List<Peer> = synchronized(peers) { peers.filter { it.authed } }

    /** Sorun raporu için: ad, taşıyıcı ve sürüm. */
    fun describe(): String = authed().joinToString(", ") {
        "${it.name} [${it.app.take(8).ifBlank { "sürüm ?" }}]"
    }

    /** Belirli bir taşıyıcı üzerinden bağlı istemci sayısı ("wifi" / "bt"). */
    fun countOf(kind: String): Int = synchronized(peers) {
        peers.count { it.authed && it.kind == kind }
    }

    /**
     * Yayın tek bir arka plan thread'inden, sırayla yapılıyor.
     *
     * Olayların çoğu yayın alıcılarından (SMS, çağrı) yani ana thread'den
     * geliyor. Ana thread'de TCP soketine yazmak NetworkOnMainThreadException
     * atıyordu; [fanout] bunu yazma hatası sayıp istemciyi listeden
     * çıkarıyordu. WiFi'daki istemci soket açık kaldığı için bunu fark
     * etmiyor, nabız da gelmeyince 45 saniye sonra yeniden bağlanıp olayı
     * kuyruktan alıyordu: her SMS ve çağrı bildirimi WiFi'da ~45 sn gecikiyordu.
     * Bluetooth soketi bu denetime takılmadığı için orada görünmüyordu.
     */
    private val sender = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mn-fanout").apply { isDaemon = true }
    }

    /**
     * Olayı günlüğe yazar, sonra doğrulanmış istemcilere yollar.
     * Bağlı istemci yoksa olay kaybolmaz, günlükte bekler.
     */
    fun push(c: Context, o: JSONObject) {
        Journal.ensure(c)
        Journal.append(o)
        val s = o.toString()
        sender.execute { fanout(s) }
    }

    /** Günlüğe girmeyen anlık trafik: ping, backlog gibi. */
    fun volatilePush(o: JSONObject) {
        val s = o.toString()
        sender.execute { fanout(s) }
    }

    private fun fanout(s: String) {
        synchronized(peers) {
            val it = peers.iterator()
            while (it.hasNext()) {
                val p = it.next()
                if (!p.authed) continue
                val ok = try {
                    p.write(s)
                } catch (e: Exception) {
                    Diag.err("sunucu", "yazılamadı", e, withMessage = false)
                    false
                }
                if (!ok) {
                    Diag.log("sunucu", "istemci yayından çıkarıldı: ${p.name}")
                    it.remove()
                }
            }
        }
    }
}

object Sms {
    @Suppress("DEPRECATION")
    fun manager(c: Context): SmsManager =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            c.getSystemService(SmsManager::class.java)
        else SmsManager.getDefault()

    /**
     * Uygulama varsayılan SMS uygulaması mı. Öyleyse SMS veritabanına yazma
     * hakkı ve sorumluluğu bizde: sistem gelen mesajı artık kendisi
     * kaydetmiyor, gönderileni de kaydetmiyor.
     */
    fun isDefault(c: Context): Boolean =
        Telephony.Sms.getDefaultSmsPackage(c) == c.packageName

    /**
     * Gelen mesajı gelen kutusuna, okunmamış olarak yazar. [sub] mesajın
     * geldiği aboneliktir; çift SIM'de telefonun kendi SMS uygulaması hattı
     * buradan gösteriyor.
     */
    fun storeIn(c: Context, from: String, body: String, ts: Long, sub: Int = -1) = runCatching {
        c.contentResolver.insert(
            Telephony.Sms.Inbox.CONTENT_URI,
            ContentValues().apply {
                put(Telephony.Sms.ADDRESS, from)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, System.currentTimeMillis())
                put(Telephony.Sms.DATE_SENT, ts)
                put(Telephony.Sms.READ, 0)
                put(Telephony.Sms.SEEN, 0)
                if (sub >= 0) put(Telephony.Sms.SUBSCRIPTION_ID, sub)
            }
        )
    }

    /** Gönderilen mesajı gönderilenler kutusuna yazar. */
    fun storeOut(c: Context, to: String, body: String, sub: Int = -1) = runCatching {
        c.contentResolver.insert(
            Telephony.Sms.Sent.CONTENT_URI,
            ContentValues().apply {
                put(Telephony.Sms.ADDRESS, to)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, System.currentTimeMillis())
                put(Telephony.Sms.READ, 1)
                put(Telephony.Sms.SEEN, 1)
                if (sub >= 0) put(Telephony.Sms.SUBSCRIPTION_ID, sub)
            }
        )
    }

    /**
     * Bir numaranın okunmamış mesajlarını okundu yapar. Yalnızca varsayılan
     * SMS uygulaması yazabildiği için öyle değilken sessizce hiçbir şey
     * yapmaz. Numara biçimi değişebildiğinden son 9 hane üzerinden eşlenir.
     */
    fun markRead(c: Context, addr: String) {
        if (!isDefault(c)) return
        val k = Chats.key(addr)
        val numeric = k.length == 9 && k.all(Char::isDigit)
        runCatching {
            c.contentResolver.update(
                Telephony.Sms.Inbox.CONTENT_URI,
                ContentValues().apply {
                    put(Telephony.Sms.READ, 1)
                    put(Telephony.Sms.SEEN, 1)
                },
                "${Telephony.Sms.READ} = 0 AND ${Telephony.Sms.ADDRESS} " +
                        if (numeric) "LIKE ?" else "= ?",
                arrayOf(if (numeric) "%$k" else addr)
            )
        }
    }
}

object Contacts {

    /**
     * Cihaz rehberindeki isim/numara çiftleri. Aynı kişinin her numarası ayrı
     * kayıt. Sunucu bunu istemciye tek mesajda yolladığı için 2000 ile sınırlı;
     * istemci de kendi rehberini aynı yoldan okuyor.
     */
    fun all(c: Context): List<Directory.Entry> {
        val out = ArrayList<Directory.Entry>()
        try {
            c.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC LIMIT 2000"
            )?.use {
                while (it.moveToNext()) {
                    val n = it.getString(0) ?: continue
                    val p = it.getString(1) ?: continue
                    if (n.isBlank() || p.isBlank()) continue
                    out += Directory.Entry(n, p)
                }
            }
        } catch (e: Exception) {
            // İzin yoksa boş liste; rehbersiz de çalışılıyor.
        }
        return out
    }

    fun name(c: Context, num: String): String {
        if (num.isBlank()) return ""
        return try {
            val u = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(num)
            )
            c.contentResolver.query(
                u, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null
            )?.use { if (it.moveToFirst()) it.getString(0) ?: "" else "" } ?: ""
        } catch (e: Exception) {
            ""
        }
    }
}

object Notif {
    const val BG = "mn_bg"

    // Kanal ayarları oluşturulduktan sonra değiştirilemiyor; ses veya önem
    // değişirse kimliğin de değişmesi gerekir.
    const val SMS_CH = "mn_sms"
    const val CALL_CH = "mn_call"

    /**
     * Süren çağrı ayrı ve sessiz bir kanalda: çağrı cevaplandığında bildirim
     * güncelleniyor ve zil sesli kanalda kalırsa yeniden çalıyordu.
     */
    const val CALL_ON_CH = "mn_call_on"

    const val ID_CALL = 50
    const val ID_ALERT = 51

    /**
     * Süren çağrı zil bildiriminden ayrı kimlikte. Aynı kimliği sessiz kanala
     * güncellemek Samsung'da çalan zili kesmiyordu, görüşme boyunca çalmaya
     * devam ediyordu; bildirimi iptal etmek kesiyor.
     */
    const val ID_CALL_ON = 52

    /** Diğer telefondan gelen ya da ona giden uygulama güncellemesi. */
    const val UPD_CH = "mn_update"
    const val ID_APK = 53
    const val ID_INSTALL = 54

    fun init(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(BG, "Servis", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Bağlantıyı ayakta tutan kalıcı bildirim"
                setShowBadge(false)
            }
        )

        // Onay isteyen kurulum görünür olmalı; ilerleme bildirimleri sessiz
        // gönderiliyor, kanal yüksek önemde olsa da çalmıyor.
        nm.createNotificationChannel(
            NotificationChannel(UPD_CH, "Güncelleme", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Uygulamanın diğer telefona gönderilmesi ve kurulması"
                setShowBadge(false)
            }
        )

        // Cihazın kendi bildirim sesi. Ekran kapalıyken sessiz bir bildirim
        // görünmez olduğu için ses ve titreşim burada açıkça veriliyor.
        nm.createNotificationChannel(
            NotificationChannel(SMS_CH, "Mesaj", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Diğer telefona gelen SMS"
                enableVibration(true)
                enableLights(true)
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        )

        nm.createNotificationChannel(
            NotificationChannel(
                CALL_ON_CH, "Süren çağrı", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Diğer telefonda süren çağrı"
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )

        // Çağrı için bildirim sesi değil, cihazın zil sesi kullanılıyor.
        nm.createNotificationChannel(
            NotificationChannel(CALL_CH, "Çağrı", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Diğer telefona gelen çağrı"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 700, 600, 700, 600, 700)
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }

    private fun pi(c: Context) = PendingIntent.getActivity(
        c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    /** Tam ekran niyeti: kilidin üstünde açılan çağrı ekranı. Bkz. CallActivity. */
    private fun callPi(c: Context) = PendingIntent.getActivity(
        c, 1,
        Intent(c, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE
    )

    fun ongoing(c: Context, t: String, s: String): Notification =
        NotificationCompat.Builder(c, BG)
            .setContentTitle(t)
            .setContentText(s)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi(c))
            .build()

    fun update(c: Context, id: Int, t: String, s: String) =
        c.getSystemService(NotificationManager::class.java).notify(id, ongoing(c, t, s))

    /**
     * Sunucudan dönen hatalar ve gönderilemeyen mesajlar için. Özellikle çağrı
     * kontrolü üretici katmanına takıldığında kullanıcı sessiz kalmasın diye.
     */
    fun alert(c: Context, title: String, text: String) =
        c.getSystemService(NotificationManager::class.java).notify(
            ID_ALERT,
            NotificationCompat.Builder(c, SMS_CH)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(R.drawable.ic_stat_sms)
                .setContentIntent(pi(c))
                .setAutoCancel(true)
                .build()
        )

    /** Bildirim butonu -> CallActionReceiver -> sunucuya komut. */
    private fun act(c: Context, action: String) = PendingIntent.getBroadcast(
        c, action.hashCode(),
        Intent(c, CallActionReceiver::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /**
     * Konuşma bildirimi. MessagingStyle ile son mesajlar birlikte görünür ve
     * bildirimin içinden cevap yazılabilir (RemoteInput).
     *
     * Bildirim kimliği konuşma başına sabit, böylece aynı kişiden gelen ikinci
     * mesaj yeni bir bildirim açmak yerine mevcut olanı günceller.
     */
    fun chat(c: Context, chat: Chats.Chat) {
        val me = Person.Builder().setName("Ben").build()
        val them = Person.Builder().setName(chat.title).build()

        val style = NotificationCompat.MessagingStyle(me)
        // addMessage'da person null ise mesaj kullanıcıya ait sayılır.
        chat.lines.takeLast(8).forEach {
            style.addMessage(it.body, it.ts, if (it.out) null else them)
        }

        val id = Chats.notifId(Chats.key(chat.addr))
        val input = RemoteInput.Builder(ReplyReceiver.KEY).setLabel("Cevapla").build()

        // Doğrulama kodu varsa tek dokunuşla panoya. Bildirimde en çok üç
        // düğme görünüyor; kod en sık kullanılan olduğu için başta.
        val code = chat.lastIn?.let { Otp.find(it.body) }
        val copy = code?.let {
            PendingIntent.getBroadcast(
                c, id,
                Intent(c, CopyReceiver::class.java)
                    .setAction(CopyReceiver.ACTION)
                    .putExtra(CopyReceiver.CODE, it)
                    .putExtra(ReplyReceiver.ADDR, chat.addr),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val read = PendingIntent.getBroadcast(
            c, id,
            Intent(c, ReadReceiver::class.java)
                .setAction(ReadReceiver.ACTION)
                .putExtra(ReplyReceiver.ADDR, chat.addr),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // RemoteInput sonucu doldurabilsin diye PendingIntent MUTABLE olmalı.
        val reply = PendingIntent.getBroadcast(
            c, id,
            Intent(c, ReplyReceiver::class.java)
                .setAction(ReplyReceiver.ACTION)
                .putExtra(ReplyReceiver.ADDR, chat.addr),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )

        val b = NotificationCompat.Builder(c, SMS_CH)
            .setStyle(style)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setContentIntent(pi(c))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        if (code != null && copy != null) b.addAction(
            NotificationCompat.Action.Builder(R.drawable.ic_stat_sms, "Kopyala: $code", copy)
                .setShowsUserInterface(false)
                .build()
        )

        c.getSystemService(NotificationManager::class.java).notify(
            id,
            b
                .addAction(
                    NotificationCompat.Action.Builder(
                        R.drawable.ic_stat_sms, "Cevapla", reply
                    )
                        .addRemoteInput(input)
                        .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                        .setAllowGeneratedReplies(true)
                        .build()
                )
                .addAction(
                    NotificationCompat.Action.Builder(
                        R.drawable.ic_stat_sms, "Okundu", read
                    )
                        .setSemanticAction(
                            NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ
                        )
                        .setShowsUserInterface(false)
                        .build()
                )
                .build()
        )
    }

    /** Konuşmanın bildirimini kaldırır: okundu denildi ya da konuşma açıldı. */
    fun clearChat(c: Context, key: String) =
        c.getSystemService(NotificationManager::class.java).cancel(Chats.notifId(key))

    /** Cevapsız sanılan çağrının reddedildiği ya da cevaplandığı çağrı kaydından anlaşıldı. */
    fun clearMissed(c: Context, number: String) =
        c.getSystemService(NotificationManager::class.java)
            .cancel(Chats.missedNotifId(Chats.key(number)))

    /**
     * Güncelleme aktarımının durumu. [pct] 0-100 arası ilerleme çubuğu, -1
     * çubuksuz. [ongoing] sürerken kaydırılıp atılamasın diye.
     */
    fun apk(c: Context, title: String, text: String, pct: Int = -1, ongoing: Boolean = false) =
        c.getSystemService(NotificationManager::class.java).notify(
            ID_APK,
            NotificationCompat.Builder(c, UPD_CH)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setSilent(true)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setContentIntent(pi(c))
                .apply { if (pct >= 0) setProgress(100, pct, false) }
                .build()
        )

    fun clearApk(c: Context) =
        c.getSystemService(NotificationManager::class.java).cancel(ID_APK)

    /**
     * Sistem kurulum onayı istiyor. Arka plandan etkinlik başlatılamadığı için
     * onay ekranı bildirime bağlanıyor; dokununca sistemin kurulum diyaloğu açılır.
     */
    fun confirmInstall(c: Context, confirm: Intent) =
        c.getSystemService(NotificationManager::class.java).notify(
            ID_INSTALL,
            NotificationCompat.Builder(c, UPD_CH)
                .setContentTitle("Güncelleme hazır")
                .setContentText("Diğer telefondan gelen sürümü kurmak için dokun")
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getActivity(
                        c, ID_INSTALL, confirm,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
                .build()
        )

    /**
     * Cevapsız çağrı bildirimi. Çağrı bildirimi çağrı bitince kapandığı için
     * o anda telefona bakmayan kullanıcı çağrıdan hiç haberdar olmuyordu.
     * Bu bildirim kalıcı: kullanıcı kapatana ya da dokunana kadar durur.
     */
    fun missedCall(c: Context, e: Calls.Entry) =
        c.getSystemService(NotificationManager::class.java).notify(
            // Sabit kimlik ikinci cevapsız çağrının birinciyi ezmesine yol
            // açıyordu; arayan başına ayrı bildirim.
            Chats.missedNotifId(Chats.key(e.number)),
            NotificationCompat.Builder(c, CALL_CH)
                .setContentTitle("Cevapsız çağrı")
                .setContentText(e.title)
                .setSmallIcon(R.drawable.ic_stat_call)
                .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi(c))
                .setAutoCancel(true)
                .setShowWhen(true)
                .setWhen(e.ts)
                .build()
        )

    /**
     * Çağrı bildirimi. CallStyle kullanıldığı için sistem bunu gerçek bir çağrı
     * gibi gösteriyor: kilit ekranında tam ekran, cihazın zil sesiyle.
     *
     * Ses bu telefonda yok; cevaplama ve kapatma diğer telefonda gerçekleşir.
     */
    fun call(c: Context, who: String, state: String, sim: String = "") {
        val person = Person.Builder().setName(who).setImportant(true).build()
        val ringing = state == "RINGING"

        val b = NotificationCompat.Builder(c, if (ringing) CALL_CH else CALL_ON_CH)
            .setSmallIcon(R.drawable.ic_stat_call)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(if (ringing) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_DEFAULT)
            .setOngoing(true)
            // Aynı bildirimin güncellenmesi zili yeniden çaldırmasın.
            .setOnlyAlertOnce(true)
            .setContentIntent(pi(c))
            .setStyle(
                if (ringing) NotificationCompat.CallStyle.forIncomingCall(
                    person, act(c, CallActionReceiver.HANGUP), act(c, CallActionReceiver.ANSWER)
                ) else NotificationCompat.CallStyle.forOngoingCall(
                    person, act(c, CallActionReceiver.HANGUP)
                )
            )

        // Ekran kapalıyken uyansın diye tam ekran niyeti. İzin verilmemişse
        // sistem bunu sessizce yüksek öncelikli bildirime düşürüyor.
        if (ringing) b.setFullScreenIntent(callPi(c), true)
        // Çift SIM'de hangi hatta geldiği; tek SIM'de boş.
        if (sim.isNotBlank()) b.setSubText(sim)
        when (state) {
            "DIALING" -> b.setContentText("Aranıyor")
            // Yanıtla'ya basıldı, sunucudan OFFHOOK henüz gelmedi.
            "ANSWERING" -> b.setContentText("Bağlanıyor")
        }

        val nm = c.getSystemService(NotificationManager::class.java)
        if (ringing) nm.notify(ID_CALL, b.build())
        else {
            // Zil bildirimi iptal: ses ancak böyle kesiliyor. Bkz. ID_CALL_ON.
            nm.cancel(ID_CALL)
            nm.notify(ID_CALL_ON, b.build())
        }
    }

    fun clearCall(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.cancel(ID_CALL)
        nm.cancel(ID_CALL_ON)
    }
}
