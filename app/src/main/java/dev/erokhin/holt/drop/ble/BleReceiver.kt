package dev.erokhin.holt.drop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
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
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import dev.erokhin.holt.drop.TAG
import dev.erokhin.holt.drop.quickshare.QsBle
import dev.erokhin.holt.drop.quickshare.QsLogger
import dev.erokhin.holt.drop.quickshare.QsTransport
import java.util.concurrent.ConcurrentHashMap

/**
 * Quick Share over Bluetooth LE, receiver side.
 *
 * Discovery: a connectable advertisement (service data 0xFEF3 = [QsBle.header]) and a GATT server
 * with the full advertisement in slot 0, so phones list the TV within a second or two.
 *
 * Connection: phones that found us over Bluetooth also connect over it, using Nearby's Weave
 * socket ([Weave], [WeaveSession]) on two more characteristics of the same service. Each socket
 * is handed to [onConnection] as a [QsTransport]; for files with the phone's Wi-Fi on, the Quick
 * Share connection moves to Wi-Fi as soon as the transfer is accepted.
 *
 * One phone at a time. Layout and behaviour from google/nearby (internal/weave, mediums/ble) and
 * rquickshare's receiver.
 */
@SuppressLint("MissingPermission") // checked in [missingPermissions]
class BleReceiver(
    private val context: Context,
    private val onStatus: (String) -> Unit,
    private val onConnection: (QsTransport) -> Unit,
    private val log: QsLogger,
) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private var gattServer: BluetoothGattServer? = null
    private var advertising = false
    private var gattValue = ByteArray(0)
    private var header = ByteArray(0)
    private val mtus = ConcurrentHashMap<String, Int>()
    private val subscribed = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var session: WeaveSession? = null

    private val slotChar = BluetoothGattCharacteristic(
        QsBle.slotCharacteristicUuid(0),
        BluetoothGattCharacteristic.PROPERTY_READ,
        BluetoothGattCharacteristic.PERMISSION_READ,
    )
    private val rxChar = BluetoothGattCharacteristic(
        Weave.CLIENT_TX,
        BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
        BluetoothGattCharacteristic.PERMISSION_WRITE,
    )
    private val txChar = BluetoothGattCharacteristic(
        Weave.SERVER_TX,
        BluetoothGattCharacteristic.PROPERTY_INDICATE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
        BluetoothGattCharacteristic.PERMISSION_READ,
    ).apply {
        addDescriptor(
            BluetoothGattDescriptor(Weave.CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE),
        )
    }

    fun missingPermissions(): List<String> =
        PERMISSIONS.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    // region Advertising

    fun start(endpointId: String, endpointInfo: ByteArray) {
        stop()
        val adapter = manager?.adapter
        when {
            adapter == null -> return onStatus("no Bluetooth")
            missingPermissions().isNotEmpty() -> return onStatus("no permission")
            !adapter.isEnabled -> return onStatus("Bluetooth off")
            adapter.bluetoothLeAdvertiser == null -> return onStatus("TV can't advertise over BLE")
        }
        gattValue = QsBle.gattAdvertisement(endpointId, endpointInfo)
        header = QsBle.header(gattValue)
        try {
            val server = manager!!.openGattServer(context, gattCallback) ?: return onStatus("GATT server failed")
            gattServer = server
            val service = BluetoothGattService(QsBle.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            service.addCharacteristic(slotChar)
            service.addCharacteristic(rxChar)
            service.addCharacteristic(txChar)
            // Advertising starts once the service is in place (onServiceAdded).
            if (!server.addService(service)) onStatus("GATT service failed")
        } catch (e: SecurityException) {
            onStatus("no permission")
        }
    }

    private fun startAdvertising() {
        val advertiser = manager?.adapter?.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // Flags (3) + service list 0xFEF3 (4) + service data 0xFEF3 (4 + 17) = 28 of the 31 legacy
        // bytes. The list is for iPhones: in the background (share sheet) iOS only reports
        // devices whose advertised services match its filter, and service data doesn't count.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(QsBle.SERVICE_UUID))
            .addServiceData(ParcelUuid(QsBle.SERVICE_UUID), header)
            .build()
        try {
            advertiser.startAdvertising(settings, data, advertiseCallback)
        } catch (e: SecurityException) {
            onStatus("no permission")
        }
    }

    fun stop() {
        session?.close()
        session = null
        try {
            if (advertising) manager?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
            gattServer?.close()
        } catch (e: Exception) {
            Log.w(TAG, "BLE stop", e)
        }
        advertising = false
        gattServer = null
        subscribed.clear()
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertising = true
            onStatus(ADVERTISING)
        }

        override fun onStartFailure(errorCode: Int) {
            onStatus(
                when (errorCode) {
                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "TV can't advertise over BLE"
                    ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "too many advertisers"
                    ADVERTISE_FAILED_DATA_TOO_LARGE -> "advertisement too large"
                    else -> "advertising failed ($errorCode)"
                },
            )
        }
    }

    // endregion

    // region GATT server

    private fun sessionOf(device: BluetoothDevice): WeaveSession? = session?.takeIf { it.address == device.address }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising() else onStatus("GATT service failed ($status)")
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                mtus.remove(device.address)
                subscribed.remove(device.address)
                sessionOf(device)?.linkLost()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            mtus[device.address] = mtu
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
            val server = gattServer ?: return
            try {
                if (characteristic.uuid != slotChar.uuid || offset > gattValue.size) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                    return
                }
                // Long values are read in pieces ("read blob"), each starting at [offset].
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, gattValue.copyOfRange(offset, gattValue.size))
                if (offset == 0) log.log("ble: ${device.address} read our advertisement")
            } catch (e: SecurityException) {
                Log.w(TAG, "BLE read", e)
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            val value = if (device.address in subscribed) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            runCatching { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value) }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            // CCCD bits: 0x01 notifications, 0x02 indications. We always notify (see WeaveSession).
            val bits = if (value != null && value.isNotEmpty()) value[0].toInt() and 0x03 else 0
            if (bits != 0) subscribed += device.address else subscribed -= device.address
            val kind = if (bits and 0x02 != 0) "indications" else "notifications"
            log.log("ble: ${device.address} ${if (bits != 0) "subscribed ($kind)" else "unsubscribed"}")
            if (responseNeeded) runCatching { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null) }
            if (bits == 0) sessionOf(device)?.linkLost()
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (responseNeeded) runCatching { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null) }
            if (characteristic.uuid == Weave.CLIENT_TX && value != null && value.isNotEmpty()) onWeavePacket(device, value)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            sessionOf(device)?.onSent()
        }
    }

    // endregion

    // region Weave

    private fun onWeavePacket(device: BluetoothDevice, packet: ByteArray) {
        val current = session
        if (!Weave.isControl(packet)) {
            if (current?.address == device.address) current.onDataPacket(packet)
            return
        }
        when (Weave.command(packet)) {
            Weave.CMD_CONNECTION_REQUEST -> {
                if (current != null && current.address != device.address && current.open) {
                    log.log("ble: ignoring ${device.address}, busy with ${current.address}")
                    return
                }
                current?.linkLost()
                val size = Weave.agreedPacketSize(packet)
                val fresh = WeaveSession(DeviceLink(device), size, log) { lost -> if (session === lost) session = null }
                session = fresh
                log.log("ble: Weave connection from ${device.address} (packet $size, mtu ${mtus[device.address]})")
                fresh.sendConfirm()
                onConnection(fresh)
            }
            Weave.CMD_ERROR -> sessionOf(device)?.let {
                // After a finished transfer the phone says goodbye with an error: not worth a log line.
                if (it.open) log.log("ble: Weave error from ${device.address}")
                it.linkLost()
            }
            else -> log.log("ble: Weave control ${Weave.command(packet)}")
        }
    }

    private inner class DeviceLink(private val device: BluetoothDevice) : GattLink {
        override val address: String get() = device.address

        override val packetSize: Int get() = mtus[device.address]?.let { it - 3 } ?: Weave.MIN_PACKET

        override fun notify(packet: ByteArray): GattLink.Outcome {
            val server = gattServer ?: return GattLink.Outcome.GONE
            val queued = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    server.notifyCharacteristicChanged(device, txChar, false, packet) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    txChar.value = packet
                    @Suppress("DEPRECATION")
                    server.notifyCharacteristicChanged(device, txChar, false)
                }
            } catch (e: SecurityException) {
                return GattLink.Outcome.GONE
            }
            return if (queued) GattLink.Outcome.QUEUED else GattLink.Outcome.BUSY
        }
    }

    // endregion

    companion object {
        /** [onStatus] value while phones can see us. */
        const val ADVERTISING = "advertising"

        val PERMISSIONS = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(android.Manifest.permission.BLUETOOTH_ADVERTISE, android.Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            emptyList()
        }
    }
}
