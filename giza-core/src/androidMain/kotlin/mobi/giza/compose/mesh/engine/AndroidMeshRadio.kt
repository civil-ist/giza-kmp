package mobi.giza.compose.mesh.engine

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
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import co.touchlab.kermit.Logger
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.UUID

/**
 * The Android radio (docs/bluetooth-mesh.md, Phase 5): bitchat's GATT profile in both roles at once.
 * As a peripheral it advertises the service and serves the characteristic; a central that subscribes
 * becomes a link `s:<address>`, written to by notifications. As a central it scans, dials what
 * [MeshEngine] asks it to, subscribes, and becomes a link `c:<address>`, written to by writes.
 *
 * Android allows one outstanding GATT operation per connection, so each link has a queue, and an
 * operation with no callback after [MeshGattProfile.STUCK_OPERATION_MS] is abandoned so the queue
 * moves (Sonar's `MeshGatt.android.kt` is the map of these traps). Every callback is posted to the
 * main looper, and every queue lives there, so nothing here needs a lock.
 *
 * It does nothing without the runtime Bluetooth permissions; the screens ask for them (Phase 7).
 */
@SuppressLint("MissingPermission") // every entry point checks hasPermissions() first
class AndroidMeshRadio(private val context: Context) : MeshRadio {
    private val logger = Logger.withTag("AndroidMeshRadio")
    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val serviceUuid = UUID.fromString(MeshGattProfile.SERVICE_UUID)
    private val characteristicUuid = UUID.fromString(MeshGattProfile.CHARACTERISTIC_UUID)
    private val cccUuid = UUID.fromString(MeshGattProfile.CCC_DESCRIPTOR_UUID)

    private val _events = MutableSharedFlow<RadioEvent>(extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events: Flow<RadioEvent> = _events.asSharedFlow()

    private var server: BluetoothGattServer? = null
    private var serverCharacteristic: BluetoothGattCharacteristic? = null
    private var started = false

    /** A connection frames can flow over, in either role, with its own operation queue. */
    private inner class Link(val handle: String, val device: BluetoothDevice, val gatt: BluetoothGatt?) {
        val queue = ArrayDeque<ByteArray>()
        var busy = false
        var characteristic: BluetoothGattCharacteristic? = null
        val stuck = Runnable {
            logger.w { "a GATT operation on $handle never completed; moving on" }
            busy = false
            pump()
        }

        fun pump() {
            if (busy) return
            val next = queue.removeFirstOrNull() ?: return
            busy = true
            main.postDelayed(stuck, MeshGattProfile.STUCK_OPERATION_MS)
            val ok = if (gatt != null) writeAsCentral(this, next) else notifyAsPeripheral(this, next)
            if (!ok) completed()
        }

        fun completed() {
            main.removeCallbacks(stuck)
            busy = false
            pump()
        }
    }

    private val links = HashMap<String, Link>()
    private val dialing = HashMap<String, BluetoothGatt>()

    fun hasPermissions(): Boolean {
        fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            granted(Manifest.permission.BLUETOOTH_SCAN) && granted(Manifest.permission.BLUETOOTH_CONNECT) &&
                granted(Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            granted(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    override fun start() = main.post { startOnMain() }.let { }

    override fun stop() = main.post { stopOnMain() }.let { }

    override fun execute(command: RadioCommand) {
        main.post {
            when (command) {
                is RadioCommand.Dial -> dial(command.device)
                is RadioCommand.Disconnect -> disconnect(command.link)
                is RadioCommand.Write -> {
                    val enqueue = Runnable { links[command.link]?.let { it.queue.addLast(command.bytes); it.pump() } }
                    if (command.afterMs > 0) main.postDelayed(enqueue, command.afterMs) else enqueue.run()
                }
            }
        }
    }

    // ── Lifecycle ──

    private fun startOnMain() {
        if (started) return
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled || !hasPermissions()) {
            logger.i { "not starting: no adapter, Bluetooth off, or no permission" }
            return
        }
        started = true
        openServer()
        advertise()
        scan()
    }

    private fun stopOnMain() {
        if (!started) return
        started = false
        runCatching { manager?.adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        runCatching { manager?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) }
        links.values.forEach { link -> link.gatt?.let { runCatching { it.disconnect(); it.close() } } ?: runCatching { server?.cancelConnection(link.device) } }
        links.clear()
        dialing.values.forEach { runCatching { it.close() } }
        dialing.clear()
        runCatching { server?.close() }
        server = null
    }

    /** Battery Saver trades discovery speed for power, as Sonar does in known-only mode. */
    private fun lowPower(): Boolean = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true

    private fun scan() {
        val scanner = manager?.adapter?.bluetoothLeScanner ?: return
        val settings = ScanSettings.Builder()
            .setScanMode(if (lowPower()) ScanSettings.SCAN_MODE_LOW_POWER else ScanSettings.SCAN_MODE_BALANCED)
            .build()
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(serviceUuid)).build())
        runCatching { scanner.startScan(filters, settings, scanCallback) }.onFailure { logger.w(it) { "scan failed to start" } }
    }

    private fun advertise() {
        val advertiser = manager?.adapter?.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(if (lowPower()) AdvertiseSettings.ADVERTISE_MODE_LOW_POWER else AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setConnectable(true)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()
        // No name and no stable identifier: the service UUID is all a passer-by learns (D4).
        val data = AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(ParcelUuid(serviceUuid)).build()
        runCatching { advertiser.startAdvertising(settings, data, advertiseCallback) }.onFailure { logger.w(it) { "advertising failed to start" } }
    }

    private fun openServer() {
        val gattServer = manager?.openGattServer(context, serverCallback) ?: return
        val characteristic = BluetoothGattCharacteristic(
            characteristicUuid,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        characteristic.addDescriptor(
            BluetoothGattDescriptor(cccUuid, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE),
        )
        val service = BluetoothGattService(serviceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(characteristic)
        gattServer.addService(service)
        server = gattServer
        serverCharacteristic = characteristic
    }

    // ── Central role ──

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            _events.tryEmit(RadioEvent.Discovered(result.device.address, result.rssi))
        }

        override fun onScanFailed(errorCode: Int) {
            logger.w { "scan failed: $errorCode" }
        }
    }

    private fun dial(address: String) {
        if (!started || address in dialing || links.containsKey("c:$address")) return
        val device = runCatching { manager?.adapter?.getRemoteDevice(address) }.getOrNull() ?: return
        val gatt = device.connectGatt(context, false, clientCallback, BluetoothDevice.TRANSPORT_LE) ?: run {
            _events.tryEmit(RadioEvent.DialFailed(address))
            return
        }
        dialing[address] = gatt
    }

    private val clientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = main.post {
            val address = gatt.device.address
            when {
                newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS ->
                    if (!gatt.requestMtu(MeshGattProfile.REQUESTED_MTU)) gatt.discoverServices()
                else -> {
                    val handle = "c:$address"
                    if (dialing.remove(address) != null && links[handle] == null) _events.tryEmit(RadioEvent.DialFailed(address))
                    if (links.remove(handle) != null) _events.tryEmit(RadioEvent.LinkDown(handle))
                    runCatching { gatt.close() }
                }
            }
        }.let { }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = main.post { gatt.discoverServices() }.let { }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = main.post {
            val characteristic = gatt.getService(serviceUuid)?.getCharacteristic(characteristicUuid)
            if (status != BluetoothGatt.GATT_SUCCESS || characteristic == null) {
                runCatching { gatt.disconnect() }
                return@post
            }
            gatt.setCharacteristicNotification(characteristic, true)
            val ccc = characteristic.getDescriptor(cccUuid)
            val enabled = if (ccc == null) false else writeDescriptor(gatt, ccc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            if (!enabled) linkUpAsCentral(gatt, characteristic) // some peers notify without asking
        }.let { }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = main.post {
            if (descriptor.uuid == cccUuid) linkUpAsCentral(gatt, descriptor.characteristic)
        }.let { }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = main.post {
            links["c:${gatt.device.address}"]?.completed()
        }.let { }

        @Deprecated("API < 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            received("c:${gatt.device.address}", value)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            received("c:${gatt.device.address}", value)
        }
    }

    private fun linkUpAsCentral(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val address = gatt.device.address
        val handle = "c:$address"
        if (links.containsKey(handle)) return
        dialing.remove(address)
        links[handle] = Link(handle, gatt.device, gatt).also { it.characteristic = characteristic }
        _events.tryEmit(RadioEvent.LinkUp(handle, address))
    }

    private fun writeAsCentral(link: Link, bytes: ByteArray): Boolean {
        val gatt = link.gatt ?: return false
        val characteristic = link.characteristic ?: return false
        val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(characteristic, bytes, type) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = type
            @Suppress("DEPRECATION")
            characteristic.value = bytes
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    private fun writeDescriptor(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }

    // ── Peripheral role ──

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            logger.w { "advertising failed: $errorCode" }
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) = main.post {
            if (newState != BluetoothProfile.STATE_CONNECTED) {
                val handle = "s:${device.address}"
                if (links.remove(handle) != null) _events.tryEmit(RadioEvent.LinkDown(handle))
            }
        }.let { }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) = main.post {
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (descriptor.uuid != cccUuid) return@post
            val handle = "s:${device.address}"
            val subscribed = value != null && value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            if (subscribed && !links.containsKey(handle)) {
                links[handle] = Link(handle, device, gatt = null)
                _events.tryEmit(RadioEvent.LinkUp(handle, device = null))
            } else if (!subscribed && links.remove(handle) != null) {
                _events.tryEmit(RadioEvent.LinkDown(handle))
            }
        }.let { }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            main.post { if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null) }
            if (value != null && characteristic.uuid == characteristicUuid) received("s:${device.address}", value)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) = main.post {
            links["s:${device.address}"]?.completed()
        }.let { }
    }

    private fun notifyAsPeripheral(link: Link, bytes: ByteArray): Boolean {
        val gattServer = server ?: return false
        val characteristic = serverCharacteristic ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gattServer.notifyCharacteristicChanged(link.device, characteristic, false, bytes) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = bytes
            @Suppress("DEPRECATION")
            gattServer.notifyCharacteristicChanged(link.device, characteristic, false)
        }
    }

    // ── Shared ──

    private fun received(handle: String, bytes: ByteArray) {
        _events.tryEmit(RadioEvent.Received(handle, bytes))
    }

    private fun disconnect(handle: String) {
        val link = links.remove(handle) ?: return
        if (link.gatt != null) runCatching { link.gatt.disconnect() } else runCatching { server?.cancelConnection(link.device) }
        _events.tryEmit(RadioEvent.LinkDown(handle))
    }
}
