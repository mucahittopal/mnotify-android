package com.mtlive.mnotify

import android.annotation.SuppressLint
import android.app.Application
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Looper
import android.os.Process
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.PrintStream
import kotlin.concurrent.thread

/**
 * Çağrı sesi köprüsünün SIM'li telefondaki ucu. Shell kullanıcısı olarak
 * çalışır (ShellMain audio): karşı tarafın sesini çağrıdan alır, ikinci
 * telefonun mikrofonundan geleni çağrıya verir. MNotify süreciyle stdin ve
 * stdout üzerinden konuşur ([Pipe]); ayrı bir soket açmıyor, yani telefondaki
 * başka bir uygulama sese erişemez. stdin kapanınca (MNotify öldü, görüşme
 * bitti) her şeyi geri alıp çıkar.
 *
 * Yöntemler Tether (MIT, github.com/amirwmr/tether) ve EZcall'dan (MIT,
 * github.com/ehsatn/EZcall) öğrenildi; [ShellCtx] ve iz açma Tether'inkinden
 * uyarlandı. Lisans metinleri NOTICE'ta. Ayrıntı: docs/cagri-sesi.md.
 */
@SuppressLint("MissingPermission", "NewApi", "PrivateApi", "DiscouragedPrivateApi", "WrongConstant")
object ShellAudio {
    private const val CALL_WAIT_MS = 20_000L
    private const val ZERO_MS = 6_000
    private const val ECHO_DELAY = AudioFmt.RATE

    private lateinit var out: OutputStream
    private lateinit var am: AudioManager

    @Volatile
    private var running = true

    @Volatile
    private var endWhy = ""

    private val up = JitterBuffer(target = AudioFmt.RATE * 80 / 1000, max = AudioFmt.RATE * 400 / 1000)

    private val samsung = Build.MANUFACTURER.equals("samsung", true)
    private val qualcomm: Boolean by lazy {
        Build.HARDWARE.equals("qcom", true) ||
                Build.SOC_MANUFACTURER.let { it.equals("QTI", true) || it.contains("qualcomm", true) }
    }

    private fun log(s: String) = runCatching { Pipe.write(out, Pipe.LOG, s.take(1000).toByteArray()) }

    private fun state(s: String, vararg kv: Pair<String, Any?>) = runCatching {
        val o = JSONObject().put("s", s)
        kv.forEach { o.put(it.first, it.second) }
        Pipe.write(out, Pipe.STATE, o.toString().toByteArray())
    }

    private fun why(t: Throwable): String = generateSequence(t) { it.cause }.last()
        .let { it.javaClass.simpleName + (it.message?.let { m -> ": ${m.take(140)}" } ?: "") }

    private fun end(why: String) {
        if (endWhy.isBlank()) endWhy = why
        running = false
    }

    fun main(args: Set<String>) {
        // stdout yalnızca çerçeve taşımalı; sistemin ve bizim println'lar günlüğe.
        out = FileOutputStream(FileDescriptor.out)
        System.setOut(PrintStream(object : OutputStream() {
            override fun write(b: Int) = Unit
        }))
        thread(name = "stdin", isDaemon = true) { readInput() }
        try {
            if ("test" in args) echo() else call(quiet = "quiet" in args)
        } catch (t: Throwable) {
            end(why(t))
        }
        state("off", "why" to endWhy)
        // Takılı kalmış bir ses thread'i çıkışı bekletmesin.
        Runtime.getRuntime().halt(0)
    }

    private fun readInput() {
        val i = FileInputStream(FileDescriptor.`in`).buffered(4096)
        while (running) {
            val (type, data) = runCatching { Pipe.read(i) }.getOrNull() ?: break
            if (type == Pipe.UP) up.offer(AudioFmt.shorts(data))
        }
        end("istek bitti")
    }

    /**
     * Çağrısız köprü testi: gelen ses bir saniye sonra geri yollanır. Çağrı
     * sesine dokunmuyor; geri kalan bütün zinciri (mikrofon, şifre, ağ,
     * shell süreci, hoparlör) sınıyor.
     */
    private fun echo() {
        state("on", "cap" to "test", "inj" to "test")
        val line = ShortArray(ECHO_DELAY)
        var at = 0
        val f = ShortArray(AudioFmt.FRAME)
        var next = System.nanoTime()
        while (running) {
            up.poll(f)
            for (i in f.indices) {
                val old = line[at]
                line[at] = f[i]
                f[i] = old
                at = (at + 1) % line.size
            }
            Pipe.write(out, Pipe.DOWN, AudioFmt.bytes(f))
            next += 20_000_000L
            val ms = (next - System.nanoTime()) / 1_000_000
            if (ms > 0) Thread.sleep(ms)
        }
    }

    private fun call(quiet: Boolean) {
        if (Build.VERSION.SDK_INT < 33) return end("Android 13 gerekiyor")
        am = ShellCtx.audio()
        Quiet.restoreLeftover()

        // Ses yolu ancak telefon görüşme kipine geçince var; aranırken ve
        // cevaplanırken bu bir iki saniye sürebiliyor.
        val until = System.currentTimeMillis() + CALL_WAIT_MS
        while (running && !AudioRules.inCall(am.mode)) {
            if (System.currentTimeMillis() > until) return end("telefon görüşme kipine geçmedi")
            Thread.sleep(100)
        }
        if (!running) return

        val inj = openInject()
        injMethod = inj?.method
        val cap = openCapture(0)
        if (cap == null && inj == null) return end("bu telefon çağrı sesine erişim vermiyor")
        val muted = if (quiet) Quiet.apply(inj?.method) else ""
        state("on", "cap" to cap?.method, "inj" to inj?.method, "quiet" to muted)

        ways = listOfNotNull(inj, cap).size
        val threads = listOfNotNull(
            inj?.let { thread(name = "uplink") { guard("çağrıya verme") { injectLoop(it) } } },
            cap?.let { thread(name = "downlink") { guard("yakalama") { captureLoop(it) } } }
        )
        try {
            var out = 0
            while (running) {
                Thread.sleep(200)
                // Kip kısa süre değişebiliyor (bekletme, kulaklık); üst üste 2 sn bekle.
                out = if (AudioRules.inCall(am.mode)) 0 else out + 1
                if (out >= 10) end("görüşme bitti")
            }
        } finally {
            running = false
            if (quiet) Quiet.restore()
            threads.forEach { it.join(500) }
        }
    }

    /** Bir yön düşerse öteki sürsün; ikisi de düşerse çağrı döngüsü kapatır. */
    private var failed = 0

    @Volatile
    private var ways = 0
    private var injMethod: String? = null

    private fun guard(what: String, work: () -> Unit) {
        try {
            work()
        } catch (t: Throwable) {
            if (!running) return
            log("$what durdu: ${why(t)}")
            if (synchronized(this) { ++failed } >= ways) end("$what durdu")
        }
    }

    // ------------------------------------------------------------ yakalama

    private class Cap(val method: String, val index: Int, val rec: AudioRecord, val rate: Int)

    private fun inFormat(rate: Int): AudioFormat = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
        .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()

    private fun outFormat(rate: Int): AudioFormat = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()

    private val rates = listOf(AudioFmt.RATE, 8000)

    /** [from]'dan başlayarak ilk açılan yöntem. */
    private fun openCapture(from: Int): Cap? {
        for (n in AudioRules.capture.indices) {
            val i = from + n
            if (i >= AudioRules.capture.size) break
            val m = AudioRules.capture[i]
            for (rate in rates) try {
                val r = record(m, rate)
                if (r.state != AudioRecord.STATE_INITIALIZED) {
                    r.release()
                    error("açılmadı")
                }
                r.startRecording()
                if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    r.release()
                    error("kayıt başlamadı")
                }
                log("yakalama: $m $rate Hz")
                return Cap(m, i, r, rate)
            } catch (t: Throwable) {
                log("yakalama $m $rate Hz olmadı: ${why(t)}")
            }
        }
        return null
    }

    private fun record(method: String, rate: Int): AudioRecord {
        if (method == "intercept") return AudioManager::class.java
            .getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat::class.java)
            .invoke(am, inFormat(rate)) as AudioRecord
        val src = if (method == "voice_downlink") MediaRecorder.AudioSource.VOICE_DOWNLINK
        else MediaRecorder.AudioSource.DEFAULT
        val dev = if (method == "telephony_rx") telephony(AudioManager.GET_DEVICES_INPUTS) ?: error("aygıt yok") else null
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord.Builder().setContext(ShellCtx.context).setAudioSource(src).setAudioFormat(inFormat(rate))
            .setBufferSizeInBytes(maxOf(min, rate / 25 * 2)).build()
        // Aygıt kabul edilmezse kayıt sessizce mikrofona düşer: oda dinlemesi olurdu.
        if (dev != null && !r.setPreferredDevice(dev)) {
            r.release()
            error("aygıt seçilemedi")
        }
        return r
    }

    private fun telephony(which: Int): AudioDeviceInfo? =
        am.getDevices(which).firstOrNull { it.type == AudioRules.TYPE_TELEPHONY }

    private fun captureLoop(first: Cap) {
        var c = first
        var zero = 0
        var heard = false
        var buf = ShortArray(c.rate / 50)
        try {
            while (running) {
                val n = c.rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                if (n < 0) error("okuma hatası $n")
                if (n == 0) continue
                if (c.method != "intercept") {
                    val t = c.rec.routedDevice?.type ?: -1
                    if (t == AudioDeviceInfo.TYPE_BUILTIN_MIC && c.method == "telephony_rx") error("mikrofona düştü")
                }
                val pcm = buf.copyOf(n)
                // Tam sıfır akış bağlanmamış bir yol demek; gerçek hatta her zaman biraz gürültü var.
                if (pcm.any { it.toInt() != 0 }) heard = true
                else if (!heard) zero += n * 1000 / c.rate
                Pipe.write(out, Pipe.DOWN, AudioFmt.bytes(if (c.rate == AudioFmt.RATE) pcm else up2(pcm)))
                if (!heard && zero >= ZERO_MS) {
                    zero = 0
                    val next = openCapture(c.index + 1)
                    if (next == null) heard = true
                    else {
                        log("${c.method} sessiz, ${next.method} deneniyor")
                        close(c)
                        c = next
                        buf = ShortArray(c.rate / 50)
                        state("on", "cap" to c.method, "inj" to injMethod)
                    }
                }
            }
        } finally {
            close(c)
        }
    }

    private fun close(c: Cap) {
        runCatching { c.rec.stop() }
        runCatching { c.rec.release() }
    }

    private fun up2(p: ShortArray) = ShortArray(p.size * 2) {
        val a = p[it / 2].toInt()
        val b = p.getOrElse(it / 2 + 1) { p[it / 2] }.toInt()
        (if (it % 2 == 0) a else (a + b) / 2).toShort()
    }

    private fun down2(p: ShortArray) = ShortArray(p.size / 2) { ((p[it * 2] + p[it * 2 + 1]) / 2).toShort() }

    // ------------------------------------------------------------ çağrıya verme

    private class Inj(val method: String, val track: AudioTrack, val rate: Int)

    private fun mixers(): List<String> = listOf("/vendor/etc", "/vendor/etc/audio", "/odm/etc", "/odm/etc/audio")
        .flatMap { d -> File(d).listFiles { f -> f.name.startsWith("mixer_paths") && f.name.endsWith(".xml") }?.toList().orEmpty() }
        .mapNotNull { runCatching { it.readText() }.getOrNull() }

    private fun injectOrder() =
        AudioRules.inject(samsung, qualcomm, qualcomm && AudioRules.proxyMissing(mixers()))

    private fun openInject(): Inj? {
        for (m in injectOrder()) for (rate in rates) {
            var t: AudioTrack? = null
            try {
                t = track(m, rate)
                if (t.state != AudioTrack.STATE_INITIALIZED) error("açılmadı")
                // Karşı tarafın duyduğu gecikme bu tamponla sınırlı: 40 ms.
                runCatching { t.setBufferSizeInFrames(rate / 25) }
                t.play()
                val type = route(t)
                if (!AudioRules.routed(m, type)) error("çağrıya değil başka yere yönlendi (aygıt $type)")
                log("çağrıya verme: $m $rate Hz, aygıt $type")
                return Inj(m, t, rate)
            } catch (e: Throwable) {
                runCatching { t?.release() }
                log("çağrıya verme $m $rate Hz olmadı: ${why(e)}")
            }
        }
        return null
    }

    /** Yol play() sonrasında belli oluyor; ilk anda eski aygıt görünebiliyor. */
    private fun route(t: AudioTrack): Int {
        var type = -1
        for (i in 0 until 25) {
            type = t.routedDevice?.type ?: -1
            if (type == AudioRules.TYPE_TELEPHONY) break
            Thread.sleep(20)
        }
        return type
    }

    private fun track(method: String, rate: Int): AudioTrack {
        if (method == "intercept") return AudioManager::class.java
            .getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
            .invoke(am, outFormat(rate)) as AudioTrack
        val dev = telephony(AudioManager.GET_DEVICES_OUTPUTS) ?: error("aygıt yok")
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(outFormat(rate))
            .setBufferSizeInBytes(
                AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            )
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        if (!t.setPreferredDevice(dev)) {
            t.release()
            error("aygıt seçilemedi")
        }
        return t
    }

    private fun injectLoop(i: Inj) {
        val f = ShortArray(AudioFmt.FRAME)
        var n = 0
        try {
            while (running) {
                // Ses gelmese de sessizlik yazılıyor: iz canlı ve çağrıya bağlı kalsın.
                up.poll(f)
                val p = if (i.rate == AudioFmt.RATE) f else down2(f)
                val w = i.track.write(p, 0, p.size, AudioTrack.WRITE_BLOCKING)
                if (w < 0) error("yazma hatası $w")
                // Yol görüşme sırasında hoparlöre dönerse sesi odaya verme.
                if (++n % 50 == 0 && !AudioRules.routed(i.method, i.track.routedDevice?.type ?: -1) &&
                    i.track.routedDevice != null
                ) error("yol çağrıdan ayrıldı")
            }
        } finally {
            runCatching { i.track.pause(); i.track.flush() }
            runCatching { i.track.release() }
        }
    }

    // ------------------------------------------------------------ SIM'li telefonu susturma

    /**
     * İsteğe bağlı: görüşme boyunca SIM'li telefonun kulaklığı ve mikrofonu.
     * Ne değiştirildiyse dosyaya yazılıyor; süreç ani ölürse bir sonraki
     * başlangıç geri alıyor.
     *
     * Samsung'un l_voice_*_control_mode anahtarlarına bilerek dokunulmuyor
     * (Snapdragon modellerde sonraki çağrıları yeniden başlatana kadar sessiz
     * bıraktı), MODE_CALL_REDIRECT de aynı sebeple kullanılmıyor.
     */
    private object Quiet {
        private val file = File("/data/local/tmp/mnotify-ses")
        private var volume = -1
        private var rx = false
        private var mic = false

        private fun save() = runCatching { file.writeText("$volume $rx $mic") }

        fun apply(inject: String?): String {
            val done = ArrayList<String>()
            runCatching {
                if (qualcomm) {
                    rx = true
                    save()
                    am.setParameters("device_mute=true;direction=rx")
                } else {
                    // Sıfır değil en alt adım: görüşmede bütün akışlar bu düzeyle
                    // sınırlanıyor, sıfırda verilen ses de susuyor.
                    volume = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                    save()
                    am.setStreamVolume(
                        AudioManager.STREAM_VOICE_CALL,
                        maxOf(1, am.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL)), 0
                    )
                }
                done += "kulaklık"
            }.onFailure { log("kulaklık susturulamadı: ${why(it)}") }
            if (inject != null && AudioRules.canMuteMic(inject, qualcomm) && !am.isMicrophoneMute) runCatching {
                mic = true
                save()
                am.isMicrophoneMute = true
                done += "mikrofon"
            }.onFailure { log("mikrofon susturulamadı: ${why(it)}") }
            return done.joinToString("+")
        }

        fun restore() {
            if (rx) runCatching { am.setParameters("device_mute=false;direction=rx") }
            if (volume >= 0) runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, volume, 0) }
            if (mic) runCatching { am.isMicrophoneMute = false }
            volume = -1
            rx = false
            mic = false
            runCatching { file.delete() }
        }

        fun restoreLeftover() {
            val p = runCatching { file.readText().trim().split(' ') }.getOrNull() ?: return
            volume = p.getOrNull(0)?.toIntOrNull() ?: -1
            rx = p.getOrNull(1) == "true"
            mic = p.getOrNull(2) == "true"
            log("önceki görüşmeden kalan susturma geri alındı")
            restore()
        }
    }

    /** "Yetki testi" için: çağrı aygıtları ve denenecek sıra. */
    fun describe(): List<String> = runCatching {
        am = ShellCtx.audio()
        listOf(
            "çağrı aygıtı (gelen ses): " + if (telephony(AudioManager.GET_DEVICES_INPUTS) != null) "var" else "yok",
            "çağrı aygıtı (giden ses): " + if (telephony(AudioManager.GET_DEVICES_OUTPUTS) != null) "var" else "yok",
            "denenecek giden yollar: " + injectOrder().joinToString(", ")
        )
    }.getOrElse { listOf("ses ortamı kurulamadı: ${why(it)}") }

    // ------------------------------------------------------------ shell ortamı

    /**
     * app_process sürecinde uygulama yok; ses sunucusu isteği yapanın paketini
     * soruyor ve uid 2000 için yalnızca "com.android.shell"i kabul ediyor.
     * Tether'in ShellEnv'inden uyarlandı (MIT).
     */
    private object ShellCtx {
        private const val PKG = "com.android.shell"

        val context: Context by lazy { create() }

        fun audio(): AudioManager = AudioManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)

        private fun create(): Context {
            @Suppress("DEPRECATION")
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            fun set(name: String, v: Any?, on: Any? = thread) =
                at.getDeclaredField(name).apply { isAccessible = true }.set(on, v)
            set("sCurrentActivityThread", thread, null)
            // Aşağıdaki üçü bazı üreticilerin ses kodu için; olmazsa da çoğu telefonda sorun değil.
            runCatching {
                val bindClass = Class.forName("android.app.ActivityThread\$AppBindData")
                val bind = bindClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                bindClass.getDeclaredField("appInfo").apply { isAccessible = true }
                    .set(bind, ApplicationInfo().apply { packageName = PKG; uid = Process.myUid() })
                set("mBoundApplication", bind)
            }
            runCatching {
                val cc = Class.forName("android.app.ConfigurationController")
                    .getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal"))
                    .apply { isAccessible = true }.newInstance(thread)
                set("mConfigurationController", cc)
            }
            val system = at.getDeclaredMethod("getSystemContext").apply { isAccessible = true }.invoke(thread) as Context
            val shell = Shell(system)
            runCatching {
                val app = Application()
                ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                    .apply { isAccessible = true }.invoke(app, shell)
                set("mInitialApplication", app)
            }
            return shell
        }

        private class Shell(base: Context) : ContextWrapper(base) {
            override fun getPackageName() = PKG
            override fun getOpPackageName() = PKG
            override fun getAttributionSource(): AttributionSource =
                AttributionSource.Builder(2000).setPackageName(PKG).build()
            override fun getApplicationContext(): Context = this
            override fun getApplicationInfo() =
                ApplicationInfo(super.getApplicationInfo()).apply { targetSdkVersion = Build.VERSION.SDK_INT }
        }
    }
}
