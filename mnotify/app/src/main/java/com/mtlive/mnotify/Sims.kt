package com.mtlive.mnotify

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.SmsManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject

/** [slot] 0'dan başlayan SIM yuvası; arayüzde "SIM 1" diye gösterilir. */
data class SimInfo(val slot: Int, val subId: Int, val label: String)

/**
 * SIM'li telefondaki hatlar. Çift SIM'de olaylar hangi hatta geldiğini taşıyor,
 * istemci mesajı ve aramayı hangi hattan yapacağını seçebiliyor. Tek SIM'de
 * hiçbir olaya hat bilgisi eklenmiyor, istemci de seçici göstermiyor.
 *
 * Hepsi READ_PHONE_STATE ile; izin yoksa liste boş döner ve her şey tek SIM
 * gibi davranır.
 */
object Sims {

    @SuppressLint("MissingPermission")
    fun list(c: Context): List<SimInfo> = try {
        c.getSystemService(SubscriptionManager::class.java)
            ?.activeSubscriptionInfoList.orEmpty()
            .filter { it.simSlotIndex >= 0 }
            .sortedBy { it.simSlotIndex }
            .map { SimInfo(it.simSlotIndex, it.subscriptionId, label(it)) }
    } catch (e: Exception) {
        emptyList()
    }

    /** Kullanıcının verdiği hat adı, yoksa operatör, o da yoksa yuva numarası. */
    private fun label(i: SubscriptionInfo): String =
        i.displayName?.toString()?.takeIf { it.isNotBlank() }
            ?: i.carrierName?.toString()?.takeIf { it.isNotBlank() }
            ?: "SIM ${i.simSlotIndex + 1}"

    fun multi(c: Context): Boolean = list(c).size >= 2

    /** İstemciye giden "sims" mesajının içeriği. */
    fun json(c: Context): JSONArray {
        val a = JSONArray()
        list(c).forEach { a.put(JSONObject().put("slot", it.slot).put("label", it.label)) }
        return a
    }

    fun slotOfSub(c: Context, sub: Int): Int =
        if (sub < 0) -1 else list(c).firstOrNull { it.subId == sub }?.slot ?: -1

    /**
     * Gelen SMS'in hattı. Telefon uygulaması niyete abonelik numarasını koyuyor;
     * bazı üreticiler yalnızca yuvayı koyuyor.
     */
    fun slotOfIntent(c: Context, i: Intent): Int {
        val sub = i.getIntExtra(
            SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, i.getIntExtra("subscription", -1)
        )
        slotOfSub(c, sub).takeIf { it >= 0 }?.let { return it }
        return i.getIntExtra("android.telephony.extra.SLOT_INDEX", i.getIntExtra("slot", -1))
    }

    @Suppress("DEPRECATION")
    fun smsManager(c: Context, slot: Int): SmsManager {
        val sub = list(c).firstOrNull { it.slot == slot }?.subId ?: return Sms.manager(c)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            c.getSystemService(SmsManager::class.java).createForSubscriptionId(sub)
        else SmsManager.getSmsManagerForSubscriptionId(sub)
    }

    /**
     * SIM'lerin arama hesapları ve yuvaları.
     *
     * Android 11 ve sonrasında hesaptan aboneliğe doğrudan yol var. Android
     * 10'da yok: hesabın kimliği ICCID ve ICCID'yi okumak ayrıcalıklı izin
     * istiyor. Orada telefon uygulamasının SIM hesaplarını yuva sırasıyla
     * kaydetmesine güveniliyor; sayılar tutmazsa eşleme yapılmıyor.
     */
    @SuppressLint("MissingPermission")
    private fun accounts(c: Context): List<Pair<PhoneAccountHandle, Int>> {
        val sims = list(c)
        if (sims.isEmpty()) return emptyList()
        val tm = c.getSystemService(TelecomManager::class.java) ?: return emptyList()
        val handles = try {
            tm.callCapablePhoneAccounts.orEmpty()
        } catch (e: Exception) {
            return emptyList()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val tel = c.getSystemService(TelephonyManager::class.java) ?: return emptyList()
            return handles.mapNotNull { h ->
                val sub = runCatching { tel.getSubscriptionId(h) }.getOrDefault(-1)
                sims.firstOrNull { it.subId == sub }?.let { h to it.slot }
            }
        }
        val simHandles = handles.filter { h ->
            runCatching {
                tm.getPhoneAccount(h)?.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
            }.getOrNull() == true
        }
        if (simHandles.size != sims.size) return emptyList()
        return simHandles.mapIndexed { i, h -> h to sims[i].slot }
    }

    /** Bu yuvadan arama yapmak için hesap; bulunamazsa null (telefon kendi seçer). */
    fun account(c: Context, slot: Int): PhoneAccountHandle? =
        accounts(c).firstOrNull { it.second == slot }?.first

    /** Çağrı kaydındaki PHONE_ACCOUNT_ID değerinin yuvası; bilinmiyorsa -1. */
    fun slotOfAccountId(c: Context, id: String?): Int {
        if (id.isNullOrBlank()) return -1
        return accounts(c).firstOrNull { it.first.id == id }?.second ?: -1
    }

    // ---------------------------------------------------- çağrının hattı

    /**
     * Çalan ya da süren çağrının yuvası; [watch] dinleyicileri yazar.
     *
     * Genel PHONE_STATE yayını hangi hatta olduğunu taşımıyor: o yayın tüm
     * hatlar adına Telecom'dan çıkıyor. Hat başına çağrı durumu dinleyicisi
     * taşıyor ve aynı çağrı için yayından önce çalışıyor.
     */
    @Volatile
    var callSlot = -1
        private set

    private val watchers = ArrayList<() -> Unit>()

    /**
     * Her hat için çağrı durumu dinleyicisi kurar; tek SIM'de kurmaz.
     * Ana thread'de çağrılmalı: Android 11 ve öncesinde PhoneStateListener
     * oluşturulduğu thread'in Looper'ını kullanıyor.
     */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun watch(c: Context) {
        unwatch()
        val sims = list(c)
        if (sims.size < 2) {
            callSlot = -1
            return
        }
        val base = c.getSystemService(TelephonyManager::class.java) ?: return
        for (s in sims) {
            val tm = base.createForSubscriptionId(s.subId)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                        override fun onCallStateChanged(state: Int) = note(s.slot, state)
                    }
                    tm.registerTelephonyCallback(c.mainExecutor, cb)
                    watchers += { tm.unregisterTelephonyCallback(cb) }
                } else {
                    @Suppress("DEPRECATION")
                    val l = object : PhoneStateListener() {
                        @Deprecated("Android 12'de TelephonyCallback'e taşındı")
                        override fun onCallStateChanged(state: Int, phoneNumber: String?) =
                            note(s.slot, state)
                    }
                    @Suppress("DEPRECATION")
                    tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
                    @Suppress("DEPRECATION")
                    watchers += { tm.listen(l, PhoneStateListener.LISTEN_NONE) }
                }
            } catch (e: Exception) {
                Diag.err("sim", "hat dinleyicisi kurulamadı", e)
            }
        }
        Diag.log("sim", "${sims.size} hat dinleniyor")
    }

    private fun note(slot: Int, state: Int) {
        if (state != TelephonyManager.CALL_STATE_IDLE) callSlot = slot
    }

    @Synchronized
    fun unwatch() {
        watchers.forEach { runCatching { it() } }
        watchers.clear()
    }
}
