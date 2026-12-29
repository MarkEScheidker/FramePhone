package com.example.framephone.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.example.framephone.SettingsStore
import org.json.JSONObject
import java.security.SecureRandom
import java.util.ArrayDeque
import javax.net.ssl.SSLContext

/** Bluetooth is a byte transport. TLS and explicit hash approval establish app trust. */
object BluetoothLink {
    data class Verification(val id: String, val code: String, val approved: Boolean = false)
    @Volatile var status = "Bluetooth disconnected"
        internal set
    @Volatile var lastFailure = ""
        internal set
    @Volatile var verification: Verification? = null
        internal set
    private var client: BleClient? = null

    @Synchronized fun start(context: Context, bondLost: () -> Unit = {}) {
        if (client != null || context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
        val address = SettingsStore(context).bluetoothAddress() ?: return
        client = BleClient(context.applicationContext, address, bondLost)
    }
    @Synchronized fun close() {
        client?.close(); client = null; verification = null
        status = "Bluetooth disconnected"
    }
    @Synchronized fun retryConnection() { client?.refreshRoute() }
    @Synchronized fun identity(tls: SSLContext, pin: String, host: String) { client?.identity(tls, pin, host) }
    @Synchronized fun confirm(id: String, accepted: Boolean) { client?.confirm(id, accepted) }
}

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private class BleClient(private val context: Context, private val address: String,
                        private val bondLost: () -> Unit) {
    private val worker = HandlerThread("phone-bluetooth").apply { start() }
    private val handler = Handler(worker.looper)
    private val store = SettingsStore(context)
    @Volatile private var closed = false
    private var blocked = false
    private var gatt: BluetoothGatt? = null
    private var control: BluetoothGattCharacteristic? = null
    private var tlsContext: SSLContext? = null
    private var tls: BluetoothTls? = null
    private var pin = ""
    private var host = ""
    private var sentHost = ""
    private var authenticated = false
    private var nonce = ""
    private var phoneApproved = false
    private var frameApproved = false
    private var credentialSent = false
    private var flight: String? = null
    private var flightAt = 0L
    private var retryAt = 0L
    private var readAt = 0L
    private var mtu = 23
    private var messageId = 0
    private val writes = ArrayDeque<ByteArray>()

    fun identity(context: SSLContext, identity: String, endpoint: String) { handler.post {
        tlsContext = context; pin = identity; host = endpoint
    } }
    fun refreshRoute() { handler.post { sentHost = ""; readAt = 0 } }
    fun confirm(id: String, accepted: Boolean) { handler.post {
        val request = BluetoothLink.verification
        if (closed || request?.id != id || request.approved) return@post
        phoneApproved = accepted
        BluetoothLink.verification = if (accepted) request.copy(approved = true) else null
        send(JSONObject().put("op", "confirm").put("accepted", accepted))
        if (accepted) {
            BluetoothLink.status = "Waiting for headset verification"
            finishEnrollment()
        } else {
            blocked = true
            BluetoothLink.status = "Verification declined"
        }
    } }

    private fun begin(operation: String) { flight = operation; flightAt = SystemClock.elapsedRealtime() }
    private fun release() {
        runCatching { gatt?.disconnect() }; runCatching { gatt?.close() }
        gatt = null; control = null; tls = null; flight = null
        writes.clear(); mtu = 23; authenticated = false
        sentHost = ""; nonce = ""
        phoneApproved = false; frameApproved = false; credentialSent = false
        if (!closed) BluetoothLink.verification = null
    }
    private fun fail(message: String, stop: Boolean = false) {
        if (closed) return
        BluetoothLink.lastFailure = message
        release(); blocked = blocked || stop; retryAt = SystemClock.elapsedRealtime()+1500
        BluetoothLink.status = if (blocked) message else "Bluetooth reconnecting"
        bondLost()
    }
    private fun send(message: JSONObject) {
        tls?.send(byteArrayOf(0)+message.toString().toByteArray(Charsets.UTF_8)) ?: error("TLS unavailable")
        flush()
    }
    private fun flush() {
        val bytes = tls?.take() ?: return
        if (bytes.isNotEmpty()) writes.addAll(BleProtocol.fragments(bytes, mtu, ++messageId))
    }
    private fun finishEnrollment() {
        if (!phoneApproved || !frameApproved || credentialSent) return
        store.prepareBluetoothEnrollment()
        credentialSent = true
        send(JSONObject().put("op", "paired").put("credential", store.pendingBluetoothCredential()))
    }
    private fun ready() {
        authenticated = true
        BluetoothLink.verification = null
        BluetoothLink.lastFailure = ""
        BluetoothLink.status = "Bluetooth secure — Wi-Fi connecting"
        send(JSONObject().put("op", "ready").put("host", host))
        sentHost = host
    }
    private fun message(bytes: ByteArray) {
        require(bytes.isNotEmpty() && bytes[0] == 0.toByte())
        val value = JSONObject(bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8))
        when (value.getString("op")) {
            "hello" -> {
                require(value.getInt("version") == 2)
                if (value.getString("mode") == "reconnect") {
                    val credential = value.getString("credential")
                    if (store.authenticates(credential)) {
                        if (store.pendingBluetoothCredential() == credential) store.bluetoothEnrollmentAccepted()
                        else store.cancelBluetoothEnrollment()
                        ready()
                    } else send(JSONObject().put("op", "pair_required"))
                } else {
                    require(value.getString("mode") == "pair")
                    authenticated = false
                    store.cancelBluetoothEnrollment()
                    nonce = value.getString("nonce")
                    val phoneNonce = BleProtocol.hex(ByteArray(32).also { SecureRandom().nextBytes(it) })
                    BluetoothLink.verification = BluetoothLink.Verification(nonce, BluetoothTls.code(pin, nonce, phoneNonce))
                    phoneApproved = false; frameApproved = false; credentialSent = false
                    BluetoothLink.status = "Compare the code on both devices"
                    send(JSONObject().put("op", "verification").put("nonce", phoneNonce))
                }
            }
            "confirm" -> {
                frameApproved = value.getBoolean("accepted")
                if (!frameApproved) fail("Headset declined verification", stop = true) else finishEnrollment()
            }
            "enrolled" -> {
                check(!authenticated && phoneApproved && frameApproved && credentialSent)
                store.bluetoothEnrollmentAccepted()
                ready()
            }
            else -> error("Unexpected Bluetooth message")
        }
    }

    private val bondChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                else intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            if (!device?.address.equals(address, true)) return
            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            handler.post {
                if (closed) return@post
                when (state) {
                    BluetoothDevice.BOND_BONDED -> { if (flight == "bond") flight = null; retryAt = 0 }
                    BluetoothDevice.BOND_NONE -> fail("Bluetooth pairing ended. Disconnect to try again.", stop = true)
                }
            }
        }
    }
    private val callback = object : BluetoothGattCallback() {
        private fun current(value: BluetoothGatt, operation: String, block: () -> Unit) = handler.post {
            if (!closed && gatt === value) runCatching(block).onFailure {
                fail("Secure Bluetooth failed during $operation (${it.javaClass.simpleName})")
            }
        }
        override fun onConnectionStateChange(value: BluetoothGatt, status: Int, state: Int) { current(value, "connection") {
            if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) fail("Bluetooth disconnected ($status)")
            else if (state == BluetoothProfile.STATE_CONNECTED) {
                begin("services")
                if (!value.discoverServices()) fail("Bluetooth service discovery failed")
            }
        } }
        override fun onServicesDiscovered(value: BluetoothGatt, status: Int) { current(value, "service discovery") {
            if (flight != "services") return@current
            val service = value.getService(BleProtocol.SERVICE)
            control = service?.getCharacteristic(BleProtocol.CONTROL)
            if (status != 0 || control == null) fail("FramePhone Bluetooth service unavailable")
            else {
                value.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                begin("mtu"); if (!value.requestMtu(517)) flight = null
            }
        } }
        override fun onMtuChanged(value: BluetoothGatt, size: Int, status: Int) { current(value, "MTU negotiation") {
            if (status == 0) mtu = size.coerceIn(23, 517)
            if (flight == "mtu") flight = null
        } }
        private fun read(value: BluetoothGatt, characteristic: BluetoothGattCharacteristic, bytes: ByteArray, status: Int) { current(value, "TLS read") {
            if (characteristic.uuid != BleProtocol.CONTROL || flight != "read") return@current
            flight = null
            if (status != 0) fail("Bluetooth read failed ($status)")
            else {
                tls!!.receive(bytes).forEach { message(it) }
                flush()
            }
        } }
        override fun onCharacteristicRead(value: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            read(value, characteristic, characteristic.value ?: byteArrayOf(), status)
        override fun onCharacteristicRead(value: BluetoothGatt, characteristic: BluetoothGattCharacteristic, bytes: ByteArray, status: Int) =
            read(value, characteristic, bytes, status)
        override fun onCharacteristicWrite(value: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) { current(value, "Bluetooth write") {
            if (flight != "write") return@current
            flight = null
            if (status != 0) fail("Bluetooth write failed ($status)")
        } }
    }
    private fun write(characteristic: BluetoothGattCharacteristic, bytes: ByteArray): Boolean {
        val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        return if (Build.VERSION.SDK_INT >= 33) gatt!!.writeCharacteristic(characteristic, bytes, type) == BluetoothStatusCodes.SUCCESS
        else { characteristic.writeType = type; characteristic.value = bytes; gatt!!.writeCharacteristic(characteristic) }
    }
    private val tick = object : Runnable {
        override fun run() {
            if (closed) return
            var operation = "connection"
            runCatching {
                val now = SystemClock.elapsedRealtime()
                if (flight != null && now-flightAt > if (flight == "bond") 90000 else if (flight == "mtu") 2000 else 10000) {
                    if (flight == "mtu") flight = null else fail("Bluetooth connection timed out", stop = flight == "bond")
                }
                if (!blocked && gatt == null && flight == null && now >= retryAt) {
                    val adapter = context.getSystemService(BluetoothManager::class.java).adapter
                    if (adapter?.isEnabled == true) {
                        val device = adapter.getRemoteDevice(address)
                        if (device.bondState == BluetoothDevice.BOND_BONDED) {
                            begin("connect")
                            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                            BluetoothLink.status = "Bluetooth connecting"
                        } else {
                            begin("bond")
                            BluetoothLink.status = "Pairing over Bluetooth"
                            if (device.bondState == BluetoothDevice.BOND_NONE) {
                                store.resetApplicationTrust()
                                if (!device.createBond()) fail("Could not start Bluetooth pairing", stop = true)
                            }
                        }
                    } else retryAt = now+2000
                }
                operation = "TLS setup"
                if (control != null && tls == null && tlsContext != null) tls = BluetoothTls(tlsContext!!)
                if (flight == null && control != null && tls != null) {
                    if (writes.isNotEmpty()) {
                        operation = "Bluetooth write"
                        begin("write")
                        if (!write(control!!, writes.removeFirst())) fail("Bluetooth write busy")
                    } else if (!blocked && authenticated && sentHost != host) {
                        operation = "secure route update"
                        send(JSONObject().put("op", "route").put("host", host)); sentHost = host
                    } else if (!blocked && now >= readAt) {
                        operation = "Bluetooth read"
                        readAt = now+if (authenticated) 500 else 100
                        begin("read")
                        if (gatt?.readCharacteristic(control) != true) fail("Bluetooth read busy")
                    }
                }
            }.onFailure { fail("Secure Bluetooth failed during $operation (${it.javaClass.simpleName})") }
            handler.postDelayed(this, if (writes.isNotEmpty()) 4 else 50)
        }
    }
    init {
        ContextCompat.registerReceiver(context, bondChanges, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        handler.post(tick)
    }
    fun close() {
        closed = true
        handler.post {
            release()
            context.unregisterReceiver(bondChanges)
            handler.removeCallbacksAndMessages(null); worker.quitSafely()
        }
    }
}
