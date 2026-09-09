package com.mtlive.mnotify

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Eşleşme bilgisinin QR koduna giren metin biçimi.
 *
 * Anahtarı elle yazmak 8 karakter için katlanılır ama hata yapmaya açık.
 * QR aynı bilgiyi taşır, üstüne sunucunun IP'sini ve portunu da getirir -
 * yani hotspot dışı bir ağda istemcinin ağ geçidini tahmin etmesi gerekmez.
 *
 * Anahtar alfabesi A-Z ve 2-9 olduğu için URL kaçışına gerek yok.
 */
object Pairing {

    private const val PREFIX = "mnotify://pair?"

    data class Info(val key: String, val host: String, val port: Int)

    fun encode(key: String, host: String, port: Int): String {
        val sb = StringBuilder(PREFIX).append("k=").append(Auth.normalize(key))
        if (host.isNotBlank()) sb.append("&h=").append(host)
        return sb.append("&p=").append(port).toString()
    }

    /** Tanımadığı ya da bozuk bir metin için null döner; çağıran uyarı gösterir. */
    fun decode(text: String): Info? {
        val t = text.trim()
        if (!t.startsWith(PREFIX)) return null

        val params = t.removePrefix(PREFIX).split("&").mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else it.substring(0, i) to it.substring(i + 1)
        }.toMap()

        val key = Auth.normalize(params["k"].orEmpty())
        if (key.length < 8) return null

        val port = params["p"]?.toIntOrNull() ?: DEFAULT_PORT
        if (port !in 1..65535) return null

        return Info(key, params["h"].orEmpty().trim(), port)
    }

    /**
     * Sunucunun yerel ağdaki IPv4 adresi, QR'a koymak için.
     *
     * Telefonda aynı anda mobil veri arayüzleri de açık oluyor (rmnet), ama
     * onların adresi istemciye ulaşmaz - bu yüzden yalnızca özel ağ adresleri
     * (10/8, 172.16/12, 192.168/16) dikkate alınıyor.
     *
     * Hotspot açıkken sunucu ağ geçididir ve adresi `.1` ile biter; hotspot ve
     * WiFi aynı anda açıksa istemcinin ulaşacağı adres odur, önceliği o alır.
     */
    fun localIp(): String = try {
        val addrs = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
            .filter { it.isNotBlank() }
        addrs.firstOrNull { it.endsWith(".1") } ?: addrs.firstOrNull().orEmpty()
    } catch (e: Exception) {
        ""
    }
}
