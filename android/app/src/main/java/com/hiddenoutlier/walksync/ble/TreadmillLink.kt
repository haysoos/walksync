package com.hiddenoutlier.walksync.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.hiddenoutlier.walksync.core.Ftms
import com.hiddenoutlier.walksync.core.GattPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed interface LinkState {
    data object Stopped : LinkState
    data object NeedsPermission : LinkState
    data object BluetoothOff : LinkState
    data object LocationOff : LinkState // Android 9-11 only: scanning needs Location switched on
    data object Searching : LinkState
    data object Connecting : LinkState
    data object Connected : LinkState
    data class Retrying(val inSeconds: Int) : LinkState
}

data class FoundTreadmill(val address: String, val name: String, val rssi: Int)

/** Which permissions BLE needs on this Android version. */
object BlePermissions {
    val required: Array<String> = if (Build.VERSION.SDK_INT >= 31) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        // Android 9-11 only allow BLE scans with location permission. The app never reads location.
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun granted(ctx: Context) = required.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }

    fun locationOk(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 31) return true
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return false
        return LocationManagerCompat.isLocationEnabled(lm)
    }
}

/**
 * Connects to the remembered treadmill, subscribes to Treadmill Data and reconnects after drops.
 * Read-only: the only write is the CCCD "enable notifications" request, checked by [GattPolicy] first.
 * There is deliberately no characteristic write anywhere in this class.
 */
@SuppressLint("MissingPermission") // every entry point checks BlePermissions.granted first
class TreadmillLink(private val ctx: Context, private val onPacket: (ByteArray) -> Unit) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val adapter: BluetoothAdapter? = ctx.getSystemService(BluetoothManager::class.java)?.adapter

    private val _state = MutableStateFlow<LinkState>(LinkState.Stopped)
    val state: StateFlow<LinkState> = _state

    private val _found = MutableStateFlow<List<FoundTreadmill>>(emptyList())
    val found: StateFlow<List<FoundTreadmill>> = _found

    private var target: String? = null
    private var gatt: BluetoothGatt? = null
    private var scanning: ScanCallback? = null
    private var loop: Job? = null
    private var watchdog: Job? = null
    @Volatile private var lastPacketMs = 0L
    private var failures = 0

    /** Lists nearby treadmills (devices advertising the Fitness Machine service), for the Connect screen. */
    fun discover(): Boolean {
        if (!ready()) return false
        stopScan()
        _found.value = emptyList()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val name = r.scanRecord?.deviceName ?: "Unnamed treadmill"
                val item = FoundTreadmill(r.device.address, name, r.rssi)
                _found.value = (_found.value.filter { it.address != item.address } + item).sortedByDescending { it.rssi }
            }
        }
        startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(Ftms.SERVICE)).build()), ScanSettings.SCAN_MODE_LOW_LATENCY, cb)
        scope.launch { delay(15_000); if (scanning === cb) stopScan() }
        return true
    }

    fun stopDiscovery() = stopScan()

    /** Keeps connecting to [address] until [stop]. */
    fun start(address: String) {
        target = address
        failures = 0
        loop?.cancel()
        loop = scope.launch { connectLoop() }
    }

    fun stop() {
        target = null
        loop?.cancel(); loop = null
        watchdog?.cancel()
        stopScan()
        gatt?.let { runCatching { it.disconnect(); it.close() } }
        gatt = null
        _state.value = LinkState.Stopped
    }

    fun close() { stop(); scope.cancel() }

    private fun ready(): Boolean {
        val a = adapter
        _state.value = when {
            !BlePermissions.granted(ctx) -> LinkState.NeedsPermission
            a == null || !a.isEnabled -> LinkState.BluetoothOff
            !BlePermissions.locationOk(ctx) -> LinkState.LocationOff
            else -> return true
        }
        return false
    }

    private suspend fun connectLoop() {
        val address = target ?: return
        while (target == address) {
            if (!ready()) { delay(5_000); continue }
            if (gatt != null) return // connected or connecting; the callback restarts the loop on a drop
            _state.value = LinkState.Searching
            // Scan for this treadmill only (Android allows background scans with a filter), then connect directly.
            val seen = CompletableResult<BluetoothDevice>()
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, r: ScanResult) { seen.complete(r.device) }
            }
            startScan(listOf(ScanFilter.Builder().setDeviceAddress(address).build()), ScanSettings.SCAN_MODE_BALANCED, cb)
            val device = seen.await(30_000)
            stopScan()
            if (device == null) {
                backoff()
                continue
            }
            _state.value = LinkState.Connecting
            gatt = device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
            return
        }
    }

    private suspend fun backoff() {
        failures++
        val wait = listOf(2, 5, 10, 20, 30)[minOf(failures - 1, 4)]
        for (s in wait downTo 1) { _state.value = LinkState.Retrying(s); delay(1_000) }
    }

    private fun startScan(filters: List<ScanFilter>, mode: Int, cb: ScanCallback) {
        val scanner = adapter?.bluetoothLeScanner ?: return
        scanning = cb
        scanner.startScan(filters, ScanSettings.Builder().setScanMode(mode).build(), cb)
    }

    private fun stopScan() {
        val cb = scanning ?: return
        scanning = null
        if (BlePermissions.granted(ctx)) runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) }
    }

    private fun onDropped(g: BluetoothGatt) {
        watchdog?.cancel()
        runCatching { g.close() }
        if (gatt === g) gatt = null
        if (target != null) {
            loop = scope.launch { backoff(); connectLoop() }
        }
    }

    private fun subscribe(g: BluetoothGatt, attempt: Int) {
        val ch = g.getService(Ftms.SERVICE)?.getCharacteristic(Ftms.TREADMILL_DATA)
        val d = ch?.getDescriptor(Ftms.CCCD)
        if (ch == null || d == null) { g.disconnect(); return }
        GattPolicy.checkDescriptorWrite(ch.uuid, d.uuid, GattPolicy.ENABLE_NOTIFICATION)
        g.setCharacteristicNotification(ch, true)
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, GattPolicy.ENABLE_NOTIFICATION)
        } else {
            @Suppress("DEPRECATION")
            d.value = GattPolicy.ENABLE_NOTIFICATION
            @Suppress("DEPRECATION")
            g.writeDescriptor(d)
        }
        // Some KingSmith firmware ignores the first subscribe: ask again if no data arrives, then reconnect.
        watchdog?.cancel()
        val since = System.currentTimeMillis()
        watchdog = scope.launch {
            delay(6_000)
            if (lastPacketMs < since) {
                if (attempt < 3) subscribe(g, attempt + 1) else g.disconnect()
            }
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            scope.launch {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!g.discoverServices()) g.disconnect()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    onDropped(g)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            scope.launch {
                if (status == BluetoothGatt.GATT_SUCCESS) subscribe(g, 1) else g.disconnect()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {}

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            handle(ch, value)
        }

        @Deprecated("Android 12 and lower")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return // the overload above gets the call
            @Suppress("DEPRECATION")
            handle(ch, ch.value ?: return)
        }

        private fun handle(ch: BluetoothGattCharacteristic, value: ByteArray) {
            if (ch.uuid != Ftms.TREADMILL_DATA) return
            val copy = value.copyOf()
            scope.launch {
                lastPacketMs = System.currentTimeMillis()
                failures = 0
                if (_state.value != LinkState.Connected) _state.value = LinkState.Connected
                onPacket(copy)
            }
        }
    }
}

/** A one-shot value with a timeout, completed from a scan callback. */
private class CompletableResult<T> {
    private val d = kotlinx.coroutines.CompletableDeferred<T>()
    fun complete(v: T) { d.complete(v) }
    suspend fun await(timeoutMs: Long): T? = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { d.await() }
}
