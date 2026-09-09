package com.mtlive.mnotify

import android.bluetooth.BluetoothSocket
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.Socket
import kotlin.concurrent.thread

/**
 * İki cihaz arasındaki taşıma katmanı. Protokol (JSONL + el sıkışma) taşıyıcıdan
 * bağımsız: aynı kod hem TCP hem Bluetooth RFCOMM üzerinde çalışıyor.
 *
 * Hotspot açıkken TCP kullanılır; kapalıysa istemci eşleşmiş cihazlar üzerinden
 * RFCOMM'a düşer.
 */
interface Link {
    val reader: BufferedReader
    val writer: PrintWriter

    /** Bildirimde ve sunucu ekranında görünen kısa ad. */
    val label: String

    /** "wifi" veya "bt". Sunucu hangi yoldan bağlandığını göstersin diye. */
    val kind: String

    /**
     * Okuma zaman aşımı. El sıkışmanın yarıda kalıp thread ve soket
     * sızdırmasını önlemek için kullanılır; 0 kapatır.
     */
    fun timeout(ms: Int)

    fun close()
}

class TcpLink(private val sock: Socket, override val label: String) : Link {
    override val reader = BufferedReader(InputStreamReader(sock.getInputStream(), "UTF-8"))
    override val writer = PrintWriter(OutputStreamWriter(sock.getOutputStream(), "UTF-8"))
    override val kind = "wifi"

    override fun timeout(ms: Int) {
        sock.soTimeout = ms
    }

    override fun close() {
        runCatching { sock.close() }
    }
}

class BtLink(private val sock: BluetoothSocket, override val label: String) : Link {
    override val reader = BufferedReader(InputStreamReader(sock.inputStream, "UTF-8"))
    override val writer = PrintWriter(OutputStreamWriter(sock.outputStream, "UTF-8"))
    override val kind = "bt"

    private var guard: Thread? = null

    /**
     * BluetoothSocket okuma zaman aşımı desteklemiyor, o yüzden süreyi bekleyip
     * soketi kapatan bir bekçi thread'i ile aynı etkiyi kuruyoruz.
     */
    override fun timeout(ms: Int) {
        guard?.interrupt()
        guard = if (ms <= 0) null else thread {
            try {
                Thread.sleep(ms.toLong())
                close()
            } catch (ignored: InterruptedException) {
            }
        }
    }

    override fun close() {
        guard?.interrupt()
        guard = null
        runCatching { sock.close() }
    }
}
