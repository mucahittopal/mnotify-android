package com.mtlive.mnotify

import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PersistableBundle
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.widget.Toast
import androidx.core.app.RemoteInput
import org.json.JSONObject

/** Çift SIM'de olaya hat bilgisi ekler; tek SIM'de ya da bilinmiyorsa dokunmaz. */
fun JSONObject.sim(slot: Int): JSONObject = apply { if (slot >= 0) put("sim", slot) }

/** Gelen SMS'i istemcilere yollar; [store] ise önce SMS veritabanına yazar. */
private fun relaySms(c: Context, i: Intent, store: Boolean) {
    val m = Telephony.Sms.Intents.getMessagesFromIntent(i) ?: return
    val first = m.firstOrNull() ?: return
    val from = first.originatingAddress ?: return
    val body = m.joinToString("") { it.messageBody ?: "" }
    val sub = i.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, i.getIntExtra("subscription", -1))
    // Varsayılan SMS uygulamasıyken engelli numaranın mesajı da kaydedilmeli,
    // yoksa telefonda hiçbir yerde kalmaz; yalnızca aktarılmıyor.
    if (store) Sms.storeIn(c, from, body, first.timestampMillis, sub)
    if (Blocked.isBlocked(c, from)) {
        Diag.log("sms", "engelli numaradan geldi, aktarılmadı")
        return
    }
    val slot = if (Sims.multi(c)) Sims.slotOfIntent(c, i) else -1
    Diag.log("sms", "geldi, ${m.size} parça" + if (slot >= 0) ", SIM ${slot + 1}" else "")
    val name = Contacts.name(c, from)
    Bus.push(c, msg("sms_in", "from" to from, "name" to name, "body" to body).sim(slot))
    Forward.onSms(c, from, name, body)
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        // Varsayılan SMS uygulamasıyken aynı mesaj SMS_DELIVER ile de geliyor;
        // ikisini de işlemek mesajı istemciye iki kez yollardı.
        if (Sms.isDefault(c)) return
        relaySms(c, i, store = false)
    }
}

/**
 * Yalnızca varsayılan SMS uygulamasına gelen yayın. Bu durumda sistem mesajı
 * kendisi kaydetmiyor; yazmazsak mesaj telefonda hiçbir yerde kalmaz.
 */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        relaySms(c, i, store = true)
    }
}

/**
 * Varsayılan SMS uygulaması olabilmek için MMS alıcısı beyan etmek zorunlu.
 * MMS indirme ve gösterme yok; gelen MMS bildirimi burada yutulur. Ayarlardaki
 * uyarı bunu kullanıcıya söylüyor.
 */
class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) = Unit
}

/**
 * "Mesajla reddet": çağrı ekranından hazır cevap gönderme. Varsayılan SMS
 * uygulamasının bu servisi sunması zorunlu.
 */
class RespondService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val to = i?.data?.schemeSpecificPart?.substringBefore('?').orEmpty()
        val body = i?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        if (to.isNotBlank() && body.isNotBlank()) runCatching {
            // Çağrı hangi hattan geldiyse cevap da oradan.
            val slot = if (Sims.multi(this)) Sims.callSlot else -1
            val sm = if (slot >= 0) Sims.smsManager(this, slot) else Sms.manager(this)
            sm.sendTextMessage(to, null, body, null, null)
            Sms.storeOut(this, to, body, Sims.list(this).firstOrNull { it.slot == slot }?.subId ?: -1)
            Diag.log("sms", "mesajla reddedildi")
            Bus.push(this, msg("sms_out", "to" to to, "body" to body).sim(slot))
        }
        stopSelf(id)
        return START_NOT_STICKY
    }
}

class CallReceiver : BroadcastReceiver() {

    /**
     * Android aynı çağrı durumunu iki kez yayınlıyor ve biri numarasız geliyor.
     * Eleme burada, kusurun doğduğu yerde yapılıyor: aksi halde kopya günlüğe
     * yazılıp her istemciye gidiyor ve her tüketici ayıklamayı baştan yazmak
     * zorunda kalıyordu.
     *
     * Durum sınıf düzeyinde, çünkü manifest'ten kayıtlı alıcı her yayında
     * yeniden yaratılıyor.
     */
    companion object {
        private var lastState = ""
        private var lastNum = ""
        private var lastAt = 0L
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val st = i.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val num = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: ""

        // Hat başına yayında abonelik var, Telecom'un genel yayınında yok; o
        // durumda hat dinleyicisinin son gördüğü yuva geçerli. Bkz. Sims.callSlot.
        val multi = Sims.multi(c)
        val slot = if (!multi) -1 else Sims.slotOfIntent(c, i).takeIf { it >= 0 } ?: Sims.callSlot

        val now = System.currentTimeMillis()
        val sameBurst = st == lastState && now - lastAt < 3000

        // Yeni duruma geçildiğinde önceki çağrının numarası taşınmamalı: aynı
        // kişi tekrar aradığında numaralı olay, numarasız olanın ardından
        // "aynı numara" görünüp kopya sanılıyor ve düşüyordu.
        if (!sameBurst) lastNum = ""

        // Kopya, aynı seri içinde yeni bilgi getirmeyen olaydır.
        val dup = sameBurst && (num.isBlank() || num == lastNum)
        lastState = st
        lastAt = now
        if (num.isNotBlank()) lastNum = num
        if (dup) return

        val state = when (st) {
            TelephonyManager.EXTRA_STATE_RINGING -> "RINGING"
            TelephonyManager.EXTRA_STATE_OFFHOOK -> "OFFHOOK"
            else -> "IDLE"
        }
        if (state == "IDLE") AudioHost.stop("görüşme bitti", call = true) else AudioHost.warm(c)
        Diag.log("çağrı", state + if (slot >= 0) " SIM ${slot + 1}" else "")
        Bus.push(
            c,
            msg(
                "call",
                "number" to num,
                "name" to Contacts.name(c, num),
                "state" to state
            ).sim(if (state == "IDLE") -1 else slot)
        )
    }
}

/**
 * İstemcideki çağrı bildiriminin butonları. Komutu sunucuya iletir;
 * işi yapan taraf SIM'in takılı olduğu telefondur.
 */
class CallActionReceiver : BroadcastReceiver() {
    companion object {
        const val ANSWER = "com.mtlive.mnotify.ANSWER"
        const val HANGUP = "com.mtlive.mnotify.HANGUP"
    }

    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            ANSWER -> ClientService.answer(c)
            HANGUP -> {
                // Çalarken kapatmak reddetmektir; cevapsız sayılmasın.
                Calls.rejectOpen()
                ClientService.send(msg("call_hangup"))
                Notif.clearCall(c)
            }
        }
    }
}

/**
 * Bildirimin içine yazılan hızlı cevabı alır ve sunucuya gönderilmek üzere
 * iletir. SMS'i asıl gönderen taraf SIM'in takılı olduğu telefon.
 */
class ReplyReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "com.mtlive.mnotify.REPLY"
        const val KEY = "reply_text"
        const val ADDR = "addr"
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != ACTION) return
        val text = RemoteInput.getResultsFromIntent(i)
            ?.getCharSequence(KEY)?.toString()?.trim().orEmpty()
        val addr = i.getStringExtra(ADDR).orEmpty()
        if (text.isBlank() || addr.isBlank()) return

        if (!ClientService.connected) {
            // Kuyruk yok: kullanıcı sessizce mesaj kaybettiğini sanmasın.
            Notif.alert(c, "Gönderilemedi", "Bağlantı yok: $addr")
            return
        }

        // Cevap konuşmanın son kullandığı hattan gider.
        val sim = if (ClientService.sims.size >= 2) Chats.get(Chats.key(addr))?.lastSim ?: -1 else -1
        ClientService.send(msg("send_sms", "to" to addr, "body" to text).sim(sim))
        // Cevap yazan mesajı görmüştür.
        ClientService.read(c, Chats.key(addr), keepNotif = true)
        // Sunucu sms_out ile geri bildirecek ama bildirimi hemen tazeliyoruz.
        Notif.chat(c, Chats.add(addr, "", text, true, System.currentTimeMillis(), sim))
    }
}

/**
 * Bildirimdeki "Okundu" düğmesi: konuşmayı okunmuş sayar ve bildirimi kaldırır.
 * SIM'li telefona da bildirilir; uygulama orada varsayılan SMS uygulamasıysa
 * mesajlar onun SMS veritabanında da okundu olur.
 */
class ReadReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "com.mtlive.mnotify.READ"
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != ACTION) return
        ClientService.read(c, Chats.key(i.getStringExtra(ReplyReceiver.ADDR).orEmpty()))
    }
}

/**
 * Bildirimdeki "Kopyala: 123456" düğmesi. Kod panoya gider, konuşma okunmuş
 * sayılır ve bildirim kalkar.
 */
class CopyReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "com.mtlive.mnotify.COPY"
        const val CODE = "code"
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != ACTION) return
        val code = i.getStringExtra(CODE).orEmpty()
        if (code.isBlank()) return
        val clip = ClipData.newPlainText("Doğrulama kodu", code)
        // Android 13+: pano önizlemesinde ve klavye önerisinde kod görünmesin.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        c.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
        // Android 13+ kopyalamayı kendisi gösteriyor; öncesinde iz yok.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(c, "Kod kopyalandı", Toast.LENGTH_SHORT).show()
        }
        val addr = i.getStringExtra(ReplyReceiver.ADDR).orEmpty()
        if (addr.isNotBlank()) ClientService.read(c, Chats.key(addr))
    }
}

/**
 * Açılış ve uygulama güncellemesi. Güncelleme süreci öldürüyor; yeni sürüm
 * kendiliğinden ayağa kalkmazsa diğer telefondan gönderilen güncellemeden
 * sonra köprü uygulama elle açılana kadar kopuk kalırdı.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Diag.log("süreç", "yayın: ${i.action?.substringAfterLast('.')}")
        when (Prefs.role(c)) {
            "server" -> c.startForegroundService(Intent(c, ServerService::class.java))
            "client" -> c.startForegroundService(Intent(c, ClientService::class.java))
        }
    }
}
