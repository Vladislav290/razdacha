package io.github.razdacha.phone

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
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import io.github.razdacha.core.Near
import io.github.razdacha.core.Pieces
import io.github.razdacha.core.Way
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

private val INTO: UUID = UUID.fromString("7f0b0001-5a1d-4c55-9a7e-52617a646163")
private val BACK: UUID = UUID.fromString("7f0b0002-5a1d-4c55-9a7e-52617a646163")
private val TELL: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

fun bluetooth(c: Context) = c.getSystemService(BluetoothManager::class.java)?.adapter
fun mayNear(c: Context) = listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE).all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

/** The waiting side: calls out a name that only paired phones know, about once a second, and takes sealed messages. */
@SuppressLint("MissingPermission")
class NearHost(private val c: Context, private val heard: (Way, String, ByteArray) -> Unit) {
    private var server: BluetoothGattServer? = null
    private var name: UUID? = null
    private val guests = ConcurrentHashMap<String, Guest>()
    @Volatile var on = false
        private set

    private val called = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings?) { on = true }
        override fun onStartFailure(e: Int) { on = e == ADVERTISE_FAILED_ALREADY_STARTED }
    }

    private inner class Guest(val device: BluetoothDevice) : Way {
        val table = Pieces.Table()
        val sent = Semaphore(0)
        @Volatile var mtu = 23
        @Volatile var here = true
        @Volatile var listens = false
        override val alive get() = here && listens

        @Synchronized
        override fun publish(topic: String, payload: ByteArray, retain: Boolean, waitMs: Long): Boolean {
            if (payload.isEmpty()) return true // nothing is kept here that would have to be cleared
            val s = server ?: return false
            val ch = s.getService(name ?: return false)?.getCharacteristic(BACK) ?: return false
            for (p in Pieces.cut(topic, payload, minOf(mtu - 3, 509))) {
                if (!alive) return false
                sent.drainPermits()
                val ok = if (Build.VERSION.SDK_INT >= 33) s.notifyCharacteristicChanged(device, ch, true, p) == BluetoothStatusCodes.SUCCESS
                else @Suppress("DEPRECATION") { ch.value = p; s.notifyCharacteristicChanged(device, ch, true) }
                if (!ok || !sent.tryAcquire(4, TimeUnit.SECONDS)) return false
            }
            return true
        }
    }

    private val desk = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) guests[d.address] = Guest(d)
            else guests.remove(d.address)?.let { it.here = false; it.sent.release() }
        }
        override fun onMtuChanged(d: BluetoothDevice, mtu: Int) { guests[d.address]?.mtu = mtu }
        override fun onNotificationSent(d: BluetoothDevice, status: Int) { guests[d.address]?.sent?.release() }
        override fun onServiceAdded(status: Int, s: BluetoothGattService) { if (status == BluetoothGatt.GATT_SUCCESS) call() }
        override fun onDescriptorWriteRequest(d: BluetoothDevice, id: Int, desc: BluetoothGattDescriptor, prep: Boolean, reply: Boolean, at: Int, v: ByteArray?) {
            guests[d.address]?.listens = v?.firstOrNull()?.toInt() != 0
            if (reply) runCatching { server?.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, 0, null) }
        }
        override fun onCharacteristicWriteRequest(d: BluetoothDevice, id: Int, ch: BluetoothGattCharacteristic, prep: Boolean, reply: Boolean, at: Int, v: ByteArray?) {
            val g = guests[d.address]
            val fine = g != null && !prep && ch.uuid == INTO && v != null
            if (reply) runCatching { server?.sendResponse(d, id, if (fine) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null) }
            if (fine) g!!.table.add(v!!)?.let { (topic, raw) -> heard(g, topic, raw) }
        }
    }

    @Synchronized
    fun start(inbox: String): Boolean {
        if (server != null) return true
        val bt = bluetooth(c)
        if (bt?.isEnabled != true || !mayNear(c) || bt.bluetoothLeAdvertiser == null) return false
        return runCatching {
            name = Pieces.call(inbox)
            val s = c.getSystemService(BluetoothManager::class.java).openGattServer(c, desk) ?: return false
            server = s
            s.addService(BluetoothGattService(name, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
                addCharacteristic(BluetoothGattCharacteristic(INTO, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE))
                addCharacteristic(BluetoothGattCharacteristic(BACK, BluetoothGattCharacteristic.PROPERTY_INDICATE, BluetoothGattCharacteristic.PERMISSION_READ).apply {
                    addDescriptor(BluetoothGattDescriptor(TELL, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
                })
            })
        }.getOrDefault(false).also { if (!it) stop() }
    }

    private fun call() {
        val how = AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER).setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).setConnectable(true).setTimeout(0).build()
        val what = AdvertiseData.Builder().addServiceUuid(ParcelUuid(name)).setIncludeDeviceName(false).setIncludeTxPowerLevel(false).build()
        runCatching { bluetooth(c)?.bluetoothLeAdvertiser?.startAdvertising(how, what, called) }
    }

    @Synchronized
    fun stop() {
        on = false
        runCatching { bluetooth(c)?.bluetoothLeAdvertiser?.stopAdvertising(called) }
        guests.values.forEach { it.here = false; it.sent.release() }
        guests.clear()
        runCatching { server?.close() }
        server = null
    }
}

/** The asking side: listens for that name and connects. No pairing in the system settings is needed, the messages carry their own seal. */
@SuppressLint("MissingPermission")
class NearCaller(private val c: Context) : Near {
    /** The radio does one search at a time; Android stops an app that starts too many. */
    private val turn = Mutex()

    override suspend fun call(inbox: String, seekMs: Long, heard: (Way, String, ByteArray) -> Unit, act: suspend (Way) -> Boolean, done: suspend () -> Unit): Boolean {
        val bt = bluetooth(c)
        if (bt?.isEnabled != true || !mayNear(c)) { kotlinx.coroutines.delay(3000); return false }
        return turn.withLock {
            val uuid = Pieces.call(inbox)
            val d = withTimeoutOrNull(seekMs) { seek(uuid) } ?: return@withLock false
            repeat(3) {
                val line = Line(uuid, heard)
                try {
                    if (withContext(Dispatchers.IO) { line.open(d) }) {
                        if (withContext(Dispatchers.IO) { act(line) }) {
                            // Until the answer is here or the other phone has gone out of reach
                            coroutineScope { val end = CompletableDeferred<Unit>(); val a = launch { done(); end.complete(Unit) }; val b = launch { line.broken.await(); end.complete(Unit) }; end.await(); a.cancel(); b.cancel() }
                            return@withLock true
                        }
                    }
                } finally { withContext(NonCancellable) { line.close() } }
                kotlinx.coroutines.delay(400)
            }
            false
        }
    }

    private suspend fun seek(uuid: UUID): BluetoothDevice? {
        val found = CompletableDeferred<BluetoothDevice?>()
        val scanner = bluetooth(c)?.bluetoothLeScanner ?: return null
        val cb = object : ScanCallback() {
            override fun onScanResult(t: Int, r: ScanResult) { found.complete(r.device) }
            override fun onScanFailed(e: Int) { found.complete(null) }
        }
        return try {
            scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(uuid)).build()), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
            found.await()
        } catch (e: SecurityException) { null } finally { runCatching { scanner.stopScan(cb) } }
    }

    private inner class Line(private val uuid: UUID, private val heard: (Way, String, ByteArray) -> Unit) : BluetoothGattCallback(), Way {
        val broken = CompletableDeferred<Unit>()
        private val step = Semaphore(0)
        private val table = Pieces.Table()
        private var gatt: BluetoothGatt? = null
        @Volatile private var up = false
        @Volatile private var good = false
        @Volatile private var mtu = 23
        override val alive get() = up && !broken.isCompleted

        private fun wait(sec: Long = 6) = step.tryAcquire(sec, TimeUnit.SECONDS) && good && !broken.isCompleted
        private fun next(ok: Boolean) { good = ok; step.release() }

        fun open(d: BluetoothDevice): Boolean {
            val g = d.connectGatt(c, false, this, BluetoothDevice.TRANSPORT_LE) ?: return false
            gatt = g
            if (!wait(10)) return false
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            if (g.requestMtu(517)) step.tryAcquire(4, TimeUnit.SECONDS) // a phone that refuses is served in small pieces
            step.drainPermits()
            if (!g.discoverServices() || !wait(10)) return false
            val back = g.getService(uuid)?.getCharacteristic(BACK) ?: return false
            val desc = back.getDescriptor(TELL) ?: return false
            if (!g.setCharacteristicNotification(back, true)) return false
            val v = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            val sent = if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(desc, v) == BluetoothStatusCodes.SUCCESS else @Suppress("DEPRECATION") { desc.value = v; g.writeDescriptor(desc) }
            up = sent && wait()
            return up
        }

        @Synchronized
        override fun publish(topic: String, payload: ByteArray, retain: Boolean, waitMs: Long): Boolean {
            if (payload.isEmpty()) return true
            val g = gatt ?: return false
            val into = g.getService(uuid)?.getCharacteristic(INTO) ?: return false
            for (p in Pieces.cut(topic, payload, minOf(mtu - 3, 509))) {
                if (!alive) return false
                step.drainPermits()
                val ok = if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(into, p, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                else @Suppress("DEPRECATION") { into.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; into.value = p; g.writeCharacteristic(into) }
                if (!ok || !wait()) return false
            }
            return true
        }

        fun close() {
            up = false
            broken.complete(Unit)
            step.release()
            runCatching { gatt?.disconnect() }
            runCatching { gatt?.close() }
        }

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) next(true)
            else if (state == BluetoothProfile.STATE_DISCONNECTED) { up = false; broken.complete(Unit); next(false) }
        }
        override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) { if (status == BluetoothGatt.GATT_SUCCESS) mtu = m; next(true) }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = next(status == BluetoothGatt.GATT_SUCCESS)
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = next(status == BluetoothGatt.GATT_SUCCESS)
        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) = next(status == BluetoothGatt.GATT_SUCCESS)
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, v: ByteArray) { table.add(v)?.let { (t, raw) -> heard(this, t, raw) } }
        @Deprecated("Older phones call this one")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) { @Suppress("DEPRECATION") if (Build.VERSION.SDK_INT < 33) onCharacteristicChanged(g, ch, ch.value ?: return) }
    }
}
