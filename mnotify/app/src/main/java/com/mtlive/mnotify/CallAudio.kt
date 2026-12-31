package com.mtlive.mnotify

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.telephony.TelephonyManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/*
 * Görüşme sesini ikinci telefona taşıyan köprü (deneysel, SIM'li telefonda
 * Android 13+).
 *
 *   çağrı <-> ShellAudio (shell) <-> AudioHost <-> bağlantı <-> CallAudioService
 *
 * Ses ayrı bir soket açmadan mevcut, kimliği doğrulanmış bağlantıdan gidiyor:
 * 40 ms'lik ADPCM paketleri, AES-GCM ile şifreli, "af" iletisi içinde (iki yön
 * toplam ~25 KB/sn; Bluetooth'a da sığıyor). Bkz. AudioCodec.kt, docs/cagri-sesi.md.
 *
 * İletiler: audio_start (salt, test), audio_state (s: starting/on/off, salt,
 * why), af (d), audio_stop.
 */

/** SIM'li telefon tarafı: shell yardımcısını başlatır, sesi istemciyle değiş tokuş eder. */
object AudioHost {
    /** Bağlantı takılırsa en çok bu kadar paket bekler (200 ms), eskisi atılır. */
    private const val QUEUE = 5
    private const val TEST_MS = 60_000L

    private class Session(val peer: Bus.Peer, val test: Boolean, val seal: AudioSeal) {
        @Volatile
        var stream: AdbStream? = null

        @Volatile
        var alive = true
        val up = ArrayBlockingQueue<ByteArray>(QUEUE * 2)
        val down = ArrayBlockingQueue<ByteArray>(QUEUE)
        val started = SystemClock.elapsedRealtime()
        var frames = 0
        var lost = 0
    }

    @Volatile
    private var cur: Session? = null

    fun enabled(c: Context) = Build.VERSION.SDK_INT >= 33 && Prefs.callAudio(c)

    @Volatile
    private var warming = false

    /**
     * Shell bağlantısını önceden kur: çağrı cevaplanınca keşif için saniyeler
     * geçmesin. Soru açmaz; olmazsa ses istenince yeniden denenir.
     */
    fun warm(c: Context) {
        if (!enabled(c) || Adb.connected || warming) return
        warming = true
        val app = c.applicationContext
        thread(name = "ses-hazirlik", isDaemon = true) {
            try {
                Adb.get(app).ensure()
            } catch (e: Throwable) {
                Diag.throttled("ses-warm", "ses", "shell hazırlığı olmadı: ${e.javaClass.simpleName}")
            } finally {
                warming = false
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun inCall(c: Context) = runCatching {
        c.getSystemService(TelephonyManager::class.java).callState != TelephonyManager.CALL_STATE_IDLE
    }.getOrDefault(true)

    fun start(c: Context, peer: Bus.Peer, kind: String, o: JSONObject) {
        val test = o.optBoolean("test")
        val salt = o.optString("salt")
        val why = when {
            Build.VERSION.SDK_INT < 33 -> "SIM'li telefonda Android 13 gerekiyor"
            !Prefs.callAudio(c) -> "SIM'li telefonda çağrı sesi köprüsü kapalı"
            kind == "ble" -> "Bluetooth LE bağlantısı ses için yavaş"
            salt.length < 16 -> "istek eksik"
            !test && !inCall(c) -> "süren görüşme yok"
            cur?.let { it.alive && it.peer !== peer && it.peer.device != peer.device } == true -> "ses şu an başka bir telefonda"
            else -> null
        }
        if (why != null) {
            Diag.log("ses", "reddedildi: $why")
            Bus.to(peer, msg("audio_state", "s" to "off", "why" to why))
            return
        }
        cur?.let { finish(it, "yeni istek", tell = false) }
        val mine = Auth.nonce()
        val s = Session(peer, test, AudioSeal(Prefs.key(c), salt, mine, server = true))
        cur = s
        Bus.to(peer, msg("audio_state", "s" to "starting", "salt" to mine))
        val app = c.applicationContext
        thread(name = "ses") { run(app, s) }
    }

    fun onFrame(peer: Bus.Peer, o: JSONObject) {
        val s = cur?.takeIf { it.peer === peer && it.alive } ?: return
        val pcm = s.seal.open(o.optString("d"))?.let { Adpcm.decode(it) } ?: return
        val b = AudioFmt.bytes(pcm)
        if (b.size <= AudioFmt.PACKET * 2) push(s.up, b)
    }

    private fun push(q: ArrayBlockingQueue<ByteArray>, b: ByteArray): Boolean {
        var clean = true
        while (!q.offer(b)) {
            q.poll()
            clean = false
        }
        return clean
    }

    /** [call]: görüşme bitti; çağrısız test sürsün. */
    fun stop(why: String, peer: Bus.Peer? = null, call: Boolean = false) {
        val s = cur ?: return
        if (peer != null && s.peer !== peer || call && s.test) return
        thread(name = "ses-kapat") { finish(s, why) }
    }

    fun peerGone(peer: Bus.Peer) {
        cur?.takeIf { it.peer === peer }?.let { finish(it, "ikinci telefon koptu", tell = false) }
    }

    private fun finish(s: Session, why: String, tell: Boolean = true) {
        synchronized(s) {
            if (!s.alive) return
            s.alive = false
        }
        if (cur === s) cur = null
        // Akış kapanınca yardımcının stdin'i biter; susturmayı geri alıp çıkar.
        runCatching { s.stream?.close() }
        val sec = (SystemClock.elapsedRealtime() - s.started) / 1000
        Diag.log("ses", "kapandı: $why, $sec sn, ${s.frames} paket, ${s.lost} atlandı")
        if (tell) Bus.to(s.peer, msg("audio_state", "s" to "off", "why" to why))
    }

    private fun run(c: Context, s: Session) {
        try {
            val adb = Adb.get(c)
            if (!adb.ensure()) return finish(s, "SIM'li telefonda shell bağlantısı yok (kablosuz hata ayıklama açık mı?)")
            val args = listOfNotNull("audio", "test".takeIf { s.test }, "quiet".takeIf { Prefs.callQuiet(c) })
            val stream = adb.open(
                // Akış kapanınca adbd sürece sinyal yolluyor; yok sayılmazsa yardımcı
                // susturmayı geri alamadan ölüyor, telefonun sesi kısık kalıyordu.
                "trap '' HUP PIPE; CLASSPATH=${c.applicationInfo.sourceDir} exec app_process /system/bin " +
                        "${ShellMain::class.java.name} ${args.joinToString(" ")} 2>/dev/null"
            )
            s.stream = stream
            // Beklerken vazgeçildiyse yardımcı açık kalmasın.
            if (!s.alive) {
                runCatching { stream.close() }
                return
            }
            thread(name = "ses-giden") { upLoop(s, stream) }
            thread(name = "ses-gelen") { downLoop(s) }
            readLoop(s, stream)
        } catch (e: Throwable) {
            if (s.alive) Diag.err("ses", "köprü", e)
            finish(s, "SIM'li telefonda ses süreci durdu")
        }
    }

    private fun readLoop(s: Session, stream: AdbStream) {
        val input = stream.openInputStream().buffered(4096)
        val enc = Adpcm()
        val packet = ShortArray(AudioFmt.PACKET)
        var n = 0
        while (s.alive) {
            val (type, data) = Pipe.read(input) ?: break
            when (type) {
                Pipe.DOWN -> for (v in AudioFmt.shorts(data)) {
                    packet[n++] = v
                    if (n == packet.size) {
                        n = 0
                        s.frames++
                        if (!push(s.down, enc.encode(packet))) s.lost++
                    }
                }

                Pipe.LOG -> Diag.log("ses", String(data))
                Pipe.STATE -> {
                    val o = JSONObject(String(data))
                    if (o.optString("s") == "off") {
                        return finish(s, o.optString("why").ifBlank { "ses süreci kapandı" })
                    }
                    Diag.log("ses", "açık: yakalama=${o.optString("cap")} verme=${o.optString("inj")} susturma=${o.optString("quiet")}")
                    Bus.to(
                        s.peer, msg(
                            "audio_state", "s" to "on", "test" to s.test,
                            // Tek yönlü açıldıysa ikinci telefon bunu söylesin.
                            "cap" to o.has("cap"), "inj" to (if (o.has("inj")) true else null)
                        )
                    )
                }
            }
            if (s.test && SystemClock.elapsedRealtime() - s.started > TEST_MS) return finish(s, "test süresi doldu")
        }
        finish(s, "ses süreci kapandı")
    }

    private fun downLoop(s: Session) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        while (s.alive) {
            val b = s.down.poll(500, TimeUnit.MILLISECONDS) ?: continue
            val o = JSONObject().put("t", "af").put("d", s.seal.seal(b))
            if (!runCatching { s.peer.write(o.toString()) }.getOrDefault(false)) return finish(s, "bağlantı koptu", tell = false)
        }
    }

    private fun upLoop(s: Session, stream: AdbStream) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        try {
            val o = stream.openOutputStream()
            while (s.alive) Pipe.write(o, Pipe.UP, s.up.poll(500, TimeUnit.MILLISECONDS) ?: continue)
        } catch (e: Exception) {
            // Okuma döngüsü kapanış sebebini zaten biliyor.
        }
    }
}

/**
 * İkinci telefon tarafı: mikrofonu ve hoparlörü yürüten ön plan servisi.
 * Android arka planda mikrofona izin vermiyor; servis yalnızca
 * [AudioCallActivity] görünürken başlatılıyor, sonra ekran kapansa da sürüyor.
 */
class CallAudioService : Service() {
    companion object {
        private const val RECONNECT_MS = 20_000L
        private const val START_MS = 45_000L
        private const val TEST = "test"

        @Volatile
        private var self: CallAudioService? = null

        /** Servis istendi ya da çalışıyor. */
        @Volatile
        var active = false
            private set

        @Volatile
        var on = false
            private set

        /** Ekrandaki durum satırı; kapanınca sebep burada kalır. */
        @Volatile
        var status = ""
            private set

        @Volatile
        var muted = false

        @Volatile
        var speaker = false
            private set

        @Volatile
        var onSince = 0L
            private set

        fun start(c: Context, test: Boolean) {
            if (active) return
            active = true
            on = false
            onSince = 0L
            muted = false
            speaker = false
            status = "Bağlanıyor"
            try {
                c.startForegroundService(Intent(c, CallAudioService::class.java).putExtra(TEST, test))
            } catch (e: Exception) {
                active = false
                status = "Başlatılamadı: ${e.javaClass.simpleName}"
            }
        }

        fun stop(why: String) {
            val s = self
            if (s == null) active = false else s.main.post { s.finish(why, tell = true) }
        }

        fun toggleSpeaker() {
            speaker = !speaker
            self?.let { s -> s.main.post { s.route() } }
        }

        fun onState(o: JSONObject) {
            self?.let { s -> s.main.post { s.state(o) } }
        }

        fun onFrame(o: JSONObject) {
            self?.frame(o)
        }

        fun onCallEnded() {
            self?.let { s -> s.main.post { if (!s.test) s.finish("Görüşme bitti", tell = true) } }
        }

        fun onConnected(kind: String) {
            self?.let { s -> s.main.post { s.ask() } }
        }

        fun onDisconnected() {
            self?.let { s -> s.main.post { s.lost() } }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var am: AudioManager
    private var test = false
    private var salt = ""
    private var wake: PowerManager.WakeLock? = null
    private var focus: AudioFocusRequest? = null

    @Volatile
    private var seal: AudioSeal? = null

    @Volatile
    private var running = false
    private var done = false
    private val jitter = JitterBuffer(target = AudioFmt.RATE * 100 / 1000, max = AudioFmt.RATE * 500 / 1000)

    private val timeout = Runnable { finish("SIM'li telefon cevap vermedi", tell = true) }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        am = getSystemService(AudioManager::class.java)
        self = this
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                startForeground(Notif.ID_AUDIO, Notif.audio(this, status), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(Notif.ID_AUDIO, Notif.audio(this, status))
        } catch (e: Exception) {
            // Android 14+: mikrofon izni yoksa ya da ekran görünmüyorsa reddediyor.
            Diag.err("ses", "servis", e)
            finish("Mikrofon servisi başlatılamadı", tell = false)
            return START_NOT_STICKY
        }
        test = i?.getBooleanExtra(TEST, false) == true
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mn:ses").apply { acquire(4 * 60 * 60_000L) }
        ask()
        return START_NOT_STICKY
    }

    /** Sesi iste; yeniden bağlanınca da. Her istekte yeni tuz, yani yeni şifre anahtarı. */
    private fun ask() {
        if (done) return
        seal = null
        salt = Auth.nonce()
        main.removeCallbacks(timeout)
        if (ClientService.send(msg("audio_start", "salt" to salt, "test" to test))) {
            set("SIM'li telefondan ses isteniyor")
            main.postDelayed(timeout, START_MS)
        } else lost()
    }

    private fun lost() {
        if (done) return
        seal = null
        on = false
        set("Bağlantı koptu, yeniden bağlanıyor")
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, RECONNECT_MS)
    }

    private fun set(s: String) {
        status = s
        getSystemService(android.app.NotificationManager::class.java).notify(Notif.ID_AUDIO, Notif.audio(this, s))
    }

    private fun state(o: JSONObject) {
        if (done) return
        when (o.optString("s")) {
            "starting" -> seal = AudioSeal(Prefs.key(this), salt, o.optString("salt"), server = false)
            "on" -> {
                if (seal == null) return
                main.removeCallbacks(timeout)
                if (!running) begin()
                if (onSince == 0L) onSince = SystemClock.elapsedRealtime()
                on = true
                set(
                    when {
                        test -> "Test: konuş, sesin 1 saniye sonra gelir"
                        !o.optBoolean("inj") -> "Yalnızca dinleme: karşı taraf seni SIM'li telefondan duyar"
                        !o.optBoolean("cap") -> "Karşı tarafın sesi alınamıyor"
                        else -> "Ses bu telefonda"
                    }
                )
            }

            "off" -> finish(o.optString("why").ifBlank { "Kapandı" }.replaceFirstChar { it.titlecase(Locale("tr")) }, tell = false)
        }
    }

    private fun frame(o: JSONObject) {
        val pcm = seal?.open(o.optString("d"))?.let { Adpcm.decode(it) } ?: return
        jitter.offer(pcm)
    }

    private fun begin() {
        running = true
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attrs).build()
            .also { am.requestAudioFocus(it) }
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        route()
        thread(name = "ses-cal") { guard("çalma") { play(attrs) } }
        thread(name = "ses-mik") { guard("mikrofon") { mic() } }
    }

    private fun guard(what: String, work: () -> Unit) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            work()
        } catch (e: Exception) {
            if (!running) return
            Diag.err("ses", what, e)
            main.post { finish("Ses açılamadı ($what)", tell = true) }
        }
    }

    /** Hoparlör kapalıyken: bağlı kulaklık varsa o, yoksa ahize. */
    @Suppress("DEPRECATION")
    private fun route() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            am.isSpeakerphoneOn = speaker
            return
        }
        val all = am.availableCommunicationDevices
        val want = if (speaker) listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) else listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        )
        val dev = want.firstNotNullOfOrNull { t -> all.firstOrNull { it.type == t } }
        if (dev != null) runCatching { am.setCommunicationDevice(dev) } else am.clearCommunicationDevice()
    }

    private fun play(attrs: AudioAttributes) {
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(AudioFmt.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val min = AudioTrack.getMinBufferSize(AudioFmt.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(fmt)
            .setBufferSizeInBytes(maxOf(min, AudioFmt.PACKET * 2)).setTransferMode(AudioTrack.MODE_STREAM).build()
        try {
            t.play()
            val f = ShortArray(AudioFmt.FRAME)
            while (running) {
                jitter.poll(f)
                if (t.write(f, 0, f.size, AudioTrack.WRITE_BLOCKING) < 0) error("yazma")
            }
        } finally {
            t.release()
        }
    }

    @SuppressLint("MissingPermission")
    private fun mic() {
        val min = AudioRecord.getMinBufferSize(AudioFmt.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, AudioFmt.RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, AudioFmt.PACKET * 4)
        )
        val aec = if (AcousticEchoCanceler.isAvailable())
            runCatching { AcousticEchoCanceler.create(r.audioSessionId)?.apply { enabled = true } }.getOrNull() else null
        try {
            r.startRecording()
            val p = ShortArray(AudioFmt.PACKET)
            var enc = Adpcm()
            var at = 0
            while (running) {
                val n = r.read(p, at, p.size - at)
                if (n < 0) error("okuma $n")
                at += n
                if (at < p.size) continue
                at = 0
                val s = seal ?: continue
                // Sessizde de paket gidiyor (sıfır): karşı uçtaki tampon boşalıp takılmasın.
                if (muted) {
                    p.fill(0)
                    enc = Adpcm()
                }
                if (on) ClientService.sendNow(JSONObject().put("t", "af").put("d", s.seal(enc.encode(p))))
            }
        } finally {
            aec?.release()
            r.release()
        }
    }

    private fun finish(why: String, tell: Boolean) {
        if (done) return
        done = true
        main.removeCallbacks(timeout)
        if (tell) ClientService.send(msg("audio_stop"))
        Diag.log("ses", "kapandı: $why; tampon ${jitter.underruns} kez boşaldı, ${jitter.dropped * 1000 / AudioFmt.RATE} ms atlandı")
        running = false
        on = false
        active = false
        status = why
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        if (!done) {
            on = false
            active = false
            status = "Kapandı"
            ClientService.send(msg("audio_stop"))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice()
        else @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = false }
        am.mode = AudioManager.MODE_NORMAL
        focus?.let { am.abandonAudioFocusRequest(it) }
        wake?.takeIf { it.isHeld }?.release()
        if (self === this) self = null
        super.onDestroy()
    }
}

/** Ses bu telefondayken görüşme ekranı; "Yanıtla" ve "Köprüyü test et" de buraya gelir. */
class AudioCallActivity : ComponentActivity() {
    companion object {
        private const val ANSWER = "answer"
        private const val TEST = "test"

        fun intent(c: Context, answer: Boolean = false, test: Boolean = false): Intent =
            Intent(c, AudioCallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(ANSWER, answer).putExtra(TEST, test)
    }

    private var test by mutableStateOf(false)
    private var denied by mutableStateOf(false)

    private val perm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        denied = !ok
        if (ok) CallAudioService.start(this, test)
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        test = intent.getBooleanExtra(TEST, false)
        // Ekran döndüğünde çağrı ikinci kez cevaplanmasın, kapanan ses yeniden başlamasın.
        if (b == null) handle(intent)
        setContent { MNotifyTheme { Surface(Modifier.fillMaxSize()) { Body() } } }
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        setIntent(i)
        handle(i)
    }

    private fun handle(i: Intent) {
        if (!CallAudioService.active) test = i.getBooleanExtra(TEST, false)
        // İzin sorusu beklenirken çağrı düşmesin: önce cevapla.
        if (i.getBooleanExtra(ANSWER, false) && Calls.ringing()) ClientService.answer(this)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            CallAudioService.start(this, test)
        else perm.launch(Manifest.permission.RECORD_AUDIO)
    }

    @androidx.compose.runtime.Composable
    private fun Body() {
        var status by remember { mutableStateOf(CallAudioService.status) }
        var active by remember { mutableStateOf(CallAudioService.active) }
        var muted by remember { mutableStateOf(CallAudioService.muted) }
        var speaker by remember { mutableStateOf(CallAudioService.speaker) }
        var clock by remember { mutableStateOf("") }
        var who by remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            var was = false
            while (true) {
                status = CallAudioService.status
                active = CallAudioService.active
                muted = CallAudioService.muted
                speaker = CallAudioService.speaker
                Calls.openTitle().takeIf { it.isNotBlank() }?.let { who = it }
                clock = CallAudioService.onSince.takeIf { it > 0 && active }?.let {
                    val s = (SystemClock.elapsedRealtime() - it) / 1000
                    String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60)
                }.orEmpty()
                // Görüşme normal bittiyse ekran kendiliğinden kapansın; hata okunabilsin.
                if (was && !active && status.startsWith("Görüşme bitti")) {
                    delay(1200)
                    finish()
                }
                was = was || active
                delay(300)
            }
        }
        Column(
            Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 64.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    if (test) "SES TESTİ" else "GÖRÜŞME",
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary
                )
                Text(
                    if (test) "Köprü testi" else who.ifBlank { "Bilinmeyen" },
                    style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center
                )
                if (clock.isNotBlank()) Text(clock, style = MaterialTheme.typography.titleLarge)
                Text(
                    if (denied) "Mikrofon izni olmadan ses buraya alınamaz. Görüşme SIM'li telefonda sürüyor." else status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (active) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilterChip(muted, { CallAudioService.muted = !muted; muted = !muted }, { Text("Mikrofon kapalı") })
                    FilterChip(speaker, { CallAudioService.toggleSpeaker(); speaker = !speaker }, { Text("Hoparlör") })
                }
                if (active && !test) OutlinedButton(
                    { CallAudioService.stop("Ses SIM'li telefona bırakıldı") }, Modifier.fillMaxWidth().height(52.dp)
                ) { Text("Sesi SIM'li telefona bırak") }
                Button(
                    {
                        if (active) CallAudioService.stop(if (test) "Test bitti" else "Görüşme bitti")
                        if (!test && Calls.isOpen()) ClientService.send(msg("call_hangup"))
                        finish()
                    },
                    Modifier.fillMaxWidth().height(56.dp),
                    colors = if (test) ButtonDefaults.buttonColors()
                    else ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text(if (test) "Kapat" else if (Calls.isOpen()) "Görüşmeyi bitir" else "Kapat") }
            }
        }
    }
}
