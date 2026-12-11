package com.mtlive.mnotify

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.concurrent.thread

/*
 * DENEYSEL Bluetooth LE taşıyıcısı. Ayarlardan, iki telefonda da açılınca
 * devreye giriyor; varsayılan kapalı.
 *
 * Aynı JSONL protokolü bir GATT hizmeti üzerinden akıyor: istemci (merkez)
 * RX niteliğine yazıyor, sunucu (çevre birimi) TX niteliğinden bildiriyor.
 * Satırlar bağlantının MTU'suna göre parçalanıyor; parçalar sırayla ve tek
 * tek gidiyor, bir sonraki ancak öncekinin onayı gelince.
 *
 * Neden deneysel: BLE'nin klasik Bluetooth'tan az pil harcayacağı kesin
 * değil. Android'in düşük güç bağlantı aralığı 100-125 ms; merkez cihaz
 * saniyede sekiz on kez uyanıyor, boşta duran bir RFCOMM bağlantısı ise
 * koklama (sniff) kipinde çok daha seyrek. Üstelik bant genişliği düşük:
 * rehber ve geçmiş eşitlemesi dakika sürebilir, APK aktarımı ve sorun raporu
 * bu yoldan yapılmıyor.
 *
 * Güvenlik: nitelikler şifreli erişim istiyor. İki telefon LE üzerinden
 * eşleşmemişse ilk bağlantıda sistem eşleşme onayı soruyor. Klasik eşleşme
 * çoğu telefonda LE anahtarlarını da türetiyor (CTKD), o zaman sorulmuyor.
 *
 * İstemci taraf Android 12+ istiyor: daha eski sürümlerde LE taraması konum
 * izni ve açık konum gerektiriyor, uygulama konum istemiyor.
 */

val BLE_SERVICE: UUID = UUID.fromString("f47b8d21-7c3a-4e6f-9b21-5a0c1d3e8f42")
private val BLE_RX: UUID = UUID.fromString("f47b8d22-7c3a-4e6f-9b21-5a0c1d3e8f42")
private val BLE_TX: UUID = UUID.fromString("f47b8d23-7c3a-4e6f-9b21-5a0c1d3e8f42")
private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/** ATT başlığı 3 bayt; MTU anlaşılamazsa varsayılan 23. */
private const val DEFAULT_MTU = 23
private const val WANT_MTU = 247

/**
 * GATT geri çağrılarının doldurduğu, oturum thread'inin okuduğu bayt kuyruğu.
 * [timeoutMs] dolunca okuma SocketTimeoutException fırlatır; TCP soketindeki
 * okuma zaman aşımının karşılığı.
 */
class ByteQueue : InputStream() {
    private val lock = ReentrantLock()
    private val ready = lock.newCondition()
    private val chunks = ArrayDeque<ByteArray>()
    private var head = 0
    private var closed = false

    @Volatile
    var timeoutMs = 0

    fun offer(b: ByteArray) {
        lock.withLock {
            if (closed || b.isEmpty()) return
            chunks.addLast(b)
            ready.signalAll()
        }
    }

    override fun close() {
        lock.withLock {
            closed = true
            ready.signalAll()
        }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        lock.withLock {
            val limit = timeoutMs
            val deadline = if (limit > 0) System.currentTimeMillis() + limit else 0L
            while (chunks.isEmpty()) {
                if (closed) return -1
                if (deadline > 0) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) throw SocketTimeoutException("ble okuma zaman aşımı")
                    ready.await(left, TimeUnit.MILLISECONDS)
                } else ready.await()
            }
            val first = chunks.peekFirst()!!
            val n = minOf(len, first.size - head)
            System.arraycopy(first, head, b, off, n)
            head += n
            if (head >= first.size) {
                chunks.pollFirst()
                head = 0
            }
            return n
        }
    }

    override fun available(): Int = lock.withLock {
        if (chunks.isEmpty()) 0 else chunks.sumOf { it.size } - head
    }
}

/**
 * Satırı biriktirir, flush'ta MTU boyunda parçalara bölüp [send] ile sırayla
 * yollar. Yazılamayınca IOException; PrintWriter bunu checkError ile bildiriyor.
 */
private class FrameOut(
    private val send: (ByteArray) -> Boolean,
    private val mtu: () -> Int
) : OutputStream() {
    private val buf = ByteArrayOutputStream()

    @Volatile
    var dead = false

    override fun write(b: Int) = buf.write(b)
    override fun write(b: ByteArray, off: Int, len: Int) = buf.write(b, off, len)

    @Synchronized
    override fun flush() {
        if (dead) throw IOException("ble kapalı")
        val data = buf.toByteArray()
        buf.reset()
        val step = (mtu() - 3).coerceAtLeast(20)
        var i = 0
        while (i < data.size) {
            val n = minOf(step, data.size - i)
            if (!send(data.copyOfRange(i, i + n))) {
                dead = true
                throw IOException("ble yazılamadı")
            }
            i += n
        }
    }
}

private fun granted(c: Context, vararg p: String) =
    p.all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

/** Bu telefonda BLE sunucusu ya da istemcisi için gereken izinler var mı. */
fun blePermitted(c: Context, server: Boolean): Boolean = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> granted(
        c, Manifest.permission.BLUETOOTH_CONNECT,
        if (server) Manifest.permission.BLUETOOTH_ADVERTISE else Manifest.permission.BLUETOOTH_SCAN
    )
    // Android 11 ve öncesinde ilan için BLUETOOTH_ADMIN yetiyor, tarama konum istiyor.
    else -> server
}

// ================================================================== sunucu

/**
 * Çevre birimi tarafı: GATT hizmetini açar ve ilan yapar. Her bağlanan merkez
 * için bir [Link] üretip [onLink]'e verir; oturumu ServerService yürütür.
 */
@SuppressLint("MissingPermission")
class BleServer(private val c: Context, private val onLink: (Link) -> Unit) {
    private var gatt: BluetoothGattServer? = null
    private var adv: BluetoothLeAdvertiser? = null
    private var tx: BluetoothGattCharacteristic? = null
    private val links = ConcurrentHashMap<String, ServerLink>()
    private val mtus = ConcurrentHashMap<String, Int>()

    /** Bildirimler tek tek: Android aynı anda yalnızca birini kabul ediyor. */
    private val notifyLock = ReentrantLock()

    @Volatile
    private var sent: CountDownLatch? = null

    @Volatile
    private var sentOk = false

    @Volatile
    var alive = false
        private set

    private val advCb = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings?) {
            Diag.log("ble", "ilan başladı")
        }

        override fun onStartFailure(code: Int) {
            Diag.log("ble", "ilan başlamadı: kod $code")
            alive = false
        }
    }

    fun start(): Boolean {
        if (!blePermitted(c, server = true)) {
            Diag.throttled("ble-perm-s", "ble", "izin yok (BLUETOOTH_ADVERTISE)")
            return false
        }
        val bm = c.getSystemService(BluetoothManager::class.java) ?: return false
        val adapter = bm.adapter ?: return false
        if (!adapter.isEnabled) return false
        val advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            Diag.throttled("ble-noadv", "ble", "bu telefon LE ilanı yapamıyor")
            return false
        }
        return try {
            val server = bm.openGattServer(c, callback) ?: return false
            val svc = BluetoothGattService(BLE_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val rx = BluetoothGattCharacteristic(
                BLE_RX,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED
            )
            val t = BluetoothGattCharacteristic(
                BLE_TX,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
            )
            t.addDescriptor(
                BluetoothGattDescriptor(
                    CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or
                            BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
                )
            )
            svc.addCharacteristic(rx)
            svc.addCharacteristic(t)
            server.addService(svc)
            gatt = server
            tx = t

            advertiser.startAdvertising(
                AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                    .setConnectable(true)
                    .setTimeout(0)
                    .build(),
                // Cihaz adı yok: ilan herkese açık, yalnızca hizmet kimliği yeterli.
                AdvertiseData.Builder()
                    .addServiceUuid(ParcelUuid(BLE_SERVICE))
                    .setIncludeDeviceName(false)
                    .setIncludeTxPowerLevel(false)
                    .build(),
                advCb
            )
            adv = advertiser
            alive = true
            true
        } catch (e: Exception) {
            Diag.err("ble", "sunucu açılamadı", e)
            stop()
            false
        }
    }

    fun stop() {
        alive = false
        runCatching { adv?.stopAdvertising(advCb) }
        adv = null
        links.values.toList().forEach { it.close() }
        links.clear()
        runCatching { gatt?.close() }
        gatt = null
        sent?.countDown()
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(dev: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                links.remove(dev.address)?.drop()
                mtus.remove(dev.address)
            }
        }

        override fun onMtuChanged(dev: BluetoothDevice, mtu: Int) {
            mtus[dev.address] = mtu
        }

        override fun onCharacteristicWriteRequest(
            dev: BluetoothDevice, requestId: Int, ch: BluetoothGattCharacteristic,
            prepared: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            val ok = ch.uuid == BLE_RX && !prepared && offset == 0
            if (ok && value != null) links[dev.address]?.input?.offer(value)
            if (responseNeeded) runCatching {
                gatt?.sendResponse(
                    dev, requestId,
                    if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED,
                    0, null
                )
            }
        }

        override fun onDescriptorReadRequest(
            dev: BluetoothDevice, requestId: Int, offset: Int, d: BluetoothGattDescriptor
        ) {
            val on = links.containsKey(dev.address)
            runCatching {
                gatt?.sendResponse(
                    dev, requestId, BluetoothGatt.GATT_SUCCESS, 0,
                    if (on) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                )
            }
        }

        /** İstemci bildirimleri açtı: oturum başlıyor. */
        override fun onDescriptorWriteRequest(
            dev: BluetoothDevice, requestId: Int, d: BluetoothGattDescriptor,
            prepared: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            if (responseNeeded) runCatching {
                gatt?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            if (d.uuid != CCCD) return
            val enable = value != null &&
                    value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            if (enable) {
                if (links.containsKey(dev.address)) return
                val link = ServerLink(dev)
                links[dev.address] = link
                Diag.log("ble", "istemci bağlandı")
                onLink(link)
            } else {
                links.remove(dev.address)?.drop()
            }
        }

        override fun onNotificationSent(dev: BluetoothDevice, status: Int) {
            sentOk = status == BluetoothGatt.GATT_SUCCESS
            sent?.countDown()
        }
    }

    @Suppress("DEPRECATION")
    private fun push(dev: BluetoothDevice, b: ByteArray): Boolean {
        notifyLock.withLock {
            val s = gatt ?: return false
            val t = tx ?: return false
            // Yığın meşgulse kısa aralıklarla yeniden dene.
            repeat(20) {
                if (!alive || !links.containsKey(dev.address)) return false
                val latch = CountDownLatch(1)
                sent = latch
                sentOk = false
                val started = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        s.notifyCharacteristicChanged(dev, t, false, b) == BluetoothStatusCodes.SUCCESS
                    } else {
                        t.value = b
                        s.notifyCharacteristicChanged(dev, t, false)
                    }
                } catch (e: Exception) {
                    false
                }
                if (started) return latch.await(5, TimeUnit.SECONDS) && sentOk
                Thread.sleep(25)
            }
            return false
        }
    }

    private inner class ServerLink(private val dev: BluetoothDevice) : Link {
        val input = ByteQueue()
        private val frames = FrameOut({ push(dev, it) }, { mtus[dev.address] ?: DEFAULT_MTU })
        override val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
        override val writer = PrintWriter(OutputStreamWriter(frames, Charsets.UTF_8))
        override val label: String = dev.address
        override val kind = "ble"

        override fun timeout(ms: Int) {
            input.timeoutMs = ms
        }

        /** Bağlantı karşı taraftan koptu: okuma ve yazma dursun. */
        fun drop() {
            frames.dead = true
            input.close()
        }

        override fun close() {
            drop()
            links.remove(dev.address)
            runCatching { gatt?.cancelConnection(dev) }
        }
    }
}

// ================================================================== istemci

object Ble {

    /**
     * Sunucuyu hizmet kimliğiyle tarar, bağlanır, bildirimleri açar ve hazır
     * bir [Link] döner. Her adımın kendi zaman aşımı var; tutmazsa null.
     */
    @SuppressLint("MissingPermission")
    fun connect(c: Context, running: () -> Boolean): Link? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            Diag.throttled("ble-old", "ble", "istemci için Android 12+ gerekiyor", 60 * 60_000L)
            return null
        }
        if (!blePermitted(c, server = false)) {
            Diag.throttled("ble-perm-c", "ble", "izin yok (BLUETOOTH_SCAN)")
            return null
        }
        val adapter = runCatching { c.getSystemService(BluetoothManager::class.java)?.adapter }
            .getOrNull() ?: return null
        if (!adapter.isEnabled) return null
        val dev = scan(adapter.bluetoothLeScanner ?: return null) ?: run {
            Diag.throttled("ble-scan", "ble", "sunucu ilanı bulunamadı")
            return null
        }
        if (!running()) return null
        val link = ClientLink(c, dev)
        return if (link.open()) link else {
            link.close()
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun scan(scanner: android.bluetooth.le.BluetoothLeScanner): BluetoothDevice? {
        val found = AtomicReference<BluetoothDevice?>()
        val latch = CountDownLatch(1)
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                if (found.compareAndSet(null, r.device)) latch.countDown()
            }

            override fun onScanFailed(code: Int) {
                Diag.throttled("ble-scanfail", "ble", "tarama başlamadı: kod $code")
                latch.countDown()
            }
        }
        return try {
            scanner.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(BLE_SERVICE)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                cb
            )
            latch.await(8, TimeUnit.SECONDS)
            found.get()
        } catch (e: Exception) {
            Diag.err("ble", "tarama", e)
            null
        } finally {
            runCatching { scanner.stopScan(cb) }
        }
    }

    @SuppressLint("MissingPermission")
    private class ClientLink(private val c: Context, private val dev: BluetoothDevice) : Link {
        private val input = ByteQueue()
        private var gatt: BluetoothGatt? = null
        private var rx: BluetoothGattCharacteristic? = null

        @Volatile
        private var mtu = DEFAULT_MTU

        // Kurulum adımlarının sonuçları; her adım bir öncekini bekliyor.
        private val connected = CountDownLatch(1)
        private val mtuDone = CountDownLatch(1)
        private val discovered = CountDownLatch(1)
        private val subscribed = CountDownLatch(1)

        @Volatile
        private var setupOk = true

        private val opLock = ReentrantLock()

        @Volatile
        private var wrote: CountDownLatch? = null

        @Volatile
        private var wroteOk = false

        private val frames = FrameOut({ write(it) }, { mtu })
        override val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
        override val writer = PrintWriter(OutputStreamWriter(frames, Charsets.UTF_8))
        override val label: String = runCatching { dev.name }.getOrNull() ?: dev.address
        override val kind = "ble"

        private val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    connected.countDown()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    setupOk = false
                    connected.countDown()
                    mtuDone.countDown()
                    discovered.countDown()
                    subscribed.countDown()
                    frames.dead = true
                    input.close()
                    wrote?.countDown()
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) mtu = m
                mtuDone.countDown()
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) setupOk = false
                discovered.countDown()
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Diag.log("ble", "bildirim açılamadı: durum $status")
                    setupOk = false
                }
                subscribed.countDown()
            }

            override fun onCharacteristicWrite(
                g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int
            ) {
                wroteOk = status == BluetoothGatt.GATT_SUCCESS
                wrote?.countDown()
            }

            // Android 13 ve sonrası bunu çağırıyor; öncesi aşağıdakini.
            override fun onCharacteristicChanged(
                g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray
            ) {
                if (ch.uuid == BLE_TX) input.offer(value)
            }

            @Deprecated("Android 13'te değeri parametre olarak alanla değişti")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && ch.uuid == BLE_TX) {
                    ch.value?.let { input.offer(it.copyOf()) }
                }
            }
        }

        @Suppress("DEPRECATION")
        fun open(): Boolean {
            val g = dev.connectGatt(c, false, cb, BluetoothDevice.TRANSPORT_LE) ?: return false
            gatt = g
            if (!connected.await(12, TimeUnit.SECONDS) || !setupOk) return false

            if (g.requestMtu(WANT_MTU)) mtuDone.await(5, TimeUnit.SECONDS)
            if (!setupOk || !g.discoverServices()) return false
            if (!discovered.await(15, TimeUnit.SECONDS) || !setupOk) return false

            val svc = g.getService(BLE_SERVICE) ?: return false
            val r = svc.getCharacteristic(BLE_RX) ?: return false
            val t = svc.getCharacteristic(BLE_TX) ?: return false
            val d = t.getDescriptor(CCCD) ?: return false
            rx = r
            if (!g.setCharacteristicNotification(t, true)) return false
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                        BluetoothStatusCodes.SUCCESS
            } else {
                d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(d)
            }
            // Şifreli nitelik ilk seferde eşleşme diyaloğu açabiliyor; kullanıcıya zaman tanı.
            if (!started || !subscribed.await(45, TimeUnit.SECONDS) || !setupOk) return false
            Diag.log("ble", "bağlandı, MTU $mtu")
            // Kurulum ve ilk eşitleme bitince düşük güç aralığına geç.
            thread {
                runCatching {
                    Thread.sleep(60_000)
                    if (setupOk && !frames.dead) {
                        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER)
                    }
                }
            }
            return true
        }

        /** Onaylı yazma: sunucu almadan sıradaki parça gitmez. */
        @Suppress("DEPRECATION")
        private fun write(b: ByteArray): Boolean {
            opLock.withLock {
                val g = gatt ?: return false
                val r = rx ?: return false
                repeat(20) {
                    if (frames.dead) return false
                    val latch = CountDownLatch(1)
                    wrote = latch
                    wroteOk = false
                    val started = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            g.writeCharacteristic(r, b, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                                    BluetoothStatusCodes.SUCCESS
                        } else {
                            r.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            r.value = b
                            g.writeCharacteristic(r)
                        }
                    } catch (e: Exception) {
                        false
                    }
                    if (started) return latch.await(5, TimeUnit.SECONDS) && wroteOk
                    Thread.sleep(25)
                }
                return false
            }
        }

        override fun timeout(ms: Int) {
            input.timeoutMs = ms
        }

        override fun close() {
            frames.dead = true
            input.close()
            wrote?.countDown()
            gatt?.let {
                runCatching { it.disconnect() }
                runCatching { it.close() }
            }
            gatt = null
        }
    }
}
