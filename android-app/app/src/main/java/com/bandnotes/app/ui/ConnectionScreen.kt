package com.bandnotes.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BluetoothSearching
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandnotes.app.model.BandProfile
import com.bandnotes.app.model.BandTransportMode
import com.bandnotes.app.model.ExtractedBandCredential
import com.bandnotes.app.service.BleUiState
import com.bandnotes.app.service.SyncUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectionScreen(
    profile: BandProfile,
    bleState: BleUiState,
    syncState: SyncUiState,
    syncNoteCount: Int,
    hasBundledRpk: Boolean,
    extractedCredentials: List<ExtractedBandCredential>,
    onAuthKeyChange: (String) -> Unit,
    onRegionChange: (String) -> Unit,
    onTransportModeChange: (BandTransportMode) -> Unit,
    onAutoSyncChange: (Boolean) -> Unit,
    onPickAuthKeyFile: () -> Unit,
    onSelectExtractedCredential: (ExtractedBandCredential) -> Unit,
    onStartDiscovery: () -> Unit,
    onConnectDevice: (address: String, name: String) -> Unit,
    onDisconnect: () -> Unit,
    onInstallBundledRpk: () -> Unit,
    onExportBundledRpk: () -> Unit,
    onLaunchBandApp: () -> Unit,
    onPickCustomRpk: () -> Unit,
    onTriggerSync: () -> Unit
) {
    val clipboard = LocalClipboardManager.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Thiết bị Xiaomi", fontWeight = FontWeight.Bold) }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Status Card
            SectionCard(title = "Trạng thái kết nối") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (bleState.connectionState.isReady) Color(0xFF22C55E) else Color(0xFFF59E0B))
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = bleState.connectionState.label,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    if (bleState.connectionState.isReady) {
                        OutlinedButton(onClick = onDisconnect) { Text("Ngắt") }
                    }
                }

                bleState.activeTransport?.let { tr ->
                    InfoRow("Kênh kết nối", tr.label)
                }

                bleState.deviceInfo?.let { info ->
                    InfoRow("Model", info.model)
                    InfoRow("Firmware", info.firmware)
                }

                if (bleState.isProbing) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text("Đang dò kênh mã hóa & dịch vụ QuickApp...", fontSize = 12.sp, color = Color(0xFF38BDF8))
                }

                if (bleState.watchHMACVerified == false) {
                    Text(
                        text = "Cảnh báo: Watch HMAC không khớp AuthKey! Hãy kiểm tra lại AuthKey của đúng thiết bị này.",
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp
                    )
                }

                if (bleState.sessionHijackDetected) {
                    Text(
                        text = "Mi Fitness đang chạy nền chiếm phiên BLE! Hãy đóng hẳn Mi Fitness rồi kết nối lại.",
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp
                    )
                }

                bleState.activeCipherMode?.let { mode ->
                    val rx = bleState.rxCipherMode
                    val label = if (rx != null && rx != mode) "TX: ${mode.label} / RX: ${rx.label}" else mode.label
                    InfoRow("Mã hóa phiên", label)
                }

                bleState.supportsThirdPartyApp?.let { ok ->
                    Text(
                        text = if (ok) "✓ Hỗ trợ QuickApp (.rpk) qua BLE" else "⚠ Firmware chưa phản hồi ThirdPartyApp (type=20)",
                        color = if (ok) Color(0xFF22C55E) else Color(0xFFF59E0B),
                        fontSize = 12.sp
                    )
                }

                bleState.targetAppRef?.let { ref ->
                    InfoRow("BandNotes trên đồng hồ", "Đã cài (${ref.packageName})")
                }
            }

            // 2. AuthKey Card
            SectionCard(title = "Xác thực miwear-auth") {
                OutlinedTextField(
                    value = profile.authKeyHex,
                    onValueChange = onAuthKeyChange,
                    label = { Text("AuthKey (32 ký tự hex hoặc Base64)") },
                    singleLine = true,
                    trailingIcon = {
                        IconButton(onClick = {
                            clipboard.getText()?.text?.trim()?.let { onAuthKeyChange(it) }
                        }) {
                            Icon(Icons.Default.ContentPaste, contentDescription = "Dán")
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Vùng Firmware:", style = MaterialTheme.typography.bodyMedium)
                    FilterChip(
                        selected = profile.region == "CN",
                        onClick = { onRegionChange("CN") },
                        label = { Text("Nội địa (CN)") }
                    )
                    FilterChip(
                        selected = profile.region == "GL",
                        onClick = { onRegionChange("GL") },
                        label = { Text("Quốc tế (GL)") }
                    )
                }

                OutlinedButton(
                    onClick = onPickAuthKeyFile,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.FileOpen, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Nhập từ tệp log / JSON / MHWCahe.zip")
                }

                if (extractedCredentials.isNotEmpty()) {
                    extractedCredentials.forEach { cred ->
                        OutlinedButton(
                            onClick = { onSelectExtractedCredential(cred) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text("${cred.name} (${cred.region})", fontWeight = FontWeight.Bold)
                                Text(cred.authKeyHex, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }

                Text(
                    text = "Mẹo lấy AuthKey trên Android: Dùng Xiaomi Cloud Tokens Extractor, Mi Fitness Mod, hoặc nhập file log/JSON có chứa encryptKey / authKey / token.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // 3. Bluetooth Devices Card (BLE FE95 + Classic SPP)
            SectionCard(title = "Thiết bị Bluetooth (BLE FE95 & Classic SPP)") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    BandTransportMode.entries.forEach { mode ->
                        FilterChip(
                            selected = profile.transportMode == mode,
                            onClick = { onTransportModeChange(mode) },
                            label = { Text(mode.label, fontSize = 12.sp) }
                        )
                    }
                }
                Text(
                    text = profile.transportMode.subtitle,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Button(
                    onClick = onStartDiscovery,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.BluetoothSearching, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Tìm Xiaomi Band / Watch gần đây")
                }

                if (profile.deviceAddress.isNotBlank() && !bleState.connectionState.isReady) {
                    OutlinedButton(
                        onClick = { onConnectDevice(profile.deviceAddress, profile.deviceName) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("⚡ Kết nối nhanh: ${profile.deviceName.ifBlank { profile.deviceAddress }}")
                    }
                }

                bleState.discoveredDevices.forEach { dev ->
                    val badge = when {
                        dev.seenViaBleScan && dev.isBondedOrConnected -> "Đã ghép • BLE FE95"
                        dev.seenViaBleScan -> "BLE FE95 • RSSI ${dev.rssi} dBm"
                        else -> "Đã ghép đôi (Classic / Dual)"
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(dev.name, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "${dev.address} • $badge",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = { onConnectDevice(dev.address, dev.name) }) {
                            Text("Kết nối")
                        }
                    }
                }
            }

            // 4. RPK Install Card
            SectionCard(title = "QuickApp trên thiết bị (.rpk)") {
                val canInstall = bleState.connectionState.isReady &&
                    !bleState.isProbing &&
                    !bleState.isInstallingRpk &&
                    bleState.supportsThirdPartyApp != false

                if (hasBundledRpk) {
                    Button(
                        onClick = onInstallBundledRpk,
                        enabled = canInstall,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Cài / Cập nhật BandNotes.rpk tích hợp sẵn")
                    }

                    OutlinedButton(
                        onClick = onExportBundledRpk,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Xuất file BandNotes.rpk (Chia sẻ / AstroBox)")
                    }
                }

                OutlinedButton(
                    onClick = onLaunchBandApp,
                    enabled = bleState.connectionState.isReady && !bleState.isProbing && !bleState.isInstallingRpk && bleState.targetAppRef != null,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Mở BandNotes trên đồng hồ (LaunchApp)")
                }

                OutlinedButton(
                    onClick = onPickCustomRpk,
                    enabled = canInstall,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.FileOpen, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Chọn file .rpk từ bộ nhớ máy...")
                }

                Text(
                    text = "Tương thích màn hình Band 9/10/11 (viên thuốc), Redmi Watch (chữ nhật) và Xiaomi Watch S1 Pro/S3/S4 (mặt tròn). Nếu chưa thấy icon trên cổ tay, hãy bấm 'Mở BandNotes trên đồng hồ' ở trên.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (bleState.isInstallingRpk) {
                    LinearProgressIndicator(
                        progress = { bleState.installProgress },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = bleState.installStatusText.ifBlank { "Đang truyền .rpk (${(bleState.installProgress * 100).toInt()}%)..." },
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 5. Sync Card
            SectionCard(title = "Đồng bộ văn bản (1 chiều: Android → Band)") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Tự động đồng bộ khi lưu bài")
                    Switch(checked = profile.autoSyncEnabled, onCheckedChange = onAutoSyncChange)
                }

                Button(
                    onClick = onTriggerSync,
                    enabled = bleState.connectionState.isReady && !bleState.isProbing && !syncState.isSyncing,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Sync, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Đồng bộ Delta Sync ngay ($syncNoteCount bài)")
                }

                if (syncState.isSyncing) {
                    LinearProgressIndicator(progress = { syncState.progress }, modifier = Modifier.fillMaxWidth())
                }
                Text(syncState.statusText, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            // 6. Technical Logs Card
            SectionCard(title = "Nhật ký kỹ thuật BLE") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(bleState.logs.take(60).joinToString("\n")))
                    }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Sao chép log")
                    }
                }
                if (bleState.logs.isEmpty()) {
                    Text("Chưa có nhật ký.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    bleState.logs.take(35).forEach { line ->
                        Text(
                            text = line,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            lineHeight = 15.sp
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = Color(0xFF38BDF8),
                fontWeight = FontWeight.Bold
            )
            content()
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}
