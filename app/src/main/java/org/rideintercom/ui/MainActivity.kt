package org.rideintercom.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.rideintercom.BuildConfig
import org.rideintercom.IntercomService
import org.rideintercom.IntercomState
import org.rideintercom.SessionMode
import org.rideintercom.SessionStatus
import org.rideintercom.link.Invitation
import org.rideintercom.link.normalizeRiderName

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
                Surface(Modifier.fillMaxSize()) { RidingRooms() }
            }
        }
    }

    @Composable
    private fun RidingRooms() {
        val state by SessionStatus.state.collectAsStateWithLifecycle()
        var joining by remember { mutableStateOf(false) }
        var invitation by remember { mutableStateOf("") }
        var message by remember { mutableStateOf<String?>(null) }
        var pendingCode by rememberSaveable { mutableStateOf<String?>(null) }
        var makeVisible by rememberSaveable { mutableStateOf(false) }
        var visibilityError by remember { mutableStateOf(false) }

        val visibility = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            visibilityError = it.resultCode <= 0
        }
        fun requestVisibility() {
            val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
            visibilityError = runCatching { visibility.launch(intent) }.isFailure
        }
        LaunchedEffect(state.localPeerId, makeVisible) {
            if (state.localPeerId != null && makeVisible) {
                makeVisible = false
                if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED) {
                    requestVisibility()
                }
            }
        }
        val profile = remember { getSharedPreferences("rider_profile", MODE_PRIVATE) }
        var riderName by remember { mutableStateOf(profile.getString("display_name", "").orEmpty()) }
        var nameDraft by rememberSaveable { mutableStateOf<String?>(null) }

        fun saveName(name: String) {
            riderName = normalizeRiderName(name)
            profile.edit().putString("display_name", riderName).apply()
            if (state.active) {
                val update = Intent(this, IntercomService::class.java).setAction(IntercomService.UPDATE_NAME)
                    .putExtra(IntercomService.EXTRA_DISPLAY_NAME, riderName)
                startService(update)
            }
            nameDraft = null
        }

        nameDraft?.let { draft ->
            AlertDialog(
                onDismissRequest = { nameDraft = null },
                title = { Text("自訂使用者名稱") },
                text = {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { if (it.length <= 256) nameDraft = it },
                        label = { Text("顯示名稱") },
                        supportingText = { Text("同房間的騎士可看到。留空使用預設名稱。") },
                        singleLine = true,
                    )
                },
                confirmButton = { TextButton(onClick = { saveName(draft) }) { Text("儲存") } },
                dismissButton = { TextButton(onClick = { nameDraft = null }) { Text("取消") } },
            )
        }

        fun startRoom(code: String) {
            visibilityError = false
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                message = "需要麥克風權限才能開始"
                makeVisible = false
                return
            }
            val intent = Intent(this, IntercomService::class.java).setAction(IntercomService.START)
                .putExtra("mode", SessionMode.PEER_MESH.name).putExtra("code", code)
                .putExtra(IntercomService.EXTRA_DISPLAY_NAME, riderName)
            runCatching { startForegroundService(intent) }.onSuccess {
                joining = false
                invitation = ""
            }.onFailure {
                makeVisible = false
                message = "無法啟動通話服務"
            }
        }

        val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val code = pendingCode
            pendingCode = null
            if (code != null) startRoom(code)
        }

        fun openRoom(code: String, created: Boolean = false) {
            message = null
            val invite = runCatching { Invitation.parse(code) }.getOrElse {
                message = "請確認房間邀請碼"
                return
            }
            val hasBluetooth = packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)
            makeVisible = created && hasBluetooth && invite.unpairedService != null
            val required = buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (hasBluetooth) {
                    add(Manifest.permission.BLUETOOTH_CONNECT)
                    if (invite.unpairedService != null) {
                        add(Manifest.permission.BLUETOOTH_SCAN)
                        add(Manifest.permission.BLUETOOTH_ADVERTISE)
                    }
                }
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (required.isEmpty()) startRoom(invite.code()) else {
                pendingCode = invite.code()
                permissions.launch(required.toTypedArray())
            }
        }

        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.TopCenter,
        ) {
            val actionsInRow = roomActionsInRow(
                (minOf(maxWidth, 640.dp) - 44.dp).value,
                LocalDensity.current.fontScale,
            )
            Column(
                modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("騎行對講", style = MaterialTheme.typography.headlineLarge)
                if (state.active) {
                    val canBeFound = remember(state.invitation) {
                        state.invitation?.let { Invitation.parse(it).unpairedService != null } == true &&
                            packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)
                    }
                    ActiveRoom(state, actionsInRow, editName = { nameDraft = riderName },
                        makeVisible = if (canBeFound) ::requestVisibility else null,
                        visibilityError = visibilityError)
                } else {
                    if (state.message != "待機") Text(state.message)
                    TextButton(onClick = { nameDraft = riderName }) {
                        Text("名稱 · ${riderName.ifBlank { "騎士" }}（編輯）")
                    }
                    Text("建立或加入同一個房間，App 會自動選擇附近藍牙或網路。")
                    if (BuildConfig.HOSTED_SIGNAL_URL.isBlank()) Text("此測試版本只開放藍牙通話。")
                    if (joining) {
                        OutlinedTextField(
                            value = invitation,
                            onValueChange = { invitation = it; message = null },
                            label = { Text("房間邀請碼") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = { openRoom(invitation) },
                            enabled = invitation.isNotBlank() && pendingCode == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("加入房間") }
                        TextButton(onClick = { joining = false; invitation = ""; message = null },
                            enabled = pendingCode == null) { Text("返回") }
                    } else {
                        RoomActions(
                            inRow = actionsInRow,
                            first = { modifier ->
                                Button(onClick = { openRoom(Invitation.create().code(), created = true) },
                                    enabled = pendingCode == null, modifier = modifier) { Text("建立房間") }
                            },
                            second = { modifier ->
                                OutlinedButton(onClick = { joining = true; message = null },
                                    enabled = pendingCode == null, modifier = modifier) { Text("加入房間") }
                            },
                        )
                    }
                    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    TextButton(onClick = {
                        if (!openBluetoothSettings()) message = "請從 Android 設定配對耳機與手機"
                    }) {
                        Text("配對耳機與附近手機")
                    }
                }
            }
        }
    }

    @Composable
    private fun ActiveRoom(
        state: IntercomState,
        actionsInRow: Boolean,
        editName: () -> Unit,
        makeVisible: (() -> Unit)?,
        visibilityError: Boolean,
    ) {
        var selectPeer by rememberSaveable { mutableStateOf(false) }
        var settingsError by remember { mutableStateOf(false) }
        LaunchedEffect(state.signalingPath) {
            if (state.signalingPath == "BLUETOOTH" || state.signalingPath == "HYBRID") selectPeer = false
        }
        if (selectPeer) {
            AlertDialog(
                onDismissRequest = { selectPeer = false },
                title = { Text("選擇另一台手機或平板") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        state.directDevices.forEach { device ->
                            TextButton(onClick = {
                                val intent = Intent(this@MainActivity, IntercomService::class.java)
                                    .setAction(IntercomService.DIRECT_PEER).putExtra("address", device.address)
                                startService(intent)
                                selectPeer = false
                            }) { Text(device.name) }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { selectPeer = false }) { Text("關閉") } },
            )
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(state.message, color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.titleMedium)
                val path = when (state.signalingPath) {
                    "BLUETOOTH" -> "藍牙"
                    "INTERNET" -> "網路"
                    "HYBRID" -> "藍牙與網路"
                    else -> "尚未連上其他騎士"
                }
                Text("目前連線 · $path")
                Text("通話音訊 · ${state.route}")
                if (BuildConfig.HOSTED_SIGNAL_URL.isBlank()) {
                    Text("此預覽版使用附近藍牙。", style = MaterialTheme.typography.bodySmall)
                }
                if (state.signalingPath != "INTERNET" && state.signalingPath != "HYBRID") {
                    state.internetStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        state.bluetoothStatus?.let { status ->
            Text(status, style = MaterialTheme.typography.bodyMedium)
            val settingsButton: @Composable (Modifier) -> Unit = { modifier ->
                OutlinedButton(onClick = {
                    settingsError = !openBluetoothSettings()
                }, modifier = modifier) { Text("開啟藍牙設定") }
            }
            if (state.directDevices.isEmpty()) settingsButton(Modifier.fillMaxWidth())
            else RoomActions(
                inRow = actionsInRow,
                first = settingsButton,
                second = { modifier ->
                    OutlinedButton(onClick = { selectPeer = true }, modifier = modifier) {
                        Text("選擇已配對裝置")
                    }
                },
            )
            if (settingsError) Text("請從 Android 設定開啟藍牙。", color = MaterialTheme.colorScheme.error)
        }
        state.invitation?.let { code ->
            OutlinedButton(onClick = { copyInvitation(code) }) { Text("複製邀請碼") }
        }
        makeVisible?.let { requestVisibility ->
            OutlinedButton(onClick = requestVisibility) { Text("讓附近騎士找到我") }
            if (visibilityError) {
                Text("未開啟可見性。請確認藍牙及附近裝置權限後再試。", color = MaterialTheme.colorScheme.error)
            }
        }
        RoomActions(
            inRow = actionsInRow,
            first = { modifier ->
                Button(onClick = { control(IntercomService.STOP) }, modifier = modifier) { Text("離開房間") }
            },
            second = { modifier ->
                OutlinedButton(onClick = { control(IntercomService.MUTE) }, modifier = modifier) {
                    Text(if (state.muted) "取消靜音" else "麥克風靜音")
                }
            },
        )
        if (state.localPeerId != null) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("目前成員 · ${state.peers.size + 1} 人", style = MaterialTheme.typography.titleMedium)
                    Text("${state.displayName.ifBlank { "騎士" }}（你）" +
                        if (state.muted) " · 已靜音" else "")
                    TextButton(onClick = editName) { Text("編輯我的名稱") }
                    if (state.peers.isEmpty()) Text("其他騎士加入後會顯示在這裡。")
                    state.peers.forEach { peer ->
                        Text(peer.displayName ?: "騎士 ${peer.id.take(6)}")
                        peer.path?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
        if (BuildConfig.DEBUG) state.localDetails?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }

    private fun openBluetoothSettings(): Boolean =
        runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }.isSuccess

    private fun copyInvitation(code: String) {
        val clip = ClipData.newPlainText("騎行對講房間邀請碼", code)
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    private fun control(action: String) {
        startService(Intent(this, IntercomService::class.java).setAction(action))
    }
}

internal fun roomActionsInRow(widthDp: Float, fontScale: Float): Boolean =
    widthDp >= 420f * fontScale.coerceAtLeast(1f)

@Composable
private fun RoomActions(
    inRow: Boolean,
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
) {
    if (inRow) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            first(Modifier.weight(1f))
            second(Modifier.weight(1f))
        }
    } else {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            first(Modifier.fillMaxWidth())
            second(Modifier.fillMaxWidth())
        }
    }
}
