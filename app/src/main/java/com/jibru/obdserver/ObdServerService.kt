package com.jibru.obdserver

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothAdapter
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
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.*
import java.util.concurrent.ConcurrentHashMap


enum class ServerState {
    Stopped,

    /** Start requested, waiting for the GATT service to be added and advertising to start. */
    Starting,

    /** Start requested while BT is off; the server opens once it's turned on. */
    WaitingForBluetooth,
    Running,
}

class ObdServerService : Service() {

    var responseDelay: Long = 0L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder {
        return ObdServerBinder(this)
    }

    private val manager: BluetoothManager by lazy {
        applicationContext.getSystemService()!!
    }

    @Volatile
    private var server: BluetoothGattServer? = null

    /** Kept across BT off/on so the server is reopened when the adapter comes back. */
    private var startRequested = false
    private val clients = ConcurrentHashMap<String, Client>()

    /** One connected phone: its own emulated adapter, request queue, MTU and notification state. */
    private inner class Client(val device: BluetoothDevice) {
        val session = ElmSession()

        @Volatile
        var mtu = DEFAULT_MTU

        @Volatile
        var cccd: ByteArray = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE

        /** Completed by [GattServerCallback.onNotificationSent]; the next notification to this phone waits for it. */
        @Volatile
        var pendingNotification: CompletableDeferred<Int>? = null

        private val requests = Channel<ByteArray>(capacity = 32)
        private val job = scope.launch {
            for (request in requests) {
                delay(responseDelay)
                respond(this@Client, request)
            }
        }

        fun enqueue(request: ByteArray): Boolean = requests.trySend(request).isSuccess

        fun close() {
            requests.close()
            job.cancel()
            pendingNotification?.complete(BluetoothGatt.GATT_FAILURE)
        }
    }

    private fun clientFor(device: BluetoothDevice): Client = clients.computeIfAbsent(device.address) { Client(device) }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    // A GATT server doesn't survive a BT restart, it has to be reopened.
                    if (server != null) {
                        log("BT turning off, closing GATT server")
                        closeServer()
                    }
                    if (startRequested) serverState.value = ServerState.WaitingForBluetooth
                }

                BluetoothAdapter.STATE_ON -> if (startRequested && server == null) {
                    log("BT on, reopening GATT server")
                    openServer()
                }
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        @SuppressLint("MissingPermission")
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            if (!startRequested || server == null) {
                // The server was stopped while this start was in flight; don't leave it advertising.
                runCatching { manager.adapter.bluetoothLeAdvertiser?.stopAdvertising(this) }
                return
            }
            log("Started advertising")
            serverState.value = ServerState.Running
        }

        override fun onStartFailure(errorCode: Int) {
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                log("Advertising already started")
                return
            }
            log("Failed to start advertising: $errorCode", Log.WARN)
            stopServer()
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerReceiver(bluetoothStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), RECEIVER_NOT_EXPORTED)
    }

    override fun onDestroy() {
        startRequested = false
        closeServer()
        serverState.value = ServerState.Stopped
        unregisterReceiver(bluetoothStateReceiver)
        scope.cancel()
        super.onDestroy()
    }

    fun startServer() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            log("Missing connect permission", Log.WARN)
            return
        }
        startRequested = true
        // Started (not only bound), so recreating the activity doesn't destroy the running server.
        startService(Intent(this, ObdServerService::class.java))
        startInForeground()
        if (server == null) {
            openServer()
        }
    }

    fun stopServer() {
        log("Stop advertising")
        startRequested = false
        closeServer()
        serverState.value = ServerState.Stopped
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Advertising starts from [GattServerCallback.onServiceAdded], once the service is actually in the GATT database. */
    @SuppressLint("MissingPermission")
    private fun openServer() {
        // BLE_ON (BT off with "Bluetooth scanning" enabled) still lets the server open and advertise.
        if (!manager.adapter.isEnabled) {
            log("BT is off, waiting for it to turn on", Log.WARN)
            serverState.value = ServerState.WaitingForBluetooth
            return
        }
        serverState.value = ServerState.Starting
        val server = runCatching { manager.openGattServer(applicationContext, GattServerCallback()) }.getOrNull()
        if (server == null) {
            log("Can't open GATT server", Log.WARN)
            stopServer()
            return
        }
        log("Opening GATT server...")
        this.server = server
        if (!server.addService(createGattService())) {
            log("Failed to add GATT service", Log.WARN)
            stopServer()
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeServer() {
        runCatching { manager.adapter.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) }
        server?.let { runCatching { it.close() } }
        server = null
        clients.values.forEach { it.close() }
        clients.clear()
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        val advertiser = manager.adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            log("Can't start advertising, is BT enabled?", Log.WARN)
            return
        }
        runCatching {
            advertiser.startAdvertising(settings, data, advertiseCallback)
            log("Start advertising")
        }.onFailure {
            log("Can't start advertising: ${it.message}", Log.WARN)
            stopServer()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun respond(client: Client, message: ByteArray) {
        val server = server ?: return
        // Must be the instance owned by this server; it carries the attribute handles.
        val characteristic = server.getService(SERVICE_UUID)?.getCharacteristic(NTF_UUID) ?: return
        val chunkSize = (client.mtu - ATT_HEADER_SIZE).coerceAtMost(GATT_MAX_ATTR_LEN)
        val responses = client.session.getResponse(message)
        responses.forEachIndexed { index, bytes ->
            val chunks = (bytes.size + chunkSize - 1) / chunkSize
            val part = if (responses.size > 1) " [${index + 1}/${responses.size}]" else ""
            val split = if (chunks > 1) " ($chunks notifications)" else ""
            log("TX ${client.device.address}$part: \"${bytes.escaped()}\"$split")
            for (start in bytes.indices step chunkSize) {
                val chunk = bytes.copyOfRange(start, minOf(start + chunkSize, bytes.size))
                if (!notify(server, client, characteristic, chunk)) return
            }
            if (responses.size - 1 > index) {
                delay(25L)
            }
        }
    }

    /** Sends one notification and waits for it to leave; returns false if the rest of the response should be dropped. */
    @SuppressLint("MissingPermission")
    private suspend fun notify(
        server: BluetoothGattServer,
        client: Client,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ): Boolean {
        val address = client.device.address
        // Created before sending: onNotificationSent can arrive before notifyCharacteristicChanged returns.
        val sent = CompletableDeferred<Int>().also { client.pendingNotification = it }
        val status = runCatching { server.notifyCharacteristicChanged(client.device, characteristic, false, value) }
            .getOrElse { BluetoothStatusCodes.ERROR_UNKNOWN }
        if (status != BluetoothStatusCodes.SUCCESS) {
            log("Notify $address failed: $status", Log.WARN)
            return false
        }
        val sentStatus = withTimeoutOrNull(NOTIFICATION_TIMEOUT_MS) { sent.await() }
        return when (sentStatus) {
            BluetoothGatt.GATT_SUCCESS -> true
            null -> {
                log("Notification to $address not confirmed in ${NOTIFICATION_TIMEOUT_MS}ms", Log.WARN)
                false
            }

            else -> {
                log("Notification to $address failed: $sentStatus", Log.WARN)
                false
            }
        }
    }

    private fun log(message: String, priority: Int = Log.DEBUG) {
        serverLogs.update { (it + message).takeLast(MAX_LOG_LINES) }
        Log.println(priority, TAG, message)
    }

    private fun startInForeground() {
        createNotificationChannel()

        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(applicationInfo.icon)
            .setContentTitle("GATT Server")
            .setContentText("Running...")
            .build()
        startForeground(100, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannelCompat.Builder(
            CHANNEL,
            NotificationManagerCompat.IMPORTANCE_HIGH,
        )
            .setName("GATT Server channel")
            .setDescription("Channel for the GATT server sample")
            .build()
        NotificationManagerCompat.from(this).createNotificationChannel(channel)
    }

    @SuppressLint("MissingPermission")
    private fun sendReadResponse(device: BluetoothDevice, requestId: Int, offset: Int, value: ByteArray) {
        val server = server ?: return
        if (offset > value.size) {
            server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
        } else {
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size))
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendWriteResponse(device: BluetoothDevice, requestId: Int, responseNeeded: Boolean) {
        if (responseNeeded) {
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }
    }

    @SuppressLint("MissingPermission")
    inner class GattServerCallback : BluetoothGattServerCallback() {

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            mainHandler.post {
                if (server == null) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    startAdvertising()
                } else {
                    log("Failed to add GATT service: $status", Log.WARN)
                    stopServer()
                }
            }
        }

        override fun onConnectionStateChange(
            device: BluetoothDevice,
            status: Int,
            newState: Int,
        ) {
            when (newState) {
                // Fresh state per connection, like plugging in a newly powered adapter.
                BluetoothProfile.STATE_CONNECTED -> clients.put(device.address, Client(device))?.close()
                BluetoothProfile.STATE_DISCONNECTED -> clients.remove(device.address)?.close()
                else -> return
            }
            log("${newState.toConnectionStateString()}: ${device.name} ${device.address} (status $status), ${clients.size} client(s)")
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            clients[device.address]?.pendingNotification?.complete(status)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (characteristic.uuid == RW_UUID) {
                log("RX ${device.address}: \"${value.escaped()}\"" + if (offset != 0) " (offset $offset)" else "")
                if (!clientFor(device).enqueue(value.copyOf())) {
                    log("Response queue full, dropped \"${value.escaped()}\"", Log.WARN)
                }
            } else {
                log("Write to ${characteristic.uuid} ignored: \"${value.escaped()}\"")
            }
            sendWriteResponse(device, requestId, responseNeeded)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            log("Descriptor ${descriptor.uuid} write ${device.address}: ${value.contentToString()} (offset $offset)")

            if (descriptor.uuid == BT_NTF_UUID) {
                clientFor(device).cccd = value.copyOf()
            }
            sendWriteResponse(device, requestId, responseNeeded)
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            log("Characteristic Read request: $requestId (offset $offset)")
            sendReadResponse(device, requestId, offset, serverLogs.value.lastOrNull().orEmpty().toByteArray())
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            log("Descriptor Read request: $requestId (offset $offset)")
            val value = if (descriptor.uuid == BT_NTF_UUID) {
                clients[device.address]?.cccd ?: BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            } else {
                ByteArray(0)
            }
            sendReadResponse(device, requestId, offset, value)
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            log("MTU change request: $mtu")
            clientFor(device).mtu = mtu
        }
    }

    companion object {

        // Random UUID for our service known between the client and server to allow communication
        val SERVICE_UUID: UUID = UUID.fromString("00001110-0000-1000-8000-00805f9b34fb")

        // Same as the service but for the characteristic
        val RW_UUID: UUID = UUID.fromString("00001111-0000-1000-8000-00805f9b34fb")
        val NTF_UUID: UUID = UUID.fromString("00001112-0000-1000-8000-00805F9B34FB")
        //necessary for iOS! to be able to enable notify on characteristics
        //https://stackoverflow.com/questions/24865120/any-way-to-implement-ble-notifications-in-android-l-preview/25508053#25508053
        val BT_NTF_UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

        // A flow, not Compose state: writing a SnapshotStateList from the GATT binder threads deadlocks with recomposition.
        val serverLogs = MutableStateFlow<List<String>>(emptyList())
        val serverState = MutableStateFlow(ServerState.Stopped)

        private const val CHANNEL = "gatt_server_channel"
        private const val TAG = "ObdServer"

        private const val DEFAULT_MTU = 23
        private const val ATT_HEADER_SIZE = 3
        private const val GATT_MAX_ATTR_LEN = 512
        private const val NOTIFICATION_TIMEOUT_MS = 2000L
        private const val MAX_LOG_LINES = 1000

        /** A fresh instance per server: a service object carries the attribute handles of the server it was added to. */
        private fun createGattService() =
            BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY).also {
                it.addCharacteristic(
                    BluetoothGattCharacteristic(
                        RW_UUID,
                        BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                        BluetoothGattCharacteristic.PERMISSION_WRITE or BluetoothGattCharacteristic.PERMISSION_READ,
                    ),
                )
                it.addCharacteristic(
                    BluetoothGattCharacteristic(
                        NTF_UUID,
                        BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                        BluetoothGattCharacteristic.PERMISSION_READ,
                    ).also { ch ->
                        ch.addDescriptor(BluetoothGattDescriptor(BT_NTF_UUID, BluetoothGattDescriptor.PERMISSION_WRITE or BluetoothGattDescriptor.PERMISSION_READ))
                    },
                )
            }
    }
}

class ObdServerBinder(val service: ObdServerService) : Binder()

/** Makes the ELM327 control characters (\r, \n) visible in a single log line. */
private fun ByteArray.escaped() = decodeToString().replace("\r", "\\r").replace("\n", "\\n")

internal fun Int.toConnectionStateString() = when (this) {
    BluetoothProfile.STATE_CONNECTED -> "Connected"
    BluetoothProfile.STATE_CONNECTING -> "Connecting"
    BluetoothProfile.STATE_DISCONNECTED -> "Disconnected"
    BluetoothProfile.STATE_DISCONNECTING -> "Disconnecting"
    else -> "N/A"
}
