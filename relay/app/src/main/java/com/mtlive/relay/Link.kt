package com.mtlive.relay

import android.bluetooth.BluetoothSocket
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Iki cihaz arasindaki tasima katmani. Protokol (JSONL + el sikisma) tasiyicidan
 * bagimsiz: ayni kod hem TCP hem Bluetooth RFCOMM uzerinde calisiyor.
 *
 * Hotspot acikken TCP kullanilir; kapaliysa istemci eslesmis cihazlar uzerinden
 * RFCOMM'a duser.
 */
interface Link {
    val reader: BufferedReader
    val writer: PrintWriter

    /** Bildirimde ve sunucu ekraninda gorunen kisa ad. */
    val label: String

    /** "wifi" veya "bt". Sunucu hangi yoldan baglandigini gostersin diye. */
    val kind: String

    /**
     * Okuma zaman asimi. El sikismanin yarida kalip thread ve soket
     * sizdirmasini onlemek icin kullanilir; 0 kapatir.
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
     * BluetoothSocket okuma zaman asimi desteklemiyor, o yuzden sureyi bekleyip
     * soketi kapatan bir bekci thread'i ile ayni etkiyi kuruyoruz.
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
