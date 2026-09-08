package com.mtlive.relay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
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
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

const val DEFAULT_PORT = 8765

/** Protokol surumu. Iki taraf esit degilse el sikisma reddedilir. */
const val PROTO = 1

/**
 * RFCOMM servis kaydinin UUID'si. Sabit ve bu uygulamaya ozel; istemci eslesmis
 * cihazlarda bu UUID'yi arayarak sunucuyu buluyor.
 */
val RELAY_UUID: UUID = UUID.fromString("f47b8d20-7c3a-4e6f-9b21-5a0c1d3e8f42")

fun msg(t: String, vararg kv: Pair<String, Any?>): JSONObject {
    val o = JSONObject().put("t", t).put("ts", System.currentTimeMillis())
    kv.forEach { o.put(it.first, it.second) }
    return o
}

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("relay", Context.MODE_PRIVATE)

    fun role(c: Context): String = p(c).getString("role", "") ?: ""
    fun setRole(c: Context, r: String) = p(c).edit().putString("role", r).apply()

    fun host(c: Context): String = p(c).getString("host", "") ?: ""
    fun setHost(c: Context, h: String) = p(c).edit().putString("host", h).apply()

    fun port(c: Context): Int = p(c).getInt("port", DEFAULT_PORT)
    fun setPort(c: Context, v: Int) = p(c).edit().putInt("port", v).apply()

    fun key(c: Context): String = p(c).getString("key", "") ?: ""
    fun setKey(c: Context, k: String) = p(c).edit().putString("key", Auth.normalize(k)).apply()

    /** Sunucu tarafi: anahtar yoksa uret. Ilk ServerService baslangicinda cagrilir. */
    @Synchronized
    fun orCreateKey(c: Context): String {
        val k = key(c)
        if (k.isNotBlank()) return k
        val fresh = Auth.newKey()
        setKey(c, fresh)
        return fresh
    }

    /** Istemci tarafi: sunucudan alinan son olayin sira numarasi. */
    fun seq(c: Context): Long = p(c).getLong("seq", 0)
    fun setSeq(c: Context, v: Long) = p(c).edit().putLong("seq", v).apply()

    fun historyDays(c: Context): Int = p(c).getInt("days", 3)
    fun setHistoryDays(c: Context, v: Int) = p(c).edit().putInt("days", v).apply()

    /** Hotspot kapaliyken Bluetooth RFCOMM'a dusulsun mu. */
    fun bluetooth(c: Context): Boolean = p(c).getBoolean("bt", true)
    fun setBluetooth(c: Context, v: Boolean) = p(c).edit().putBoolean("bt", v).apply()

    /**
     * En son basariyla baglanilan Bluetooth cihazinin adresi. Eslesmis cihaz
     * listesi uzunsa her seferinde hepsini denemek dakikalar suruyor.
     */
    fun btDevice(c: Context): String = p(c).getString("btdev", "") ?: ""
    fun setBtDevice(c: Context, v: String) = p(c).edit().putString("btdev", v).apply()
}

/**
 * Paylasilan anahtarla challenge-response dogrulama. Anahtarin kendisi agdan
 * hic gecmez: sunucu rastgele bir nonce yollar, istemci HMAC-SHA256 ile imzalar.
 *
 * Bu sifreleme degil, trafik hala duz JSON. Amaci ayni agdaki yabanci bir
 * cihazin baglanip SMS gondermesini engellemek.
 */
object Auth {
    private val rnd = SecureRandom()

    /** Kullanici elle yazacagi icin karistirilmayan alfabe: I, O, 0, 1 yok. */
    private const val ALPHA = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    fun newKey(): String = (1..8).map { ALPHA[rnd.nextInt(ALPHA.length)] }.joinToString("")

    /** Bosluk ve harf buyuklugu farkini yut. Iki tarafta da ayni sekilde uygulanir. */
    fun normalize(k: String): String = k.trim().replace(" ", "").uppercase()

    // java.util.Base64 API 26'dan beri var (minSdk 29). android.util.Base64
    // yerine bunu kullanmak Auth'u saf JVM kodu yapiyor, yani test edilebilir.
    private val b64: Base64.Encoder = Base64.getEncoder()

    fun nonce(): String = b64.encodeToString(ByteArray(18).also { rnd.nextBytes(it) })

    fun mac(key: String, nonce: String): String {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(normalize(key).toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return b64.encodeToString(m.doFinal(nonce.toByteArray(Charsets.UTF_8)))
    }

    /** Zamanlama sizintisi olmasin diye erken cikmayan karsilastirma. */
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
 * Sunucudan cikan olaylarin kalici gunlugu. Istemci bagli degilken gelen SMS ve
 * cagrilar buraya yazilir, istemci baglaninca kaldigi yerden devam eder.
 *
 * Her satir bir JSON nesnesi, icinde artan "seq" alani bulunur.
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

    /** Olaya sira numarasi basar ve diske yazar. Numara geri doner. */
    @Synchronized
    fun append(o: JSONObject): Long {
        val f = file ?: return 0L
        seq++
        o.put("seq", seq)
        try {
            f.appendText(o.toString() + "\n")
            // Satir sayisi bellekte tutuluyor; her olayda dosyayi bastan okumak
            // gelen her SMS icin gereksiz bir tam dosya taramasi demekti.
            count++
            if (count > TRIM_AT) trim(f)
        } catch (e: Exception) {
        }
        return seq
    }

    /** Son yazilan olayin sira numarasi. Istemci geride mi, ilerde mi anlar. */
    @Synchronized
    fun current(): Long = seq

    /** since'ten sonraki olaylar, eskiden yeniye siralanmis. */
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
    class Peer(private val out: PrintWriter) {
        @Volatile
        var authed = false

        /** El sikismada istemcinin bildirdigi cihaz adi. Sunucu ekraninda gorunur. */
        @Volatile
        var name = ""

        /**
         * PrintWriter IOException firlatmaz, hatayi kendi icinde bayrakla tutar.
         * Basari bu yuzden checkError() ile sorulur; aksi halde kopmus istemci
         * listede kalir ve her olayda bosa yazilir.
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

    /** Bagli istemcilerin cihaz adlari. Ayni anda birden fazla istemci olabilir. */
    fun names(): List<String> = synchronized(peers) {
        peers.filter { it.authed }.map { it.name.ifBlank { "istemci" } }
    }

    /**
     * Olayi gunluge yazar, sonra dogrulanmis istemcilere yollar.
     * Bagli istemci yoksa olay kaybolmaz, gunlukte bekler.
     */
    fun push(c: Context, o: JSONObject) {
        Journal.ensure(c)
        Journal.append(o)
        fanout(o.toString())
    }

    /** Gunluge girmeyen anlik trafik: ping, backlog gibi. */
    fun volatilePush(o: JSONObject) = fanout(o.toString())

    private fun fanout(s: String) {
        synchronized(peers) {
            val it = peers.iterator()
            while (it.hasNext()) {
                val p = it.next()
                if (!p.authed) continue
                val ok = try {
                    p.write(s)
                } catch (e: Exception) {
                    false
                }
                if (!ok) it.remove()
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
}

object Contacts {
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
    const val BG = "relay_bg"
    const val SMS_CH = "relay_sms"
    const val CALL_CH = "relay_call"
    const val ID_CALL = 50
    const val ID_ALERT = 51

    fun init(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(BG, "Servis", NotificationManager.IMPORTANCE_MIN)
        )
        nm.createNotificationChannel(
            NotificationChannel(SMS_CH, "Mesaj", NotificationManager.IMPORTANCE_HIGH)
        )
        nm.createNotificationChannel(
            NotificationChannel(CALL_CH, "Cagri", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 500, 300, 500, 300, 500)
            }
        )
    }

    private fun pi(c: Context) = PendingIntent.getActivity(
        c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    fun ongoing(c: Context, t: String, s: String): Notification =
        NotificationCompat.Builder(c, BG)
            .setContentTitle(t)
            .setContentText(s)
            .setSmallIcon(R.drawable.ic_stat_relay)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi(c))
            .build()

    fun update(c: Context, id: Int, t: String, s: String) =
        c.getSystemService(NotificationManager::class.java).notify(id, ongoing(c, t, s))

    /**
     * Konusma bildirimi. MessagingStyle ile son mesajlar birlikte gorunur ve
     * bildirimin icinden cevap yazilabilir (RemoteInput).
     *
     * Bildirim kimligi konusma basina sabit, boylece ayni kisiden gelen ikinci
     * mesaj yeni bir bildirim acmak yerine mevcut olani gunceller.
     */
    fun chat(c: Context, chat: Chats.Chat) {
        val me = Person.Builder().setName("Ben").build()
        val them = Person.Builder().setName(chat.title).build()

        val style = NotificationCompat.MessagingStyle(me)
        // addMessage'da person null ise mesaj kullaniciya ait sayilir.
        chat.lines.takeLast(8).forEach {
            style.addMessage(it.body, it.ts, if (it.out) null else them)
        }

        val id = Chats.notifId(Chats.key(chat.addr))
        val input = RemoteInput.Builder(ReplyReceiver.KEY).setLabel("Cevapla").build()

        // RemoteInput sonucu doldurabilsin diye PendingIntent MUTABLE olmali.
        val reply = PendingIntent.getBroadcast(
            c, id,
            Intent(c, ReplyReceiver::class.java)
                .setAction(ReplyReceiver.ACTION)
                .putExtra(ReplyReceiver.ADDR, chat.addr),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )

        c.getSystemService(NotificationManager::class.java).notify(
            id,
            NotificationCompat.Builder(c, SMS_CH)
                .setStyle(style)
                .setSmallIcon(R.drawable.ic_stat_sms)
                .setContentIntent(pi(c))
                .setAutoCancel(true)
                .addAction(
                    NotificationCompat.Action.Builder(
                        R.drawable.ic_stat_sms, "Cevapla", reply
                    )
                        .addRemoteInput(input)
                        .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                        .setAllowGeneratedReplies(true)
                        .build()
                )
                .build()
        )
    }

    /**
     * Sunucudan donen hatalar ve gonderilemeyen mesajlar icin. Ozellikle cagri
     * kontrolu uretici katmanina takildiginda kullanici sessiz kalmasin diye.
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
     * Cagri bildirimi. Caliyorken cevapla/reddet, gorusme sirasinda kapat.
     * Bu telefonda ses yok; islem diger telefonda gerceklesir.
     */
    fun call(c: Context, who: String, state: String) {
        val ringing = state == "RINGING"
        val b = NotificationCompat.Builder(c, CALL_CH)
            .setContentTitle(
                when (state) {
                    "RINGING" -> "Gelen cagri"
                    "DIALING" -> "Aranıyor"
                    else -> "Gorusme suruyor"
                }
            )
            .setContentText(who)
            .setSmallIcon(R.drawable.ic_stat_call)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setContentIntent(pi(c))

        if (ringing) b.addAction(
            R.drawable.ic_stat_call, "Cevapla", act(c, CallActionReceiver.ANSWER)
        )
        b.addAction(
            R.drawable.ic_stat_call,
            if (ringing) "Reddet" else "Kapat",
            act(c, CallActionReceiver.HANGUP)
        )

        c.getSystemService(NotificationManager::class.java).notify(ID_CALL, b.build())
    }

    fun clearCall(c: Context) =
        c.getSystemService(NotificationManager::class.java).cancel(ID_CALL)
}
