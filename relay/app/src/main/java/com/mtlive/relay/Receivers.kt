package com.mtlive.relay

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
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val st = i.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val num = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: ""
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
 * Istemcideki cagri bildiriminin butonlari. Komutu sunucuya iletir;
 * isi yapan taraf SIM'in takili oldugu telefondur.
 */
class CallActionReceiver : BroadcastReceiver() {
    companion object {
        const val ANSWER = "com.mtlive.relay.ANSWER"
        const val HANGUP = "com.mtlive.relay.HANGUP"
    }

    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            ANSWER -> ClientService.send(msg("call_answer"))
            HANGUP -> {
                ClientService.send(msg("call_hangup"))
                Notif.clearCall(c)
            }
        }
    }
}

/**
 * Bildirimin icine yazilan hizli cevabi alir ve sunucuya gonderilmek uzere
 * iletir. SMS'i asil gonderen taraf SIM'in takili oldugu telefon.
 */
class ReplyReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "com.mtlive.relay.REPLY"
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
            // Kuyruk yok: kullanici sessizce mesaj kaybettigini sanmasin.
            Notif.alert(c, "Gonderilemedi", "Baglanti yok: $addr")
            return
        }

        ClientService.send(msg("send_sms", "to" to addr, "body" to text))
        // Sunucu sms_out ile geri bildirecek ama bildirimi hemen tazeliyoruz.
        Notif.chat(c, Chats.add(addr, "", text, true, System.currentTimeMillis()))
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
