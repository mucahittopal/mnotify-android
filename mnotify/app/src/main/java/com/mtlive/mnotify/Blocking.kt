package com.mtlive.mnotify

import android.app.role.RoleManager
import android.content.Context
import android.telecom.Call
import android.telecom.CallScreeningService
import org.json.JSONArray
import org.json.JSONObject

/**
 * Engellenen numaralar; SIM'li telefonda tutulur, ikinci telefondan yönetilir.
 *
 * Çağrı [BlockService] ile çalmadan reddediliyor: Android 10'dan beri "arama
 * tarama" rolünü tutan uygulama gelen çağrıyı Telecom'a bırakmadan
 * reddedebiliyor; varsayılan telefon uygulaması olmak gerekmiyor. Reddedilen
 * çağrı telefonun kaydına "engellendi" diye düşer, istemci de onu öyle görür.
 * SMS'leri iletilmez, geçmişte de görünmez.
 *
 * Eşleme numaranın son 9 hanesiyle ([Chats.key]), yani +90 ile 0'lı biçim aynı.
 */
object Blocked {
    private fun p(c: Context) = c.getSharedPreferences("mnotify_block", Context.MODE_PRIVATE)

    /** Anahtar -> kullanıcının girdiği biçim. */
    @Synchronized
    fun all(c: Context): Map<String, String> {
        val raw = p(c).getString("list", "{}") ?: "{}"
        return runCatching {
            val o = JSONObject(raw)
            o.keys().asSequence().associateWith { o.optString(it) }
        }.getOrDefault(emptyMap())
    }

    fun isBlocked(c: Context, number: String): Boolean =
        number.isNotBlank() && BlockRules.matches(all(c).keys, number)

    @Synchronized
    fun set(c: Context, number: String, on: Boolean) {
        val k = BlockRules.keyOf(number) ?: return
        val m = all(c).toMutableMap()
        if (on) m[k] = number.trim() else m.remove(k)
        p(c).edit().putString("list", JSONObject(m as Map<*, *>).toString()).apply()
        Diag.log("engel", if (on) "numara engellendi (${m.size})" else "engel kaldırıldı (${m.size})")
    }

    fun hasRole(c: Context): Boolean = runCatching {
        c.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
    }.getOrDefault(false)

    /** İstemciye giden liste. */
    fun json(c: Context): JSONObject {
        val a = JSONArray()
        all(c).values.sorted().forEach { n ->
            a.put(JSONObject().put("n", n).put("name", Contacts.name(c, n)))
        }
        return msg("blocked", "items" to a, "role" to hasRole(c))
    }
}

/** Saf Kotlin eşleme kuralları; JVM testinde de çalışsın diye ayrı. */
object BlockRules {
    /** Engellenebilir anahtar; boş ya da anlamsız girişte null. */
    fun keyOf(number: String): String? {
        val t = number.trim()
        if (t.isEmpty()) return null
        val k = Chats.key(t)
        return if (k == "?") null else k
    }

    fun matches(keys: Set<String>, number: String): Boolean {
        val k = keyOf(number) ?: return false
        return k in keys
    }
}

/**
 * Engellenen numaradan gelen çağrıyı çalmadan reddeder. Diğer çağrılara
 * dokunmaz. Telecom bunu her gelen çağrıda bağlar; cevap hızlı olmalı.
 *
 * Not: Android, varsayılan telefon uygulaması olmayan tarama uygulamasını
 * rehberdeki numaralar için çağırmayabiliyor. Engelleme zaten çoğunlukla
 * rehber dışı numaralar için.
 */
class BlockService : CallScreeningService() {
    override fun onScreenCall(d: Call.Details) {
        val num = d.handle?.schemeSpecificPart.orEmpty()
        val incoming = d.callDirection == Call.Details.DIRECTION_INCOMING
        val block = incoming && runCatching { Blocked.isBlocked(this, num) }.getOrDefault(false)
        if (block) Diag.log("engel", "engellenen numaranın çağrısı reddedildi")
        respondToCall(
            d,
            CallResponse.Builder()
                .setDisallowCall(block)
                .setRejectCall(block)
                .setSkipNotification(block)
                .setSkipCallLog(false)
                .build()
        )
    }
}
