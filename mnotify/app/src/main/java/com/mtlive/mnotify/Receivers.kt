package com.mtlive.mnotify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.TelephonyManager
import androidx.core.app.RemoteInput

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val m = Telephony.Sms.Intents.getMessagesFromIntent(i) ?: return
        val from = m.firstOrNull()?.originatingAddress ?: return
        Bus.push(
            c,
            msg(
                "sms_in",
                "from" to from,
                "name" to Contacts.name(c, from),
                "body" to m.joinToString("") { it.messageBody ?: "" }
            )
        )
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

        Bus.push(
            c,
            msg(
                "call",
                "number" to num,
                "name" to Contacts.name(c, num),
                "state" to when (st) {
                    TelephonyManager.EXTRA_STATE_RINGING -> "RINGING"
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> "OFFHOOK"
                    else -> "IDLE"
                }
            )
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

        ClientService.send(msg("send_sms", "to" to addr, "body" to text))
        // Cevap yazan mesajı görmüştür.
        Chats.markRead(Chats.key(addr))
        // Sunucu sms_out ile geri bildirecek ama bildirimi hemen tazeliyoruz.
        Notif.chat(c, Chats.add(addr, "", text, true, System.currentTimeMillis()))
    }
}

/**
 * Bildirimdeki "Okundu" düğmesi: konuşmayı okunmuş sayar ve bildirimi kaldırır.
 * Yalnızca bu telefondaki durum; SIM'li telefonun SMS veritabanına dokunmak
 * varsayılan SMS uygulaması olmayı gerektiriyor.
 */
class ReadReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "com.mtlive.mnotify.READ"
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != ACTION) return
        val key = Chats.key(i.getStringExtra(ReplyReceiver.ADDR).orEmpty())
        Chats.markRead(key)
        Notif.clearChat(c, key)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (Prefs.role(c)) {
            "server" -> c.startForegroundService(Intent(c, ServerService::class.java))
            "client" -> c.startForegroundService(Intent(c, ClientService::class.java))
        }
    }
}
