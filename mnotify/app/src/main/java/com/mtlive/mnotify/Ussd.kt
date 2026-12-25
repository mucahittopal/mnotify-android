package com.mtlive.mnotify

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * İkinci telefondan SIM'li telefonun hattıyla USSD kodu (bakiye, paket
 * sorgusu gibi). TelephonyManager.sendUssdRequest Android 8'den beri var ve
 * yalnızca CALL_PHONE istiyor. Tek adımlı kodlar: operatör menüsünde cevap
 * bekleyen çok adımlı oturumları Android bu yoldan açmıyor.
 */
object Ussd {
    private val main = Handler(Looper.getMainLooper())

    /** Cevap bu süre içinde gelmezse istemciye hata döner. */
    private const val WAIT_MS = 40_000L

    /**
     * [send] her gelen isteği bunlara göre süzüyor: yıldız ya da kareyle
     * başlayıp kareyle biten, rakam ve * # dışında bir şey içermeyen kod.
     */
    fun valid(code: String): Boolean = UssdRules.valid(code)

    @SuppressLint("MissingPermission")
    fun send(c: Context, code: String, slot: Int, reply: (JSONObject) -> Unit) {
        val clean = code.trim()
        val sims = Sims.list(c)
        val useSlot = if (slot >= 0 && sims.size >= 2) slot else -1
        val done = AtomicBoolean(false)
        fun finish(ok: Boolean, text: String) {
            if (!done.compareAndSet(false, true)) return
            Diag.log("ussd", if (ok) "cevap geldi" else "olmadı: $text")
            reply(msg("ussd_result", "code" to clean, "ok" to ok, "text" to text).sim(useSlot))
        }
        if (!valid(clean)) {
            finish(false, "Geçersiz kod; *123# gibi olmalı")
            return
        }
        val base = c.getSystemService(TelephonyManager::class.java)
        if (base == null) {
            finish(false, "Bu telefonda hat yok")
            return
        }
        val tm = sims.firstOrNull { it.slot == useSlot }?.let { base.createForSubscriptionId(it.subId) } ?: base
        Diag.log("ussd", "gönderiliyor" + if (useSlot >= 0) ", SIM ${useSlot + 1}" else "")
        main.post {
            try {
                tm.sendUssdRequest(clean, object : TelephonyManager.UssdResponseCallback() {
                    override fun onReceiveUssdResponse(t: TelephonyManager, req: String, resp: CharSequence) =
                        finish(true, resp.toString())

                    override fun onReceiveUssdResponseFailed(t: TelephonyManager, req: String, failure: Int) =
                        finish(false, UssdRules.failText(failure))
                }, main)
            } catch (e: SecurityException) {
                finish(false, "İzin yok (arama izni)")
            } catch (e: Exception) {
                finish(false, "Gönderilemedi: ${e.javaClass.simpleName}")
            }
        }
        main.postDelayed({ finish(false, "Operatörden ${WAIT_MS / 1000} saniyede cevap gelmedi") }, WAIT_MS)
    }
}

/** Saf Kotlin; JVM testinde çalışsın diye Android'siz. */
object UssdRules {
    private val pattern = Regex("^[*#][0-9*#]{1,38}#$")

    fun valid(code: String): Boolean = pattern.matches(code.trim())

    /** TelephonyManager.USSD_RETURN_FAILURE (-1) ve USSD_ERROR_SERVICE_UNAVAIL (-2). */
    fun failText(code: Int): String = when (code) {
        -1 -> "Operatör kodu kabul etmedi"
        -2 -> "USSD şu an kullanılamıyor (şebeke yok ya da hat meşgul)"
        else -> "Hata ($code)"
    }
}
