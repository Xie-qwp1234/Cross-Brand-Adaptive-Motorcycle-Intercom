package org.rideintercom.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.rideintercom.IntercomService
import org.rideintercom.IntercomState
import org.rideintercom.SessionMode
import org.rideintercom.SessionStatus
import org.rideintercom.link.DeviceCapabilities
import org.rideintercom.link.Endpoint
import org.rideintercom.link.Invitation
import org.rideintercom.link.TransportKind
import org.rideintercom.link.checkAwareAttachment
import org.rideintercom.link.visibleIpNetworks
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xFFBAF383), onPrimary = Color(0xFF163500),
                background = Color(0xFF101514), surface = Color(0xFF19211E),
                onSurface = Color(0xFFE9EEE9), onSurfaceVariant = Color(0xFFBBC8BF),
            )) {
                Surface { Intercom() }
            }
        }
    }

    @Composable
    private fun Intercom() {
        val state by SessionStatus.state.collectAsStateWithLifecycle()
        var mode by remember { mutableStateOf(SessionMode.PEER_MESH) }
        var invite by remember { mutableStateOf("") }
        var internet by remember { mutableStateOf("") }
        var local by remember { mutableStateOf("") }
        var stun by remember { mutableStateOf("") }
        var turn by remember { mutableStateOf("") }
        var turnUser by remember { mutableStateOf("") }
        var turnPassword by remember { mutableStateOf("") }
        var showIce by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var pending by remember { mutableStateOf<Intent?>(null) }
        var capabilities by remember { mutableStateOf(DeviceCapabilities.detect(this)) }
        var networkCheck by remember { mutableStateOf<String?>(null) }
        var checkingNetwork by remember { mutableStateOf(false) }
        val uiScope = rememberCoroutineScope()

        fun runNetworkCheck(attach: Boolean) {
            checkingNetwork = true
            uiScope.launch {
                try {
                    val status = if (attach) checkAwareAttachment(this@MainActivity) + "\n" else ""
                    networkCheck = status + visibleIpNetworks(this@MainActivity)
                } finally {
                    checkingNetwork = false
                }
            }
        }

        val wifiPermissions = if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            else listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        val awarePermission = wifiPermissions.last()
        val networkPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            runNetworkCheck(attach = checkSelfPermission(awarePermission) == PackageManager.PERMISSION_GRANTED)
        }

        fun launch(intent: Intent) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                runCatching { startForegroundService(intent) }.onFailure { error = "無法啟動通話服務" }
            } else {
                error = "需要麥克風權限才能開始"
            }
        }

        val permissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) {
            pending?.let(::launch)
            pending = null
            capabilities = DeviceCapabilities.detect(this)
        }

        Column(
            modifier = Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("騎行對講", style = MaterialTheme.typography.headlineLarge)
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(state.message, color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.titleMedium)
                    if (state.active) CallDetails(state)
                }
            }
            if (state.active) {
                state.invitation?.let { code ->
                    OutlinedButton(onClick = {
                        getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("騎行對講房間邀請碼", code).apply {
                                description.extras = android.os.PersistableBundle().apply {
                                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                                }
                            })
                    }) { Text("複製房間邀請碼") }
                }
                for (device in state.directDevices) {
                    OutlinedButton(onClick = { control(IntercomService.DIRECT_PEER, device.address) }) {
                        val medium = if (state.mode?.rideRoom == true) "藍牙連接" else "連接"
                        Text("$medium ${device.name} · ${device.address}")
                    }
                }
                if (state.rideInternetAvailable && state.localPeerCount == 0) {
                    OutlinedButton(onClick = { control(IntercomService.RIDE_INTERNET) }) {
                        Text("透過網路加入")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { control(IntercomService.STOP) }) { Text("結束") }
                    if (state.mode == SessionMode.PROBE) {
                        OutlinedButton(onClick = { control(IntercomService.TONE) }) { Text("播放測試音") }
                    } else {
                        OutlinedButton(onClick = { control(IntercomService.MUTE) }) {
                            Text(if (state.muted) "取消靜音" else "麥克風靜音")
                        }
                    }
                }
            } else {
                ModePicker(mode) { mode = it; error = null }
                if (mode != SessionMode.PROBE) {
                    if (mode == SessionMode.PEER_MESH) {
                        Text("每人用同一份邀請碼開始。附近手機先互相配對。需要遠距橋接的手機才需填網路端點。")
                    } else if (mode.rideRoom) {
                        Text("附近騎士先配對主機或已加入的中繼手機。遠方騎士使用相同的網路訊號端點。")
                    }
                    Field(invite, { invite = it }, "房間邀請碼", secret = true)
                    if (mode != SessionMode.RIDE_JOIN) {
                        TextButton(onClick = { invite = Invitation.create().code() }) { Text("產生新邀請碼") }
                    }
                    if (mode == SessionMode.LOCAL_JOIN) Field(local, { local = it }, "離線訊號端點 ws://IP:8765")
                    Field(internet, { internet = it }, when {
                        mode.rideRoom -> "遠距訊號伺服器 wss://（選填）"
                        mode == SessionMode.INTERNET -> "訊號伺服器 wss://"
                        else -> "備援訊號伺服器 wss://（選填）"
                    })
                    if (mode == SessionMode.INTERNET || internet.isNotBlank()) {
                        TextButton(onClick = { showIce = !showIce }) {
                            Text(if (showIce) "收合 STUN / TURN" else "設定 STUN / TURN")
                        }
                        if (showIce) {
                            Field(stun, { stun = it }, "STUN URI")
                            Field(turn, { turn = it }, "TURN URI")
                            if (turn.isNotBlank()) {
                                Field(turnUser, { turnUser = it }, "TURN 帳號")
                                Field(turnPassword, { turnPassword = it }, "TURN 短效憑證", secret = true)
                            }
                        }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Button(onClick = {
                    error = null
                    val valid = runCatching {
                        if (mode != SessionMode.PROBE) {
                            Invitation.parse(invite)
                            if (mode == SessionMode.INTERNET || internet.isNotBlank())
                                Endpoint(TransportKind.INTERNET, internet.trim())
                            if (mode == SessionMode.LOCAL_JOIN)
                                Endpoint(TransportKind.LOCAL_LAN, local.trim())
                        }
                    }
                    if (valid.isFailure) {
                        error = valid.exceptionOrNull()?.message ?: "請確認連線設定"
                    } else {
                        val intent = Intent(this@MainActivity, IntercomService::class.java)
                            .setAction(IntercomService.START).putExtra("mode", mode.name)
                            .putExtra("code", invite).putExtra("internet", internet).putExtra("local", local)
                            .putExtra("stun", stun).putExtra("turn", turn).putExtra("turnUser", turnUser)
                            .putExtra("turnPassword", turnPassword)
                        val permissions = buildList {
                            add(Manifest.permission.RECORD_AUDIO)
                            if (capabilities.bluetooth) add(Manifest.permission.BLUETOOTH_CONNECT)
                            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                            if (mode in listOf(SessionMode.HOTSPOT_HOST, SessionMode.DIRECT_HOST, SessionMode.DIRECT_JOIN)) {
                                addAll(wifiPermissions)
                            }
                        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                        if (permissions.isEmpty()) launch(intent) else {
                            pending = intent
                            permissionLauncher.launch(permissions.toTypedArray())
                        }
                    }
                }, enabled = pending == null, modifier = Modifier.fillMaxWidth()) {
                    Text(if (mode == SessionMode.PROBE) "開始音訊驗證" else "開始通話")
                }
                HorizontalDivider()
                Text("裝置能力", style = MaterialTheme.typography.titleMedium)
                Text("藍牙 ${if (capabilities.bluetooth) "支援" else "未宣告"} · " +
                    "LE Audio ${if (capabilities.leAudio) "耳機可選用" else "目前未列出耳機"}")
                Text("Wi-Fi Direct ${if (capabilities.wifiDirect) "支援" else "未宣告"} · " +
                    "Wi-Fi Aware ${when {
                        capabilities.awareAvailable -> "目前可用"
                        capabilities.wifiAware -> "目前不可用"
                        else -> "未宣告"
                    }}")
                TextButton(onClick = {
                    capabilities = DeviceCapabilities.detect(this@MainActivity)
                    if (capabilities.wifiAware && checkSelfPermission(awarePermission) != PackageManager.PERMISSION_GRANTED) {
                        networkPermission.launch(wifiPermissions.toTypedArray())
                    } else runNetworkCheck(attach = capabilities.wifiAware)
                }, enabled = !checkingNetwork) { Text("檢查 Wi-Fi Aware 與並行網路") }
                networkCheck?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }

    private fun control(action: String, address: String? = null) {
        startService(Intent(this, IntercomService::class.java).setAction(action).putExtra("address", address))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModePicker(mode: SessionMode, select: (SessionMode) -> Unit) {
    val modes = mapOf(
        SessionMode.PEER_MESH to "無主機騎行 Mesh · 藍牙／網路",
        SessionMode.RIDE_HOST to "建立固定主機房間",
        SessionMode.RIDE_JOIN to "加入固定主機房間",
        SessionMode.PROBE to "耳機音訊驗證",
        SessionMode.INTERNET to "網際網路通話",
        SessionMode.LOCAL_JOIN to "加入離線房間",
        SessionMode.HOTSPOT_HOST to "建立手機熱點",
        SessionMode.DIRECT_HOST to "建立 Wi-Fi Direct 群組",
        SessionMode.DIRECT_JOIN to "加入 Wi-Fi Direct 群組",
    )
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded, { expanded = it }) {
        OutlinedTextField(modes.getValue(mode), {}, readOnly = true,
            label = { Text("通訊模式") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth())
        ExposedDropdownMenu(expanded, { expanded = false }) {
            modes.forEach { (value, label) ->
                DropdownMenuItem(text = { Text(label) }, onClick = { select(value); expanded = false })
            }
        }
    }
}

@Composable
private fun Field(value: String, change: (String) -> Unit, label: String, secret: Boolean = false) {
    OutlinedTextField(value, change, label = { Text(label) }, singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation()
        else androidx.compose.ui.text.input.VisualTransformation.None,
        modifier = Modifier.fillMaxWidth())
}

@Composable
private fun CallDetails(state: IntercomState) {
    Text("通話路由  ${state.route}")
    Text("麥克風  ${state.microphone}")
    if (state.mode == SessionMode.PROBE || state.mode?.rideRoom == true) Text("實際輸出  ${state.speaker}")
    Text(state.effects)
    if (state.muted) Text("麥克風已靜音")
    state.microphoneLevel?.let { level ->
        LinearProgressIndicator(progress = { level / 100f }, modifier = Modifier.fillMaxWidth())
        Text("麥克風 RMS $level% · 累計取樣 ${state.sampledSeconds} 秒")
    }
    state.localDetails?.let { Text(it) }
    state.signalingPath?.let { path ->
        val label = when (path) {
            "INTERNET" -> "網際網路"
            "BLUETOOTH" -> "藍牙 Mesh"
            "HYBRID" -> "藍牙＋網際網路"
            "WIFI_DIRECT" -> "Wi-Fi Direct"
            "HOTSPOT" -> "手機熱點"
            else -> "區域網路"
        }
        Text("${if (state.mode?.rideRoom == true) "語音路徑" else "訊號路徑"}  $label")
    }
    state.peers.forEach {
        val connectionLabel = when (it.connection) {
            "CONNECTED" -> "已連線"
            "FAILED" -> "連線失敗"
            "DISCONNECTED", "CLOSED" -> "已中斷"
            else -> "連線中"
        }
        Text("${it.id.take(6)} · $connectionLabel${it.path?.let { path -> " · $path" }.orEmpty()}")
        Text("RTT ${it.roundTripMs.metric("ms")} · Jitter ${it.jitterMs.metric("ms")} · 遺失 ${it.lossPercent.metric("%")}",
            style = MaterialTheme.typography.bodySmall)
    }
}

private fun Double?.metric(unit: String): String = this?.let {
    String.format(Locale.getDefault(), "%.1f %s", it, unit)
} ?: "—"
