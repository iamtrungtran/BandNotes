package com.bandnotes.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.FileProvider
import com.bandnotes.app.model.BandRenderMode
import com.bandnotes.app.model.ExtractedBandCredential
import com.bandnotes.app.model.NoteItem
import com.bandnotes.app.service.AuthKeyFileParser
import com.bandnotes.app.service.BandSyncEngine
import com.bandnotes.app.service.MiBandBLEManager
import com.bandnotes.app.service.NoteRepository
import com.bandnotes.app.ui.ConnectionScreen
import com.bandnotes.app.ui.LibraryScreen
import com.bandnotes.app.ui.NoteEditorScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val BandDarkColorScheme = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color.Black,
    background = Color(0xFF0A0A0E),
    surface = Color(0xFF121218),
    surfaceVariant = Color(0xFF1C1C24),
    onBackground = Color(0xFFF4F4F5),
    onSurface = Color(0xFFF4F4F5)
)

class MainActivity : ComponentActivity() {
    private lateinit var repo: NoteRepository
    private lateinit var ble: MiBandBLEManager
    private lateinit var syncEngine: BandSyncEngine

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = NoteRepository(applicationContext)
        ble = MiBandBLEManager(applicationContext)
        syncEngine = BandSyncEngine()

        setContent {
            MaterialTheme(colorScheme = BandDarkColorScheme) {
                BandNotesAppRoot(
                    repo = repo,
                    ble = ble,
                    syncEngine = syncEngine,
                    hasBundledRpk = hasBundledRpkAsset(),
                    readBundledRpk = { readBundledRpkBytes() },
                    shareBundledRpk = { shareBundledRpkFile() },
                    readUriBytes = { uri -> readBytesFromUri(uri) },
                    queryFileName = { uri -> getDisplayName(uri) }
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ble.stopDiscovery()
    }

    private fun hasBundledRpkAsset(): Boolean =
        runCatching { assets.open("BandNotes.rpk").use { true } }.getOrDefault(false)

    private fun readBundledRpkBytes(): ByteArray? =
        runCatching { assets.open("BandNotes.rpk").use { it.readBytes() } }.getOrNull()

    private fun shareBundledRpkFile(): String? {
        val bytes = readBundledRpkBytes() ?: return "Không tìm thấy BandNotes.rpk tích hợp sẵn."
        return runCatching {
            val outFile = File(cacheDir, "BandNotes.rpk")
            outFile.writeBytes(bytes)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Chia sẻ BandNotes.rpk"))
            null
        }.getOrElse { "Không xuất được file BandNotes.rpk: ${it.message}" }
    }

    private fun readBytesFromUri(uri: Uri): ByteArray? =
        runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()

    private fun getDisplayName(uri: Uri): String {
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) {
                    return cursor.getString(idx) ?: "file"
                }
            }
        }
        return uri.lastPathSegment ?: "file"
    }
}

@Composable
private fun BandNotesAppRoot(
    repo: NoteRepository,
    ble: MiBandBLEManager,
    syncEngine: BandSyncEngine,
    hasBundledRpk: Boolean,
    readBundledRpk: () -> ByteArray?,
    shareBundledRpk: () -> String?,
    readUriBytes: (Uri) -> ByteArray?,
    queryFileName: (Uri) -> String
) {
    val scope = rememberCoroutineScope()
    val notes by repo.notes.collectAsState()
    val profile by repo.profile.collectAsState()
    val bleState by ble.state.collectAsState()
    val syncState by syncEngine.state.collectAsState()

    var activeTab by remember { mutableIntStateOf(0) }
    var editingNote by remember { mutableStateOf<Pair<NoteItem, Boolean>?>(null) }
    var alertMessage by remember { mutableStateOf<String?>(null) }
    var extractedCreds by remember { mutableStateOf<List<ExtractedBandCredential>>(emptyList()) }
    var pendingAfterPermissions by remember { mutableStateOf<(() -> Unit)?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            pendingAfterPermissions?.invoke()
        } else {
            alertMessage = "Vui lòng cấp quyền Bluetooth (Thiết bị ở gần) để kết nối Mi Band."
        }
        pendingAfterPermissions = null
    }

    fun runWithBlePermission(action: () -> Unit) {
        if (ble.hasBlePermissions()) {
            action()
        } else {
            pendingAfterPermissions = action
            permissionLauncher.launch(ble.requiredPermissions())
        }
    }

    fun triggerSync() {
        scope.launch {
            runCatching { syncEngine.syncNow(repo.notes.value, ble) }
                .onFailure { alertMessage = it.message ?: "Đồng bộ thất bại." }
        }
    }

    fun autoSyncIfReady() {
        if (ble.state.value.connectionState.isReady && repo.profile.value.autoSyncEnabled) {
            triggerSync()
        }
    }

    val importNoteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val name = queryFileName(uri)
            val bytes = withContext(Dispatchers.IO) { readUriBytes(uri) }
            if (bytes != null) {
                repo.importText(name, bytes.toString(Charsets.UTF_8))
                alertMessage = "Đã nhập văn bản: $name"
                autoSyncIfReady()
            } else {
                alertMessage = "Không đọc được nội dung tệp $name."
            }
        }
    }

    val authKeyFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val name = queryFileName(uri)
            val bytes = withContext(Dispatchers.IO) { readUriBytes(uri) }
            if (bytes == null) {
                alertMessage = "Không đọc được tệp $name."
                return@launch
            }
            val found = withContext(Dispatchers.Default) { AuthKeyFileParser.parseBytes(bytes, name) }
            extractedCreds = found
            if (found.isNotEmpty()) {
                val first = found.first()
                repo.updateProfile { it.copy(authKeyHex = first.authKeyHex, region = first.region) }
                ble.log("Trích xuất thành công ${found.size} AuthKey từ $name.")
                alertMessage = "Tìm thấy ${found.size} AuthKey từ $name. Đã tự điền cho ${first.name} (${first.region})."
            } else {
                alertMessage = "Không tìm thấy AuthKey (encryptKey/authKey/token) trong $name."
            }
        }
    }

    val customRpkLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) { readUriBytes(uri) }
            if (bytes == null) {
                alertMessage = "Không đọc được nội dung file .rpk."
                return@launch
            }
            runCatching { ble.installRpk(bytes) }
                .onSuccess { app -> alertMessage = "Đã cài thành công ${app.name} v${app.versionCode} lên thiết bị!" }
                .onFailure { alertMessage = it.message ?: "Cài .rpk thất bại." }
        }
    }

    alertMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { alertMessage = null },
            title = { Text("Thông báo") },
            text = { Text(msg) },
            confirmButton = {
                TextButton(onClick = { alertMessage = null }) { Text("OK") }
            }
        )
    }

    val currentEdit = editingNote
    if (currentEdit != null) {
        NoteEditorScreen(
            initialNote = currentEdit.first,
            isExisting = currentEdit.second,
            existingTags = repo.allTags,
            onSave = { saved ->
                repo.upsert(saved)
                editingNote = null
                autoSyncIfReady()
            },
            onDelete = if (currentEdit.second) {
                {
                    repo.delete(currentEdit.first.id)
                    editingNote = null
                    autoSyncIfReady()
                }
            } else null,
            onBack = { editingNote = null }
        )
        return
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = activeTab == 0,
                    onClick = { activeTab = 0 },
                    icon = { Icon(Icons.Default.Description, contentDescription = null) },
                    label = { Text("Ghi chú") }
                )
                NavigationBarItem(
                    selected = activeTab == 1,
                    onClick = { activeTab = 1 },
                    icon = { Icon(Icons.Default.Watch, contentDescription = null) },
                    label = { Text("Thiết bị") }
                )
            }
        }
    ) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding)) {
            if (activeTab == 0) {
                LibraryScreen(
                    notes = repo.sortedNotes(notes),
                    allTags = repo.allTags,
                    syncState = syncState,
                    isBandReady = bleState.connectionState.isReady,
                    onCreateNew = {
                        editingNote = NoteItem(
                            title = "",
                            rawContent = "",
                            stripMarkdown = true,
                            renderMode = BandRenderMode.MARKDOWN
                        ) to false
                    },
                    onEditNote = { note -> editingNote = note to true },
                    onTogglePin = { id ->
                        repo.togglePin(id)
                        autoSyncIfReady()
                    },
                    onToggleSync = { id ->
                        repo.toggleSync(id)
                        autoSyncIfReady()
                    },
                    onDeleteNote = { id ->
                        repo.delete(id)
                        autoSyncIfReady()
                    },
                    onImportFile = { importNoteLauncher.launch(arrayOf("text/*", "application/octet-stream", "*/*")) },
                    onTriggerSync = { triggerSync() }
                )
            } else {
                ConnectionScreen(
                    profile = profile,
                    bleState = bleState,
                    syncState = syncState,
                    syncNoteCount = repo.syncEnabledNotes.size,
                    hasBundledRpk = hasBundledRpk,
                    extractedCredentials = extractedCreds,
                    onAuthKeyChange = { key -> repo.updateProfile { it.copy(authKeyHex = key) } },
                    onRegionChange = { reg -> repo.updateProfile { it.copy(region = reg) } },
                    onTransportModeChange = { mode -> repo.updateProfile { it.copy(transportMode = mode) } },
                    onAutoSyncChange = { enabled -> repo.updateProfile { it.copy(autoSyncEnabled = enabled) } },
                    onPickAuthKeyFile = { authKeyFileLauncher.launch(arrayOf("*/*")) },
                    onSelectExtractedCredential = { cred ->
                        repo.updateProfile { it.copy(authKeyHex = cred.authKeyHex, region = cred.region) }
                        alertMessage = "Đã chọn AuthKey cho ${cred.name} (${cred.region})."
                    },
                    onStartDiscovery = { runWithBlePermission { ble.startDiscovery() } },
                    onConnectDevice = { address, name ->
                        runWithBlePermission {
                            repo.updateProfile { it.copy(deviceAddress = address, deviceName = name) }
                            scope.launch {
                                runCatching {
                                    val p = repo.profile.value
                                    ble.connect(address, p.authKeyHex, p.region, p.transportMode)
                                    if (repo.profile.value.autoSyncEnabled && ble.state.value.targetAppRef != null) {
                                        syncEngine.syncNow(repo.notes.value, ble)
                                    }
                                }.onFailure { alertMessage = it.message ?: "Kết nối thất bại." }
                            }
                        }
                    },
                    onDisconnect = { ble.disconnect() },
                    onInstallBundledRpk = {
                        scope.launch {
                            val bytes = withContext(Dispatchers.IO) { readBundledRpk() }
                            if (bytes == null) {
                                alertMessage = "Không tìm thấy BandNotes.rpk tích hợp sẵn."
                                return@launch
                            }
                            runCatching { ble.installRpk(bytes) }
                                .onSuccess { app -> alertMessage = "Đã cài thành công ${app.name} v${app.versionCode} lên thiết bị!" }
                                .onFailure { alertMessage = it.message ?: "Cài .rpk thất bại." }
                        }
                    },
                    onExportBundledRpk = {
                        shareBundledRpk()?.let { err -> alertMessage = err }
                    },
                    onLaunchBandApp = {
                        scope.launch {
                            runCatching { ble.launchTargetApp() }
                                .onSuccess { opened ->
                                    alertMessage = if (opened) {
                                        "Đã mở BandNotes trên màn hình đồng hồ (nhận phản hồi 20/6)!"
                                    } else {
                                        "Đã gửi lệnh mở BandNotes (20/4). Nếu đồng hồ chưa tự bật màn hình, hãy kiểm tra mục Sắp xếp ứng dụng trong Mi Fitness."
                                    }
                                }
                                .onFailure { alertMessage = it.message ?: "Không mở được BandNotes trên đồng hồ." }
                        }
                    },
                    onPickCustomRpk = { customRpkLauncher.launch(arrayOf("*/*")) },
                    onTriggerSync = { triggerSync() }
                )
            }
        }
    }
}
