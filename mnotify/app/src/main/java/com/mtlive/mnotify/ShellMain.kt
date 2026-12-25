package com.mtlive.mnotify

import android.os.Build
import android.os.IBinder
import android.os.Process

/**
 * Shell kullanıcısı olarak çalışan kod. Uygulama içinden değil, adb
 * bağlantısından başlatılıyor:
 *
 *   CLASSPATH=<apk> app_process /system/bin com.mtlive.mnotify.ShellMain probe
 *
 * Bu süreçte Context yok, uygulama sınıfları yok; yalnızca APK'daki kod ve
 * shell'in izinleri var. Gizli API'lere yansımayla erişiliyor (app_process
 * süreçlerinde gizli API engeli yok). Çağrı sesi köprüsü bir gün bu yoldan
 * çalışacak; şimdilik yalnızca yeteneği ölçüyor. Bkz. docs/cagri-sesi.md.
 */
object ShellMain {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args.firstOrNull()) {
            "probe" -> probe()
            else -> println("kullanım: probe")
        }
    }

    private fun probe() {
        val uid = Process.myUid()
        println("kullanıcı: uid $uid" + if (uid == 2000) " (shell)" else "")
        println("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
        for (p in listOf("CALL_AUDIO_INTERCEPTION", "CAPTURE_AUDIO_OUTPUT", "MODIFY_PHONE_STATE", "MODIFY_AUDIO_ROUTING")) {
            println("izin $p: " + when (hasPermission("android.permission.$p")) {
                true -> "var"
                false -> "yok"
                null -> "sorulamadı"
            })
        }
        println("çağrı sesi yakalanabilir: " + callAudio())
    }

    /** IActivityManager.checkPermission(izin, pid, uid): bu sürecin (shell) izni. */
    private fun hasPermission(perm: String): Boolean? = runCatching {
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
        val r = am.javaClass.getMethod("checkPermission", String::class.java, Int::class.java, Int::class.java)
            .invoke(am, perm, Process.myPid(), Process.myUid()) as Int
        r == 0
    }.getOrNull()

    /**
     * AudioManager.isPstnCallAudioInterceptable() (Android 13, gizli): ses
     * donanımı çağrı sesini dışarı verebiliyor ve içeri alabiliyor mu.
     * Uygulamadan sorulamıyor (CALL_AUDIO_INTERCEPTION ister); shell sorabiliyor.
     */
    private fun callAudio(): String {
        if (Build.VERSION.SDK_INT < 33) return "hayır (Android 13 gerekiyor, bu ${Build.VERSION.SDK_INT})"
        return runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, "audio") as IBinder
            val svc = Class.forName("android.media.IAudioService\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            val r = svc.javaClass.getMethod("isPstnCallAudioInterceptable").invoke(svc) as Boolean
            if (r) "evet" else "hayır (ses donanımı izin vermiyor)"
        }.getOrElse { "sorulamadı: ${(it.cause ?: it).javaClass.simpleName}" }
    }
}
