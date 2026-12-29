package com.example.framephone

import com.example.framephone.bluetooth.BluetoothLink
import com.example.framephone.bluetooth.CompanionSetup
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanResult
import android.companion.CompanionDeviceManager
import androidx.activity.result.IntentSenderRequest
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.framephone.link.PhoneDimensions
import com.example.framephone.link.TelemetryService
import com.example.framephone.link.TelemetryState
import com.example.framephone.tracking.ArPoseService
import com.example.framephone.tracking.ArPoseState
import com.google.ar.core.ArCoreApk
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private lateinit var store: SettingsStore
    private var notice by mutableStateOf("")
    private var connectionDetail by mutableStateOf("")
    private var pendingConnect by mutableStateOf(false)
    private var waiting = ""
    private var installRequested = false
    private var notificationsAsked = false
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        waiting = ""
        if (granted.values.all { it }) continueConnection()
        else { pendingConnect = false; notice = "Bluetooth access is required for automatic connection." }
    }
    @Suppress("DEPRECATION")
    private val companionPicker = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode != RESULT_OK) {
            waiting = ""; pendingConnect = false; notice = "Bluetooth selection cancelled."
        } else {
            val association = if (Build.VERSION.SDK_INT >= 33)
                result.data?.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, android.companion.AssociationInfo::class.java)
                else null
            val value = result.data?.getParcelableExtra<android.os.Parcelable>(CompanionDeviceManager.EXTRA_DEVICE)
            val address = association?.deviceMacAddress?.toString() ?: when (value) {
                is ScanResult -> value.device.address
                is BluetoothDevice -> value.address
                else -> null
            }
            if (address != null) bluetoothSelected(address, association?.id ?: -1)
            else if (waiting == "bluetooth_picker" && Build.VERSION.SDK_INT < 33) {
                pendingConnect = false
                waiting = ""
                notice = "No headset selected. Try pairing again."
            }
        }
    }
    private fun bluetoothSelected(address: String, id: Int) {
        if (!pendingConnect) return
        val previous = store.bluetoothAddress()
        runCatching { CompanionSetup.remember(this, address, id) }.onFailure {
            pendingConnect = false; notice = "Bluetooth setup failed: ${it.javaClass.simpleName}"
        }.onSuccess {
            if (previous != null && !previous.equals(address, true) && TelemetryState.status.running)
                command("companion_changed")
            waiting = ""
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) continueConnection()
        }
    }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        waiting = ""
        continueConnection()
    }
    private val camera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        waiting = ""
        if (granted) continueConnection() else { pendingConnect = false; notice = "Camera access is required." }
    }
    private val overlayAccess = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        waiting = ""
        if (pendingConnect) {
            if (Settings.canDrawOverlays(this)) continueConnection()
            else { pendingConnect = false; notice = "Allow display over other apps to connect." }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SettingsStore(this)
        pendingConnect = savedInstanceState?.getBoolean("pending_connect") ?: false
        waiting = savedInstanceState?.getString("waiting").orEmpty()
        installRequested = savedInstanceState?.getBoolean("install_requested") ?: false
        notificationsAsked = savedInstanceState?.getBoolean("notifications_asked") ?: false
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Screen() }
            }
        }
    }
    override fun onResume() {
        super.onResume()
        if (pendingConnect && waiting in listOf("", "arcore")) continueConnection()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pending_connect", pendingConnect)
        outState.putString("waiting", waiting)
        outState.putBoolean("install_requested", installRequested)
        outState.putBoolean("notifications_asked", notificationsAsked)
        super.onSaveInstanceState(outState)
    }

    private fun command(action: String) {
        runCatching {
            startService(Intent(this, TelemetryService::class.java).setAction(action))
        }.onFailure { notice = "Connection action failed." }
    }
    private fun connect() {
        notice = ""; connectionDetail = ""; pendingConnect = true; continueConnection()
    }
    private fun continueConnection() {
        if (!pendingConnect) return
        try {
            if (Build.VERSION.SDK_INT >= 33 && !notificationsAsked &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationsAsked = true
                waiting = "notifications"
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                waiting = "camera"
                camera.launch(Manifest.permission.CAMERA)
                return
            }
            if (!Settings.canDrawOverlays(this)) {
                waiting = "overlay"
                overlayAccess.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                return
            }
            run {
                val requiredBluetooth = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                if (requiredBluetooth.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
                    waiting = "bluetooth_permissions"; bluetoothPermission.launch(requiredBluetooth); return
                }
                if (getSystemService(BluetoothManager::class.java).adapter?.isEnabled != true) {
                    pendingConnect = false; notice = "Enable Bluetooth on the phone and headset."; return
                }
                if (!CompanionSetup.associated(this)) {
                    waiting = "bluetooth_picker"
                    CompanionSetup.associate(this, { companionPicker.launch(IntentSenderRequest.Builder(it).build()) },
                        { info -> info.deviceMacAddress?.toString()?.let { bluetoothSelected(it, info.id) } },
                        { error -> waiting = ""; pendingConnect = false; notice = error })
                    return
                }
                CompanionSetup.observe(this)
            }
            waiting = "arcore"
            if (ArCoreApk.getInstance().requestInstall(this, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                installRequested = true
                return
            }
            waiting = ""
            pendingConnect = false
            // Arm camera access while visible. The worker opens the camera only
            // after authentication; reconnects never try to launch an activity.
            startForegroundService(Intent(this, ArPoseService::class.java).setAction("realign"))
            startForegroundService(Intent(this, TelemetryService::class.java).setAction("start"))
        } catch (error: Exception) {
            pendingConnect = false
            waiting = ""
            stopService(Intent(this, ArPoseService::class.java))
            notice = "Unable to start tracking. See Details."
            connectionDetail = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
        }
    }
    private fun openLink(url: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    @Composable
    private fun Screen() {
        val saved = remember { store.dimensions() }
        var width by rememberSaveable { mutableStateOf(saved?.widthMm?.toString().orEmpty()) }
        var height by rememberSaveable { mutableStateOf(saved?.heightMm?.toString().orEmpty()) }
        var details by rememberSaveable { mutableStateOf(false) }
        var about by remember { mutableStateOf(false) }
        var touchHelp by remember { mutableStateOf(false) }
        var tracking by remember { mutableStateOf(ArPoseState.status) }
        var trackingDetail by remember { mutableStateOf("") }
        var trackingReady by remember { mutableStateOf(false) }
        var timedOut by remember { mutableStateOf(false) }
        var bluetoothFailure by remember { mutableStateOf(BluetoothLink.lastFailure) }
        var bluetoothStatus by remember { mutableStateOf(BluetoothLink.status) }
        var verification by remember { mutableStateOf(BluetoothLink.verification) }
        var remembered by remember { mutableStateOf(store.pairedName()) }
        var hasHeadset by remember { mutableStateOf(store.hasHeadset()) }
        var overlayAllowed by remember { mutableStateOf(Settings.canDrawOverlays(this)) }
        var setup by rememberSaveable { mutableStateOf(false) }
        var confirmForget by remember { mutableStateOf(false) }
        LaunchedEffect(pendingConnect) {
            if (pendingConnect) {
                delay(120_000)
                pendingConnect = false
                waiting = ""
                notice = "Setup timed out. Tap Connect to try again."
            }
        }
        LaunchedEffect(Unit) {
            while (true) {
                tracking = ArPoseState.status
                bluetoothStatus = BluetoothLink.status
                bluetoothFailure = BluetoothLink.lastFailure
                verification = BluetoothLink.verification
                remembered = store.pairedName()
                hasHeadset = store.hasHeadset()
                trackingDetail = ArPoseState.detail
                trackingReady = ArPoseState.running && !ArPoseState.failed
                timedOut = ArPoseState.overlayTimedOut
                overlayAllowed = Settings.canDrawOverlays(this@MainActivity)
                delay(250)
            }
        }
        val status = TelemetryState.status
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("FramePhone", style = MaterialTheme.typography.headlineLarge)
            Text(when {
                verification != null -> "Confirm your headset"
                pendingConnect -> "Setting up your headset…"
                !status.running -> if (hasHeadset) "Ready to connect" else "Pair your Steam Frame"
                !status.connected -> "Looking for your headset…"
                timedOut || !trackingReady -> "Connected · Tracking paused"
                status.mirroring -> "Sharing your screen"
                else -> "Connected"
            }, style = MaterialTheme.typography.headlineSmall)
            if (verification == null) Text(when {
                !status.running && !hasHeadset -> "Open FramePhone on Steam Frame. Enter your phone’s outside dimensions, then allow Bluetooth, camera and overlay access for tracking."
                !status.running -> "Open FramePhone on your headset and use the same Wi-Fi."
                !status.connected -> "Keep Bluetooth on and connect both devices to the same Wi-Fi. If pairing stopped, disconnect and try again."
                timedOut || !trackingReady -> "Tap Retry tracking, then hold your phone in front of the headset."
                status.mirroring -> "Disconnect to stop sharing with your headset."
                else -> "Put on the headset and hold your unlocked phone in view."
            })
            if (!status.running && (!hasHeadset || details)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DimensionField("Width (mm)", width, Modifier.weight(1f)) { width = it }
                    DimensionField("Height (mm)", height, Modifier.weight(1f)) { height = it }
                }
            }
            if (pendingConnect) TextButton(onClick = { pendingConnect = false; waiting = "" }) { Text("Cancel setup") }
            Button(onClick = {
                if (status.running) {
                    pendingConnect = false; waiting = ""
                    command("stop")
                } else {
                    runCatching { store.save(PhoneDimensions(width.replace(',', '.').toDouble(), height.replace(',', '.').toDouble())) }
                        .onSuccess { connect() }.onFailure { notice = "Enter a valid width and height." }
                }
            }, enabled = status.running || !pendingConnect, modifier = Modifier.fillMaxWidth()) {
                Text(if (status.running) "Disconnect" else if (pendingConnect) "Connecting…" else if (!hasHeadset) "Pair headset" else "Connect")
            }
            verification?.let { request ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Verify connection", style = MaterialTheme.typography.titleMedium)
                        Text(request.code, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace)
                        Text(if (request.approved) "Waiting for headset approval" else "Check that both screens show the same code.")
                        if (!request.approved) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(onClick = { BluetoothLink.confirm(request.id, true) }) { Text("Codes match") }
                            TextButton(onClick = { BluetoothLink.confirm(request.id, false) }) { Text("Reject") }
                        }
                    }
                }
            }
            if (status.connected) {
                TextButton(onClick = { setup = !setup }) { Text(if (setup) "Hide setup" else "Set up wireless mirroring") }
                if (setup) Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Wireless debugging gives the headset broad access to your phone. Only pair your own headset on trusted Wi-Fi.")
                        Text("1. In Settings, open About phone and tap Build number seven times to enable Developer options.")
                        Text("2. Open Developer options → Wireless debugging. Turn it on, then choose Pair device with pairing code.")
                        Text("3. On Steam Frame, choose Set up mirroring. Enter the port after the colon and the six-digit code.")
                        Text("To revoke access, select the headset in Wireless debugging and tap Forget.")
                        Button(onClick = {
                            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                                .onFailure { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                        }) { Text("Open developer settings") }
                    }
                }
            }
            if (notice.isNotEmpty()) Text(notice, color = MaterialTheme.colorScheme.error)
            if (status.running && !overlayAllowed) {
                TextButton(onClick = {
                    overlayAccess.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }) { Text("Allow overlay") }
            }
            if (status.running && (!trackingReady || timedOut)) {
                TextButton(onClick = { connect() }) { Text("Retry tracking") }
            }
            TextButton(onClick = { details = !details }) { Text(if (details) "Hide details" else "Details") }
            if (details) {
                Text(status.message)
                Text(bluetoothStatus)
                Text(tracking)
                if (hasHeadset) TextButton(onClick = { confirmForget = true }) { Text("Forget headset") }
                if (bluetoothFailure.isNotEmpty()) Text("Last Bluetooth error: $bluetoothFailure")
                if (status.address.isNotEmpty()) Text("IP: ${status.address}")
                remembered?.let { Text("Headset: $it") }
                if (connectionDetail.isNotEmpty()) Text(connectionDetail)
                if (trackingDetail.isNotEmpty()) Text(trackingDetail)
                TextButton(onClick = { touchHelp = true }) { Text("Touch indicators") }
                TextButton(onClick = { about = true }) { Text("About") }
            }
        }
        if (confirmForget) AlertDialog(onDismissRequest = { confirmForget = false },
            title = { Text("Forget headset?") },
            text = { Text("Pair again to reconnect. Also remove the headset in Wireless debugging to revoke debugging access.") },
            confirmButton = { TextButton(onClick = {
                confirmForget = false
                pendingConnect = false
                waiting = ""
                command("forget")
            }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } })
        if (touchHelp) AlertDialog(onDismissRequest = { touchHelp = false }, title = { Text("Show touches") },
            text = { Text("Enable Show taps in Android Developer options. Touch circles also appear in the screen stream. If Developer options is hidden, tap About phone → Build number seven times. This setting applies across the phone.") },
            confirmButton = { TextButton(onClick = {
                touchHelp = false
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                    .onFailure { runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) } }
            }) { Text("Open settings") } },
            dismissButton = { TextButton(onClick = { touchHelp = false }) { Text("Close") } })
        if (about) AlertDialog(onDismissRequest = { about = false }, title = { Text("FramePhone") },
            text = { Column {
                Text("Tracking uses Google ARCore, subject to Google's Terms of Service and Privacy Policy.")
                TextButton(onClick = { openLink("https://policies.google.com/terms") }) { Text("Google terms") }
                TextButton(onClick = { openLink("https://policies.google.com/privacy") }) { Text("Privacy policy") }
            } }, confirmButton = { TextButton(onClick = { about = false }) { Text("Close") } })
    }
}

@Composable
private fun DimensionField(label: String, value: String, modifier: Modifier, change: (String) -> Unit) {
    OutlinedTextField(value, change, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = modifier)
}
