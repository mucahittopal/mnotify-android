package com.mtlive.mnotify

import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * Çağrı sesi köprüsünün Android'siz parçaları: biçim, sıkıştırma, şifre,
 * gecikme tamponu ve shell yardımcısıyla konuşulan çerçeveler. JVM
 * testlerinde çalışıyor; shell yardımcısı da (ShellAudio.kt) aynısını kullanıyor.
 */

/** Köprünün her yerinde aynı biçim: 16 kHz, mono, 16 bit; 20 ms çerçeve. */
object AudioFmt {
    const val RATE = 16_000
    const val FRAME = RATE / 50

    /** Ağdaki bir paket iki çerçeve: 40 ms. */
    const val PACKET = FRAME * 2

    fun bytes(pcm: ShortArray, n: Int = pcm.size): ByteArray {
        val b = ByteArray(n * 2)
        for (i in 0 until n) {
            b[i * 2] = pcm[i].toByte()
            b[i * 2 + 1] = (pcm[i].toInt() shr 8).toByte()
        }
        return b
    }

    fun shorts(b: ByteArray): ShortArray =
        ShortArray(b.size / 2) { ((b[it * 2].toInt() and 255) or (b[it * 2 + 1].toInt() shl 8)).toShort() }

    /** Ses düzeyi (RMS), 0..32767. */
    fun level(pcm: ShortArray): Int {
        if (pcm.isEmpty()) return 0
        var s = 0.0
        for (v in pcm) s += v.toDouble() * v
        return Math.sqrt(s / pcm.size).toInt()
    }
}

/**
 * IMA ADPCM, 4:1. 16 kHz'de saniyede 8 KB: Bluetooth RFCOMM'a (ölçülen
 * ~120 KB/sn) iki yön birden rahat sığıyor. Opus daha küçük olurdu ama
 * MediaCodec'ten geçiyor (cihaza göre değişen gecikme) ve JVM'de
 * sınanamıyor. Her paket kendi başlangıç değerini taşıyor; düşen paket
 * sonrakileri bozmuyor.
 */
class Adpcm {
    private var pred = 0
    private var idx = 0

    fun encode(pcm: ShortArray): ByteArray {
        require(pcm.size % 2 == 0)
        val out = ByteArray(HEAD + pcm.size / 2)
        out[0] = pred.toByte()
        out[1] = (pred shr 8).toByte()
        out[2] = idx.toByte()
        for (i in pcm.indices) {
            val step = STEP[idx]
            var d = pcm[i] - pred
            var code = 0
            if (d < 0) {
                code = 8
                d = -d
            }
            if (d >= step) { code = code or 4; d -= step }
            if (d >= step shr 1) { code = code or 2; d -= step shr 1 }
            if (d >= step shr 2) code = code or 1
            advance(code)
            val at = HEAD + i / 2
            out[at] = (out[at].toInt() or (code shl (if (i % 2 == 0) 0 else 4))).toByte()
        }
        return out
    }

    private fun advance(code: Int) {
        pred = next(pred, idx, code)
        idx = (idx + INDEX[code and 7]).coerceIn(0, STEP.lastIndex)
    }

    companion object {
        const val HEAD = 3
        private val INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
        private val STEP = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80,
            88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598,
            658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327,
            3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289,
            16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
        )

        private fun next(pred: Int, idx: Int, code: Int): Int {
            val step = STEP[idx]
            var d = step shr 3
            if (code and 4 != 0) d += step
            if (code and 2 != 0) d += step shr 1
            if (code and 1 != 0) d += step shr 2
            return (if (code and 8 != 0) pred - d else pred + d).coerceIn(-32768, 32767)
        }

        /** Bozuk paket null. */
        fun decode(b: ByteArray): ShortArray? {
            if (b.size < HEAD) return null
            var pred = (b[0].toInt() and 255) or (b[1].toInt() shl 8)
            var idx = b[2].toInt()
            if (idx !in STEP.indices) return null
            return ShortArray((b.size - HEAD) * 2) { i ->
                val v = b[HEAD + i / 2].toInt()
                val code = (if (i % 2 == 0) v else v shr 4) and 15
                pred = next(pred, idx, code)
                idx = (idx + INDEX[code and 7]).coerceIn(0, STEP.lastIndex)
                pred.toShort()
            }
        }
    }
}

/**
 * Ses paketleri AES-256-GCM ile şifreli. Protokolün geri kalanı WiFi'da düz
 * JSON; konuşmanın kendisi ağda açık gitmemeli. Anahtar eşleşme anahtarı ile
 * iki tarafın o görüşme için ürettiği tuzdan türetiliyor. Sayaç hem nonce hem
 * tekrar koruması: eski ya da yinelenen paket açılmıyor.
 *
 * Eşleşme anahtarı 8 karakter (40 bit): trafiği kaydeden kararlı biri kaba
 * kuvvetle bulabilir. Rastgele dinlemeye karşı koruma, fazlası değil.
 */
class AudioSeal(key: String, clientSalt: String, serverSalt: String, private val server: Boolean) {
    private val k: SecretKeySpec
    private var sent = 0L
    private var seen = 0L

    init {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(Auth.normalize(key).toByteArray(Charsets.UTF_8), "HmacSHA256"))
        k = SecretKeySpec(m.doFinal("mnotify-ses|$clientSalt|$serverSalt".toByteArray(Charsets.UTF_8)), "AES")
    }

    /** İki yön aynı anahtarı kullanıyor; nonce'un ilk baytı ayırıyor. */
    private fun nonce(fromServer: Boolean, n: Long) = GCMParameterSpec(128, ByteArray(12).also {
        it[0] = if (fromServer) 1 else 2
        for (i in 0 until 4) it[11 - i] = (n shr (8 * i)).toByte()
    })

    @Synchronized
    fun seal(data: ByteArray): String {
        val n = ++sent
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, k, nonce(server, n))
        val ct = c.doFinal(data)
        val out = ByteArray(4 + ct.size)
        for (i in 0 until 4) out[3 - i] = (n shr (8 * i)).toByte()
        ct.copyInto(out, 4)
        return Base64.getEncoder().encodeToString(out)
    }

    /** Yanlış anahtar, bozuk ya da eski paket: null. */
    @Synchronized
    fun open(text: String): ByteArray? = try {
        val b = Base64.getDecoder().decode(text)
        var n = 0L
        for (i in 0 until 4) n = (n shl 8) or (b[i].toLong() and 255)
        if (n <= seen) null
        else {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, k, nonce(!server, n))
            c.doFinal(b, 4, b.size - 4).also { seen = n }
        }
    } catch (e: Exception) {
        null
    }
}

/**
 * Gelen ses ile çalma arasındaki tampon. Çalmaya [target] örnek birikince
 * başlar; boşalırsa yeniden biriktirir. [max] aşılırsa eskiler atılıp
 * [target]'a inilir: bağlantı takılıp açılınca gecikme kalıcı olmasın.
 */
class JitterBuffer(private val target: Int, private val max: Int) {
    private val q = ShortArray(max)
    private var head = 0
    private var size = 0
    private var primed = false

    var underruns = 0
        private set
    var dropped = 0
        private set

    val queued: Int @Synchronized get() = size

    @Synchronized
    fun offer(pcm: ShortArray) {
        val over = size + pcm.size > max
        for (v in pcm) {
            if (size == max) drop(1)
            q[(head + size) % max] = v
            size++
        }
        if (over && size > target) drop(size - target)
    }

    private fun drop(n: Int) {
        head = (head + n) % max
        size -= n
        dropped += n
    }

    /** [out] doldu mu; dolmadıysa sıfırlanır (sessizlik). */
    @Synchronized
    fun poll(out: ShortArray): Boolean {
        if (!primed && size >= target) primed = true
        if (primed && size < out.size) {
            primed = false
            underruns++
        }
        if (!primed) {
            out.fill(0)
            return false
        }
        for (i in out.indices) out[i] = q[(head + i) % max]
        head = (head + out.size) % max
        size -= out.size
        return true
    }
}

/**
 * Shell yardımcısının stdin/stdout'undaki çerçeve: A5 5A, tür, uzunluk (2),
 * içerik. Sistem kütüphaneleri araya metin yazarsa okuyan bir sonraki
 * başlangıç işaretinden devam eder.
 */
object Pipe {
    const val DOWN = 'D'.code
    const val UP = 'U'.code
    const val STATE = 'S'.code
    const val LOG = 'L'.code
    private const val M1 = 0xA5
    private const val M2 = 0x5A
    private const val MAX = 8192

    fun write(o: OutputStream, type: Int, data: ByteArray) {
        require(data.size <= MAX)
        val b = ByteArray(5 + data.size)
        b[0] = M1.toByte()
        b[1] = M2.toByte()
        b[2] = type.toByte()
        b[3] = (data.size shr 8).toByte()
        b[4] = data.size.toByte()
        data.copyInto(b, 5)
        synchronized(o) {
            o.write(b)
            o.flush()
        }
    }

    /** Sonraki çerçeve; akış bitince null. */
    fun read(i: InputStream): Pair<Int, ByteArray>? {
        while (true) {
            var c = i.read()
            if (c < 0) return null
            if (c != M1) continue
            // A5 A5 5A: ikinci A5 asıl başlangıç olabilir.
            do { c = i.read() } while (c == M1)
            if (c < 0) return null
            if (c != M2) continue
            val type = i.read()
            val n = (i.read() shl 8) or i.read()
            if (n < 0) return null
            if (n > MAX) continue
            val b = ByteArray(n)
            var at = 0
            while (at < n) {
                val r = i.read(b, at, n - at)
                if (r < 0) return null
                at += r
            }
            return type to b
        }
    }
}

/** Shell yardımcısının seçimleri; cihazsız sınanabilsin diye ayrı. */
object AudioRules {
    const val TYPE_TELEPHONY = 18

    /** AudioManager.MODE_*: 2 görüşme, 4 tarama, 5 yönlendirme. */
    fun inCall(mode: Int) = mode == 2 || mode == 4 || mode == 5

    /**
     * Karşı tarafın sesi, en iyiden başlayarak. VOICE_CALL yok: iki yönü
     * karıştırıyor, konuşan kendi sesini geri duyardı.
     */
    val capture = listOf("intercept", "voice_downlink", "telephony_rx")

    /**
     * Çağrıya ses verme. Samsung'un Snapdragon modellerinde "intercept" izi
     * açılıyor ama karşı tarafa ulaşmıyor; orada çağrı müziği yolu önce.
     */
    fun inject(samsung: Boolean, qualcomm: Boolean, proxyMissing: Boolean = false): List<String> = when {
        qualcomm && proxyMissing -> listOf("telephony_tx")
        samsung && qualcomm -> listOf("telephony_tx", "intercept")
        else -> listOf("intercept", "telephony_tx")
    }

    private val proxyPath = Regex("""<path\s+name\s*=\s*"afe-proxy-playback[ "]""")
    private val musicPath = Regex("""<path\s+name\s*=\s*"incall[_-]music[_-]uplink[2 "]""")

    /**
     * Qualcomm mikser ayarında "intercept" izinin çıktığı yol hiç bağlanmamış:
     * iz açılır, çağrıya yönlenmiş görünür, karşı taraf bir şey duymaz.
     */
    fun proxyMissing(mixers: List<String>) =
        mixers.any { musicPath.containsMatchIn(it) } && mixers.none { proxyPath.containsMatchIn(it) }

    /**
     * Açılan iz çağrıya mı gidiyor. Başka yere (hoparlöre) giden iz kapatılır:
     * konuşan kişinin sesi SIM'li telefondan odaya çalardı. Yol
     * bildirilmediyse (-1) yalnızca "intercept" kabul edilir.
     */
    fun routed(method: String, type: Int) = type == TYPE_TELEPHONY || (type < 0 && method == "intercept")

    /**
     * Android'in mikrofon kapatması. Qualcomm'da yalnızca çağrı müziği yolu
     * verilen sesi bırakıyor; diğer her durumda o da susabiliyor.
     */
    fun canMuteMic(method: String, qualcomm: Boolean) = qualcomm && method == "telephony_tx"
}
