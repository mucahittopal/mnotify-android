package com.mtlive.mnotify

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * SIM'li telefon gelen SMS'i ve cevapsız çağrıyı doğrudan Telegram'a ya da
 * ntfy'ye gönderir; ikinci telefon menzil dışındayken de haber gelsin diye.
 * Kendi internet köprümüz yok; SIM'li telefonun mobil verisi yetiyor.
 *
 * Varsayılan "uzaktayken": olay anında bağlı istemci yoksa 90 saniye beklenir,
 * o arada bir istemci bağlanırsa olayı zaten kuyruktan almıştır ve gönderilmez.
 * "Her zaman" seçilirse hepsi gider. Gönderilemeyen bir gün boyunca yeniden
 * denenir.
 *
 * Gizlilik: metinler Telegram'ın ya da ntfy sunucusunun üstünden geçer.
 * ntfy.sh herkese açık; konu adı tahmin edilemez olmalı. Anahtarlar ve metin
 * günlüğe yazılmaz.
 */
object Forward {
    private const val AWAY_WAIT_MS = 90_000L
    private const val GIVE_UP_MS = 24 * 3600_000L
    private const val MAX_QUEUE = 300

    data class Config(
        val on: Boolean = false,
        /** "away" ya da "always". */
        val mode: String = "away",
        val calls: Boolean = true,
        val apps: Boolean = false,
        val tgToken: String = "",
        val tgChat: String = "",
        val ntfyUrl: String = "https://ntfy.sh",
        val ntfyTopic: String = "",
        val ntfyToken: String = ""
    ) {
        val telegram: Boolean get() = tgToken.isNotBlank() && tgChat.isNotBlank()
        val ntfy: Boolean get() = ntfyTopic.isNotBlank() && ntfyUrl.isNotBlank()
        val usable: Boolean get() = on && (telegram || ntfy)
    }

    private fun p(c: Context) = c.getSharedPreferences("mnotify_fwd", Context.MODE_PRIVATE)

    fun config(c: Context): Config {
        val s = p(c)
        return Config(
            on = s.getBoolean("on", false),
            mode = s.getString("mode", "away") ?: "away",
            calls = s.getBoolean("calls", true),
            apps = s.getBoolean("apps", false),
            tgToken = s.getString("tgToken", "").orEmpty(),
            tgChat = s.getString("tgChat", "").orEmpty(),
            ntfyUrl = s.getString("ntfyUrl", "https://ntfy.sh") ?: "https://ntfy.sh",
            ntfyTopic = s.getString("ntfyTopic", "").orEmpty(),
            ntfyToken = s.getString("ntfyToken", "").orEmpty()
        )
    }

    /**
     * İstemcinin gönderdiği ayar. Anahtar alanları boş gelirse eskisi kalır:
     * istemci anahtarın kendisini değil yalnızca son dört hanesini görüyor.
     * "clear" listesindeki alanlar silinir.
     */
    fun save(c: Context, o: JSONObject) {
        val old = config(c)
        val clear = o.optJSONArray("clear")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() }.orEmpty()
        fun keep(field: String, new: String, prev: String) =
            if (field in clear) "" else new.trim().ifBlank { prev }
        p(c).edit()
            .putBoolean("on", o.optBoolean("on", old.on))
            .putString("mode", if (o.optString("mode") == "always") "always" else "away")
            .putBoolean("calls", o.optBoolean("calls", old.calls))
            .putBoolean("apps", o.optBoolean("apps", old.apps))
            .putString("tgToken", keep("tgToken", o.optString("tgToken"), old.tgToken))
            .putString("tgChat", o.optString("tgChat", old.tgChat).trim())
            .putString("ntfyUrl", o.optString("ntfyUrl", old.ntfyUrl).trim().trimEnd('/').ifBlank { "https://ntfy.sh" })
            .putString("ntfyTopic", o.optString("ntfyTopic", old.ntfyTopic).trim())
            .putString("ntfyToken", keep("ntfyToken", o.optString("ntfyToken"), old.ntfyToken))
            .apply()
        val n = config(c)
        Diag.log("ilet", "ayar: açık=${n.on} mod=${n.mode} telegram=${n.telegram} ntfy=${n.ntfy}")
    }

    /** İstemciye giden ayar; anahtarlar maskeli. */
    fun json(c: Context): JSONObject {
        val k = config(c)
        return msg(
            "fwd",
            "on" to k.on, "mode" to k.mode, "calls" to k.calls, "apps" to k.apps,
            "tgChat" to k.tgChat, "tgToken" to ForwardText.mask(k.tgToken),
            "ntfyUrl" to k.ntfyUrl, "ntfyTopic" to k.ntfyTopic, "ntfyToken" to ForwardText.mask(k.ntfyToken)
        )
    }

    // ------------------------------------------------------------ olaylar

    fun onSms(c: Context, from: String, name: String, body: String) =
        enqueue(c, ForwardText.sms(from, name, body))

    fun onMissed(c: Context, number: String, name: String) {
        if (config(c).calls) enqueue(c, ForwardText.missed(number, name))
    }

    fun onApp(c: Context, app: String, title: String, text: String) {
        if (config(c).apps) enqueue(c, ForwardText.app(app, title, text))
    }

    private fun enqueue(c: Context, text: String) {
        val k = config(c)
        if (!k.usable) return
        val now = System.currentTimeMillis()
        val away = k.mode != "always"
        // Bağlı istemci olayı canlı aldı.
        if (away && Bus.authedCount() > 0) return
        val item = JSONObject()
            .put("at", now)
            .put("due", if (away) now + AWAY_WAIT_MS else now)
            .put("away", away)
            .put("text", text)
            .put("tries", 0)
        synchronized(this) {
            val q = readQ(c)
            q.put(item)
            while (q.length() > MAX_QUEUE) q.remove(0)
            writeQ(c, q)
        }
        pool?.schedule({ flush(c) }, if (away) AWAY_WAIT_MS + 1000 else 0, TimeUnit.MILLISECONDS)
    }

    // ------------------------------------------------------------ kuyruk

    private fun qFile(c: Context) = File(c.filesDir, "fwd_queue.json")

    private fun readQ(c: Context): JSONArray =
        runCatching { JSONArray(qFile(c).readText()) }.getOrDefault(JSONArray())

    private fun writeQ(c: Context, a: JSONArray) {
        runCatching { qFile(c).writeText(a.toString()) }
    }

    /** Sorun raporu için: gönderilmeyi bekleyen olay sayısı. */
    fun pending(c: Context): Int = synchronized(this) { readQ(c).length() }

    private var pool: ScheduledExecutorService? = null

    /** Sunucu servisiyle başlar: kuyruğu dakikada bir boşaltır. */
    @Synchronized
    fun start(c: Context) {
        if (pool != null) return
        val app = c.applicationContext
        pool = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mn-forward").apply { isDaemon = true } }
            .also { it.scheduleWithFixedDelay({ flush(app) }, 20, 60, TimeUnit.SECONDS) }
    }

    @Synchronized
    fun stop() {
        pool?.shutdownNow()
        pool = null
    }

    private fun flush(c: Context) {
        val k = config(c)
        val items = synchronized(this) { readQ(c) }
        if (items.length() == 0) return
        val now = System.currentTimeMillis()
        val keep = JSONArray()
        for (i in 0 until items.length()) {
            val it = items.optJSONObject(i) ?: continue
            val at = it.optLong("at")
            when {
                now - at > GIVE_UP_MS -> Diag.log("ilet", "bir günde gönderilemedi, bırakıldı")
                !k.usable -> {}
                it.optLong("due") > now -> keep.put(it)
                // Olaydan sonra bir istemci bağlandı: olayı kuyruktan aldı.
                it.optBoolean("away") && (Bus.authedCount() > 0 || Bus.lastAuthedAt > at) -> {}
                else -> {
                    val err = deliver(k, it.optString("text"))
                    if (err != null) {
                        val tries = it.optInt("tries") + 1
                        val wait = minOf(3600_000L, 60_000L shl minOf(tries, 6))
                        keep.put(it.put("tries", tries).put("due", now + wait))
                        Diag.throttled("ilet-err", "ilet", "gönderilemedi: $err", 30 * 60_000L)
                    } else Diag.log("ilet", "iletildi")
                }
            }
        }
        synchronized(this) {
            // Gönderirken yeni olay eklendiyse onu da koru.
            val fresh = readQ(c)
            for (i in items.length() until fresh.length()) fresh.optJSONObject(i)?.let { keep.put(it) }
            writeQ(c, keep)
        }
    }

    /** Hedeflerin hepsine; biri bile tuttuysa başarılı sayılır. Hata metni ya da null. */
    private fun deliver(k: Config, text: String): String? {
        val errs = ArrayList<String>()
        var any = false
        if (k.telegram) runCatching { telegram(k, text) }
            .onSuccess { any = true }.onFailure { errs += "Telegram: ${it.message}" }
        if (k.ntfy) runCatching { ntfy(k, text) }
            .onSuccess { any = true }.onFailure { errs += "ntfy: ${it.message}" }
        return if (any) null else errs.joinToString("; ").ifBlank { "hedef yok" }
    }

    private fun telegram(k: Config, text: String) {
        http(
            "https://api.telegram.org/bot${k.tgToken}/sendMessage",
            JSONObject().put("chat_id", k.tgChat).put("text", text)
                .put("disable_web_page_preview", true).toString()
        )
    }

    /** JSON ile yayın: başlık ve metin UTF-8 kalıyor (HTTP başlığı Türkçe karakteri bozuyor). */
    private fun ntfy(k: Config, text: String) {
        val (title, body) = text.split('\n', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        http(
            k.ntfyUrl,
            JSONObject().put("topic", k.ntfyTopic).put("title", title)
                .put("message", body.ifBlank { title }).toString(),
            if (k.ntfyToken.isNotBlank()) mapOf("Authorization" to "Bearer ${k.ntfyToken}") else emptyMap()
        )
    }

    private fun http(url: String, json: String?, headers: Map<String, String> = emptyMap(), get: Boolean = false): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.requestMethod = if (get) "GET" else "POST"
            headers.forEach { (h, v) -> conn.setRequestProperty(h, v) }
            if (!get && json != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val body = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }
            }.getOrNull().orEmpty()
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            return body
        } finally {
            conn.disconnect()
        }
    }

    // ------------------------------------------------------------ istemci düğmeleri

    /** "Dene": hemen, kuyruksuz. Hata metni ya da null. Ağ işi. */
    fun test(c: Context): String? {
        val k = config(c)
        if (!k.telegram && !k.ntfy) return "Telegram ya da ntfy bilgisi eksik"
        return deliver(k, "MNotify deneme\nBu telefona gelen SMS'ler buraya da iletilecek.")
    }

    /**
     * Telegram sohbet kimliği: kullanıcı bota bir mesaj atar, son mesajın
     * sohbeti bulunur. (kimlik, ad) ya da hata. Ağ işi.
     */
    fun findChat(c: Context, tokenIn: String): Result<Pair<String, String>> = runCatching {
        val token = tokenIn.trim().ifBlank { config(c).tgToken }
        require(token.isNotBlank()) { "Önce bot anahtarını yaz" }
        val r = JSONObject(http("https://api.telegram.org/bot$token/getUpdates", null, get = true))
        val list = r.optJSONArray("result") ?: JSONArray()
        var found: Pair<String, String>? = null
        for (i in 0 until list.length()) {
            val u = list.optJSONObject(i) ?: continue
            val chat = (u.optJSONObject("message") ?: u.optJSONObject("channel_post"))?.optJSONObject("chat") ?: continue
            val name = chat.optString("title").ifBlank {
                listOf(chat.optString("first_name"), chat.optString("last_name")).filter { it.isNotBlank() }.joinToString(" ")
            }
            found = (chat.opt("id")?.toString() ?: continue) to name
        }
        found ?: throw IllegalStateException("Bota henüz mesaj atılmamış; Telegram'da bota bir şey yaz, sonra tekrar dene")
    }
}

/** Saf Kotlin biçimler; JVM testinde çalışsın diye ayrı. */
object ForwardText {
    private fun who(number: String, name: String): String = when {
        name.isNotBlank() && number.isNotBlank() -> "$name ($number)"
        name.isNotBlank() -> name
        number.isNotBlank() -> number
        else -> "Gizli numara"
    }

    fun sms(from: String, name: String, body: String) = "SMS · ${who(from, name)}\n$body"

    fun missed(number: String, name: String) = "Cevapsız çağrı · ${who(number, name)}"

    fun app(app: String, title: String, text: String) =
        listOf(app, title).filter { it.isNotBlank() }.joinToString(" · ") + if (text.isNotBlank()) "\n$text" else ""

    /** "…a1b2"; boşsa boş. İstemci anahtarın kayıtlı olduğunu görsün ama kendisini görmesin. */
    fun mask(secret: String): String = if (secret.isBlank()) "" else "…" + secret.takeLast(4)
}
