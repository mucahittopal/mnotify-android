package com.mtlive.mnotify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings

/**
 * "Telefonu bul": SIM'li telefon bir dakika boyunca alarm sesiyle, en yüksek
 * seste çalar ve titrer. Alarm akışı zil sessizdeyken de duyuluyor; ses düzeyi
 * çalma bitince eski haline döner. İkinci telefondan, SIM'li telefondaki
 * bildirimden ya da süre dolunca durur.
 */
object Ring {
    private const val RING_MS = 60_000L
    private val main = Handler(Looper.getMainLooper())

    private var player: MediaPlayer? = null
    private var vib: Vibrator? = null
    private var savedVol = -1
    private var app: Context? = null

    @Volatile
    var on = false
        private set

    private val stopper = Runnable { app?.let { stopNow(it) } }

    fun start(c: Context) = main.post { startNow(c.applicationContext) }

    fun stop(c: Context) = main.post { stopNow(c.applicationContext) }

    private fun startNow(c: Context) {
        app = c
        main.removeCallbacks(stopper)
        main.postDelayed(stopper, RING_MS)
        // Çalarken gelen ikinci istek yalnızca süreyi uzatır.
        if (on) return
        val am = c.getSystemService(AudioManager::class.java)
        runCatching {
            savedVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        }
        player = sounds().firstNotNullOfOrNull { uri -> play(c, uri) }
        if (player == null) Diag.log("bul", "çalınacak ses bulunamadı, yalnızca titreşim")
        vib = c.getSystemService(Vibrator::class.java)?.also {
            runCatching { it.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 900, 500), 0)) }
        }
        on = true
        Notif.ringing(c)
        Diag.log("bul", "çalıyor")
        Bus.volatilePush(msg("ring_state", "on" to true))
    }

    /** Alarm sesi seçilmemiş telefonlar var; sırayla zil ve bildirim sesi. */
    private fun sounds(): List<Uri> = listOfNotNull(
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
        Settings.System.DEFAULT_RINGTONE_URI,
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
    )

    private fun play(c: Context, uri: Uri): MediaPlayer? = runCatching {
        MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            setDataSource(c, uri)
            isLooping = true
            prepare()
            start()
        }
    }.getOrNull()

    private fun stopNow(c: Context) {
        main.removeCallbacks(stopper)
        if (!on) return
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        runCatching { vib?.cancel() }
        vib = null
        if (savedVol >= 0) runCatching {
            c.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_ALARM, savedVol, 0)
        }
        savedVol = -1
        on = false
        Notif.cancel(c, Notif.ID_RING)
        Diag.log("bul", "durdu")
        Bus.volatilePush(msg("ring_state", "on" to false))
    }
}

/** SIM'li telefondaki "Telefon çalıyor" bildiriminin Durdur düğmesi. */
class RingStopReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Ring.stop(c)
    }
}
