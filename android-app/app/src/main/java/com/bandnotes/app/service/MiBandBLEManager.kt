package com.bandnotes.app.service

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
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.bandnotes.app.model.ActiveTransportKind
import com.bandnotes.app.model.BandConnectionState
import com.bandnotes.app.model.BandTransportMode
import com.bandnotes.app.model.DiscoveredBandDevice
import com.bandnotes.app.protocol.MiWearAuthVariant
import com.bandnotes.app.protocol.MiWearChannel
import com.bandnotes.app.protocol.MiWearCrypto
import com.bandnotes.app.protocol.MiWearDeviceInfo
import com.bandnotes.app.protocol.MiWearFrame
import com.bandnotes.app.protocol.MiWearFrameCodec
import com.bandnotes.app.protocol.MiWearFrameType
import com.bandnotes.app.protocol.MiWearInstallSupport
import com.bandnotes.app.protocol.MiWearOpcode
import com.bandnotes.app.protocol.MiWearParsedPacket
import com.bandnotes.app.protocol.MiWearPostAuthCipherMode
import com.bandnotes.app.protocol.MiWearProtobuf
import com.bandnotes.app.protocol.MiWearSessionKeys
import com.bandnotes.app.protocol.MiWearSppV1Codec
import com.bandnotes.app.protocol.MiWearSppV1Frame
import com.bandnotes.app.protocol.ProtoReader
import com.bandnotes.app.protocol.RpkAppInfo
import com.bandnotes.app.protocol.RpkRef
import com.bandnotes.app.protocol.SppV1ProtobufWrap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

object BandTransportPlanner {
    val STANDARD_SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    val MIWEAR_CUSTOM_SPP_UUID: UUID = UUID.fromString("df21fe2c-2515-4fdb-8886-f12c4d67927c")

    private val NON_DATA_CLASSIC_SHORT_PREFIXES = setOf(
        "00001108", "0000110A", "0000110B", "0000110C", "0000110D", "0000110E", "0000110F",
        "00001112", "00001115", "00001116", "0000111E", "0000111F", "00001124", "0000112D",
        "0000112E", "0000112F", "00001130", "00001131", "00001132", "00001133", "00001200",
        "00001800", "00001801", "0000180A", "0000180F"
    )

    enum class LinkAttempt { BLE, CLASSIC_SPP }

    fun isLikelyDualModeWatch(deviceName: String): Boolean {
        val lower = deviceName.lowercase(Locale.ROOT)
        return lower.contains("watch") || lower.contains("s1") || lower.contains("s2") ||
            lower.contains("s3") || lower.contains("s4") || lower.contains("color")
    }

    fun isLikelyLegacySppV1Watch(deviceName: String): Boolean {
        val lower = deviceName.lowercase(Locale.ROOT)
        return lower.contains("watch s1") || lower.contains("watch s2") ||
            lower.contains("s1 pro") || lower.contains("s1 active") || lower.contains("watch color")
    }

    fun planOrder(
        mode: BandTransportMode,
        deviceName: String,
        deviceType: Int,
        isBonded: Boolean,
        seenViaBleScan: Boolean
    ): List<LinkAttempt> = when (mode) {
        BandTransportMode.BLE -> listOf(LinkAttempt.BLE)
        BandTransportMode.CLASSIC_SPP -> listOf(LinkAttempt.CLASSIC_SPP)
        BandTransportMode.AUTO -> {
            when {
                deviceType == BluetoothDevice.DEVICE_TYPE_CLASSIC ->
                    listOf(LinkAttempt.CLASSIC_SPP, LinkAttempt.BLE)
                !seenViaBleScan && isBonded && isLikelyDualModeWatch(deviceName) ->
                    listOf(LinkAttempt.CLASSIC_SPP, LinkAttempt.BLE)
                isBonded ->
                    listOf(LinkAttempt.BLE, LinkAttempt.CLASSIC_SPP)
                else ->
                    listOf(LinkAttempt.BLE)
            }
        }
    }

    fun candidateSppUuids(advertisedSdpUuids: List<UUID>): List<UUID> {
        val out = LinkedHashSet<UUID>()
        out.add(STANDARD_SPP_UUID)
        for (u in advertisedSdpUuids) {
            val upper = u.toString().uppercase(Locale.ROOT)
            val prefix8 = upper.take(8)
            val isBluetoothSigBase = upper.endsWith("-0000-1000-8000-00805F9B34FB")
            if (isBluetoothSigBase && prefix8 in NON_DATA_CLASSIC_SHORT_PREFIXES) continue
            out.add(u)
        }
        out.add(MIWEAR_CUSTOM_SPP_UUID)
        return out.toList()
    }
}

data class BleUiState(
    val connectionState: BandConnectionState = BandConnectionState.Disconnected,
    val discoveredDevices: List<DiscoveredBandDevice> = emptyList(),
    val connectedDeviceName: String = "",
    val activeTransport: ActiveTransportKind? = null,
    val deviceInfo: MiWearDeviceInfo? = null,
    val activeCipherMode: MiWearPostAuthCipherMode? = null,
    val rxCipherMode: MiWearPostAuthCipherMode? = null,
    val watchHMACVerified: Boolean? = null,
    val supportsThirdPartyApp: Boolean? = null,
    val isProbing: Boolean = false,
    val sessionHijackDetected: Boolean = false,
    val installedApps: List<RpkAppInfo> = emptyList(),
    val targetAppRef: RpkRef? = null,
    val isInstallingRpk: Boolean = false,
    val installProgress: Float = 0f,
    val installStatusText: String = "",
    val logs: List<String> = emptyList()
)

@SuppressLint("MissingPermission")
class MiBandBLEManager(private val context: Context) {
    companion object {
        const val TARGET_PACKAGE_NAME = "com.band11.notes"
        val SERVICE_FE95_UUID: UUID = UUID.fromString("0000fe95-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val NOTIFY_V2_SHORT = "005E"
        private const val WRITE_V2_SHORT = "005F"
        private const val NOTIFY_V1_SHORT = "0051"
        private const val WRITE_V1_SHORT = "0052"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager.adapter

    private val _state = MutableStateFlow(BleUiState())
    val state: StateFlow<BleUiState> = _state.asStateFlow()

    private val txCodec = MiWearFrameCodec()
    private val rxCodecs = HashMap<String, MiWearFrameCodec>()
    private val sppV2Codec = MiWearFrameCodec()
    private val sppV1Codec = MiWearSppV1Codec()
    private val writeMutex = Mutex()

    @Volatile private var activeGatt: BluetoothGatt? = null
    @Volatile private var activeSppSocket: BluetoothSocket? = null
    @Volatile private var activeTransport: ActiveTransportKind? = null
    @Volatile private var activeSppV1Wrap: SppV1ProtobufWrap = SppV1ProtobufWrap.CHANNEL_OP1
    private var sppReadJob: Job? = null

    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristics: List<BluetoothGattCharacteristic> = emptyList()
    private var negotiatedPayloadMtu: Int = 20

    @Volatile private var sessionKeys: MiWearSessionKeys? = null
    @Volatile private var activeCipherMode: MiWearPostAuthCipherMode? = null
    @Volatile private var rxCipherMode: MiWearPostAuthCipherMode? = null
    @Volatile private var watchHMACVerified: Boolean? = null
    @Volatile private var isProbing: Boolean = false
    @Volatile private var sessionHijackDetected: Boolean = false
    @Volatile private var sessionConfigReceived: Boolean = false
    @Volatile private var sppV1VersionResponse: MiWearSppV1Frame? = null
    @Volatile private var interconnectOpen: Boolean = false
    @Volatile private var targetAppRef: RpkRef? = null
    @Volatile private var ccmTxCounter: Long = 0L
    @Volatile private var ccmRxCounter: Long = 0L
    @Volatile private var consecutiveDecryptFailures: Int = 0
    @Volatile private var lastRpkInstallResult: Pair<Int, String>? = null

    private var connectDeferred: CompletableDeferred<Unit>? = null
    private var mtuDeferred: CompletableDeferred<Int>? = null
    private var servicesDeferred: CompletableDeferred<Unit>? = null
    private var descriptorWriteDeferred: CompletableDeferred<Boolean>? = null
    private var charWriteDeferred: CompletableDeferred<Boolean>? = null
    private var scanStopJob: Job? = null

    private data class PacketWaiter(
        val predicate: (MiWearParsedPacket) -> Boolean,
        val deferred: CompletableDeferred<MiWearParsedPacket>
    )
    private val packetWaiters = CopyOnWriteArrayList<PacketWaiter>()

    private data class InterconnectWaiter(
        val predicate: (JSONObject) -> Boolean,
        val deferred: CompletableDeferred<JSONObject>
    )
    private val interconnectWaiters = CopyOnWriteArrayList<InterconnectWaiter>()

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun hasBlePermissions(): Boolean = requiredPermissions().all { perm ->
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun log(message: String) {
        val line = "[${timeFormat.format(Date())}] $message"
        _state.update { st ->
            st.copy(logs = (listOf(line) + st.logs).take(250))
        }
    }

    fun resetInterconnectOpen() {
        interconnectOpen = false
    }

    // MARK: - BLE & Bonded Classic Discovery
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val name = result.scanRecord?.deviceName ?: dev.name ?: "Xiaomi Band"
            upsertDiscovered(dev.address, name, result.rssi, isBondedOrConnected = false, seenViaBleScan = true)
        }
    }

    fun startDiscovery() {
        if (!hasBlePermissions()) {
            log("Chưa có quyền Bluetooth — hãy cấp quyền để tìm thiết bị.")
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            log("Bluetooth chưa bật.")
            return
        }

        _state.update { st ->
            st.copy(
                discoveredDevices = emptyList(),
                connectionState = if (st.connectionState.isReady) st.connectionState else BandConnectionState.Scanning
            )
        }

        val connected = runCatching { bluetoothManager.getConnectedDevices(BluetoothProfile.GATT) }.getOrDefault(emptyList())
        for (dev in connected) {
            upsertDiscovered(dev.address, dev.name ?: "Xiaomi Band", -45, isBondedOrConnected = true, seenViaBleScan = true)
        }

        val bonded = runCatching { adapter.bondedDevices }.getOrDefault(emptySet())
        for (dev in bonded) {
            val name = dev.name ?: continue
            val lower = name.lowercase(Locale.ROOT)
            if (lower.contains("xiaomi") || lower.contains("mi ") || lower.contains("band") ||
                lower.contains("watch") || lower.contains("redmi") || lower.contains("vela")
            ) {
                upsertDiscovered(dev.address, name, -50, isBondedOrConnected = true, seenViaBleScan = false)
            }
        }

        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_FE95_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        runCatching {
            adapter.bluetoothLeScanner?.startScan(listOf(filter), settings, scanCallback)
        }
        log("Tìm thấy ${_state.value.discoveredDevices.size} thiết bị đã ghép/kết nối; đang quét BLE FE95 8s...")

        scanStopJob?.cancel()
        scanStopJob = scope.launch {
            delay(8000L)
            stopDiscovery()
        }
    }

    fun stopDiscovery() {
        scanStopJob?.cancel()
        scanStopJob = null
        if (hasBlePermissions()) {
            runCatching { bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        }
        _state.update { st ->
            if (st.connectionState is BandConnectionState.Scanning) {
                st.copy(connectionState = BandConnectionState.Disconnected)
            } else st
        }
    }

    private fun upsertDiscovered(
        address: String,
        name: String,
        rssi: Int,
        isBondedOrConnected: Boolean,
        seenViaBleScan: Boolean
    ) {
        _state.update { st ->
            val list = st.discoveredDevices.toMutableList()
            val existingIdx = list.indexOfFirst { it.address.equals(address, ignoreCase = true) }
            val item = DiscoveredBandDevice(address, name, rssi, isBondedOrConnected, seenViaBleScan)
            if (existingIdx >= 0) {
                val prev = list[existingIdx]
                list[existingIdx] = item.copy(
                    isBondedOrConnected = prev.isBondedOrConnected || isBondedOrConnected,
                    seenViaBleScan = prev.seenViaBleScan || seenViaBleScan
                )
            } else {
                list.add(item)
            }
            st.copy(discoveredDevices = list.sortedByDescending { it.isBondedOrConnected })
        }
    }

    // MARK: - Dual-Transport Connect (BLE + autoConnect fallback + Classic SPP V1/V2)
    suspend fun connect(
        address: String,
        authKeyInput: String,
        region: String = "CN",
        transportMode: BandTransportMode = BandTransportMode.AUTO
    ) {
        val authKey = MiWearCrypto.parseAuthKeyData(authKeyInput)
            ?: throw IllegalArgumentException("AuthKey phải dài đúng 32 ký tự hex (hoặc Base64 16 byte).")
        if (!hasBlePermissions()) throw IllegalStateException("Chưa cấp quyền Bluetooth.")
        val adapter = bluetoothAdapter ?: throw IllegalStateException("Thiết bị không hỗ trợ Bluetooth.")
        if (!adapter.isEnabled) throw IllegalStateException("Bluetooth chưa bật.")

        stopDiscovery()
        closeTransportInternal()
        resetSessionState()

        val device: BluetoothDevice = adapter.getRemoteDevice(address)
        val devName = device.name ?: "Xiaomi Band"
        val discovered = _state.value.discoveredDevices.firstOrNull { it.address.equals(address, ignoreCase = true) }
        val isBonded = runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val deviceType = runCatching { device.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN)
        val seenViaBle = discovered?.seenViaBleScan ?: false

        val plan = BandTransportPlanner.planOrder(
            mode = transportMode,
            deviceName = devName,
            deviceType = deviceType,
            isBonded = isBonded,
            seenViaBleScan = seenViaBle
        )

        _state.update {
            it.copy(
                connectedDeviceName = devName,
                connectionState = BandConnectionState.Connecting
            )
        }
        val typeLabel = when (deviceType) {
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> "Classic"
            BluetoothDevice.DEVICE_TYPE_LE -> "BLE"
            BluetoothDevice.DEVICE_TYPE_DUAL -> "Dual"
            else -> "Unknown"
        }
        log("Kết nối tới $devName ($address, type=$typeLabel, bonded=$isBonded, mode=${transportMode.label}, thứ tự=${plan.joinToString("→")})...")

        var lastError: Exception? = null
        for ((idx, attempt) in plan.withIndex()) {
            try {
                when (attempt) {
                    BandTransportPlanner.LinkAttempt.BLE -> connectViaBle(device, devName)
                    BandTransportPlanner.LinkAttempt.CLASSIC_SPP -> connectViaClassicSpp(adapter, device, devName)
                }

                _state.update { it.copy(connectionState = BandConnectionState.Authenticating) }
                val isClassicSpp = activeTransport == ActiveTransportKind.CLASSIC_SPP_V1 ||
                    activeTransport == ActiveTransportKind.CLASSIC_SPP_V2
                performMiWearAuth(authKey, region, isClassicSpp = isClassicSpp)

                _state.update { it.copy(connectionState = BandConnectionState.Ready) }
                log("Xác thực miwear-auth THÀNH CÔNG qua ${activeTransport?.label ?: "Bluetooth"}! Đang dò kênh mã hóa & firmware...")

                delay(150L)
                probeBandCapabilities()
                return
            } catch (e: Exception) {
                lastError = e
                val errText = e.message ?: "Lỗi không xác định"
                log("Kênh ${attempt.name} thất bại: $errText")
                closeTransportInternal()
                resetSessionState()
                if (idx < plan.lastIndex) {
                    log("Đang tự động chuyển sang kênh dự phòng ${plan[idx + 1].name}...")
                    _state.update { it.copy(connectionState = BandConnectionState.Connecting) }
                    delay(350L)
                }
            }
        }

        val hint = if (BandTransportPlanner.isLikelyDualModeWatch(devName)) {
            " (Mẹo Watch S1/S2/S3/S4: đóng hẳn Mi Fitness trong đa nhiệm, đảm bảo đồng hồ đã ghép đôi Bluetooth với máy này, rồi thử lại ở chế độ Tự động hoặc SPP)"
        } else {
            " (Mẹo Band: đóng hẳn Mi Fitness, đánh thức màn hình Band rồi thử lại)"
        }
        val finalMsg = (lastError?.message ?: "Kết nối thất bại") + hint
        _state.update { it.copy(connectionState = BandConnectionState.Failed(finalMsg)) }
        log("Kết nối thất bại hoàn toàn: $finalMsg")
        throw IllegalStateException(finalMsg, lastError)
    }

    // MARK: - BLE GATT Connect with autoConnect=true Fallback (Fixes status=147 / timeout)
    private suspend fun connectViaBle(device: BluetoothDevice, devName: String) {
        var gatt: BluetoothGatt? = null
        var usedAutoConnect = false

        try {
            log("BLE [1/2]: Kết nối trực tiếp GATT (autoConnect=false, 7s)...")
            val connDef1 = CompletableDeferred<Unit>().also { connectDeferred = it }
            val g1 = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            activeGatt = g1
            withTimeout(7_000L) { connDef1.await() }
            gatt = g1
        } catch (firstErr: Exception) {
            log("BLE trực tiếp chưa phản hồi (${firstErr.message ?: "timeout"}) → thử dự phòng autoConnect=true (10s)...")
            closeGattInternal()
            delay(300L)

            val connDef2 = CompletableDeferred<Unit>().also { connectDeferred = it }
            val g2 = device.connectGatt(context, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
            activeGatt = g2
            try {
                withTimeout(10_000L) { connDef2.await() }
                gatt = g2
                usedAutoConnect = true
            } catch (secondErr: Exception) {
                closeGattInternal()
                throw IllegalStateException("BLE GATT timeout / status=147 (cả trực tiếp lẫn autoConnect đều không phản hồi): ${secondErr.message}")
            }
        }

        val active = gatt ?: throw IllegalStateException("Không tạo được đối tượng BluetoothGatt.")
        val transportKind = if (usedAutoConnect) ActiveTransportKind.BLE_GATT_AUTOCONNECT else ActiveTransportKind.BLE_GATT
        activeTransport = transportKind
        _state.update { it.copy(activeTransport = transportKind) }
        log("GATT đã mở với $devName (${transportKind.label}).")

        val mtuDef = CompletableDeferred<Int>().also { mtuDeferred = it }
        if (active.requestMtu(517)) {
            val newMtu = withTimeoutOrNull(2500L) { mtuDef.await() } ?: 23
            negotiatedPayloadMtu = maxOf(20, newMtu - 3)
        } else {
            negotiatedPayloadMtu = 20
        }
        log("BLE MTU sẵn sàng: payload=${negotiatedPayloadMtu}B")

        val srvDef = CompletableDeferred<Unit>().also { servicesDeferred = it }
        if (!active.discoverServices()) {
            throw IllegalStateException("Không thể khám phá dịch vụ GATT.")
        }
        withTimeout(8_000L) { srvDef.await() }
        setupFE95Characteristics(active)

        _state.update { it.copy(connectionState = BandConnectionState.Handshaking) }
        openL1Session()
    }

    // MARK: - Classic Bluetooth RFCOMM / SPP Connect (Watch S1 Pro / S2 / S3 / S4)
    private suspend fun connectViaClassicSpp(
        adapter: BluetoothAdapter,
        device: BluetoothDevice,
        devName: String
    ) {
        val sdpUuids = runCatching { device.uuids?.map { it.uuid } ?: emptyList() }.getOrDefault(emptyList())
        if (sdpUuids.isNotEmpty()) {
            log("SDP UUID đã lưu trên $devName: ${sdpUuids.joinToString(", ") { it.toString().take(8) }}")
        }
        val candidates = BandTransportPlanner.candidateSppUuids(sdpUuids)
        runCatching { adapter.cancelDiscovery() }

        var connectedSocket: BluetoothSocket? = null
        var lastSppErr: String? = null

        outer@ for (uuid in candidates) {
            for (secure in listOf(true, false)) {
                val modeLabel = if (secure) "secure" else "insecure"
                log("SPP RFCOMM: thử UUID=${uuid.toString().take(8)} ($modeLabel)...")
                var attemptSocket: BluetoothSocket? = null
                try {
                    val sock = if (secure) {
                        device.createRfcommSocketToServiceRecord(uuid)
                    } else {
                        device.createInsecureRfcommSocketToServiceRecord(uuid)
                    }
                    attemptSocket = sock
                    withTimeout(6_000L) {
                        withContext(Dispatchers.IO) {
                            sock.connect()
                        }
                    }
                    connectedSocket = sock
                    log("SPP RFCOMM đã kết nối thành công qua UUID=${uuid.toString().take(8)} ($modeLabel)!")
                    break@outer
                } catch (e: Exception) {
                    lastSppErr = e.message ?: e.javaClass.simpleName
                    runCatching { attemptSocket?.close() }
                }
            }
        }

        val socket = connectedSocket
            ?: throw IllegalStateException("Không mở được kênh Classic SPP RFCOMM ($lastSppErr). Hãy đóng hẳn Mi Fitness và đảm bảo đồng hồ đã ghép đôi Bluetooth.")

        activeSppSocket = socket
        startSppReader(socket)

        _state.update { it.copy(connectionState = BandConnectionState.Handshaking) }
        negotiateSppFraming(devName)
    }

    private fun startSppReader(socket: BluetoothSocket) {
        sppReadJob?.cancel()
        sppReadJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            try {
                val input = socket.inputStream
                while (isActive && activeSppSocket == socket) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    val chunk = buf.copyOf(n)
                    log("RX [SPP] (${chunk.size}B): ${MiWearCrypto.hexString(chunk, 24)}")
                    onIncomingSppBytes(chunk)
                }
            } catch (e: IOException) {
                if (activeSppSocket == socket) {
                    log("Kênh Classic SPP đã đóng: ${e.message ?: "EOF"}")
                }
            } finally {
                if (activeSppSocket == socket) {
                    closeSppInternal()
                    resetSessionState()
                    _state.update { it.copy(connectionState = BandConnectionState.Disconnected) }
                    log("Thiết bị đã ngắt kết nối Classic SPP.")
                }
            }
        }
    }

    private fun onIncomingSppBytes(data: ByteArray) {
        val v2Frames = sppV2Codec.appendReceivedBytes(data)
        for (frame in v2Frames) {
            handleFrame(frame)
        }
        val v1Frames = sppV1Codec.appendReceivedBytes(data)
        for (frame in v1Frames) {
            handleSppV1Frame(frame)
        }
    }

    private suspend fun negotiateSppFraming(devName: String) {
        // Wait briefly in case watch initiates SessionConfig (A5A5) or BADCFE proactively
        val waitStart = System.currentTimeMillis()
        while (System.currentTimeMillis() - waitStart < 400L) {
            if (sessionConfigReceived) {
                activeTransport = ActiveTransportKind.CLASSIC_SPP_V2
                _state.update { it.copy(activeTransport = ActiveTransportKind.CLASSIC_SPP_V2) }
                log("Watch chủ động gửi SessionConfig (A5A5) qua SPP — dùng SPP V2.")
                delay(150L)
                return
            }
            if (sppV1VersionResponse != null) break
            delay(40L)
        }

        val tryV1First = BandTransportPlanner.isLikelyLegacySppV1Watch(devName)
        if (tryV1First) {
            if (probeSppV1Handshake()) return
            activeTransport = ActiveTransportKind.CLASSIC_SPP_V2
            _state.update { it.copy(activeTransport = ActiveTransportKind.CLASSIC_SPP_V2) }
            openL1Session()
        } else {
            // Safe order for Vela V2 watches / Band 9 / 10: try A5A5 first so we never drop Band 9 sockets with BA DC FE
            activeTransport = ActiveTransportKind.CLASSIC_SPP_V2
            _state.update { it.copy(activeTransport = ActiveTransportKind.CLASSIC_SPP_V2) }
            val v2Ok = runCatching {
                openL1Session(attempts = 2, waitMs = 1500L)
                true
            }.getOrDefault(false)
            if (v2Ok) return

            if (activeSppSocket?.isConnected == true) {
                log("SPP V2 (A5A5) chưa phản hồi — thử giao thức SPP V1 (BA DC FE)...")
                if (probeSppV1Handshake()) return
            }
            throw IllegalStateException("Watch không phản hồi cả SPP V2 (A5A5) lẫn SPP V1 (BA DC FE). Hãy đóng hẳn Mi Fitness rồi thử lại.")
        }
    }

    private suspend fun probeSppV1Handshake(): Boolean {
        val verReq = MiWearSppV1Codec.encodeVersionRequest()
        for (attempt in 1..2) {
            log("TX SPP V1 VersionReq lần $attempt/2: ${MiWearCrypto.hexString(verReq)}")
            writeRawFrame(verReq, "SPP-V1-VersionReq($attempt)")
            val deadline = System.currentTimeMillis() + 1500L
            while (System.currentTimeMillis() < deadline) {
                if (sessionConfigReceived) {
                    activeTransport = ActiveTransportKind.CLASSIC_SPP_V2
                    _state.update { it.copy(activeTransport = ActiveTransportKind.CLASSIC_SPP_V2) }
                    log("Watch phản hồi SessionConfig A5A5 — chuyển sang SPP V2.")
                    return true
                }
                val resp = sppV1VersionResponse
                if (resp != null) {
                    val protoVer = resp.negotiatedProtocolVersion ?: 1
                    log("RX SPP V1 VersionResp: flag=${resp.flag}, op=0x${resp.opCode.toString(16)}, protoVer=$protoVer, payload=${MiWearCrypto.hexString(resp.payload)}")
                    if (protoVer >= 2) {
                        activeTransport = ActiveTransportKind.CLASSIC_SPP_V2
                        _state.update { it.copy(activeTransport = ActiveTransportKind.CLASSIC_SPP_V2) }
                        log("Watch báo protoVer=$protoVer — nâng cấp lên SPP V2 (A5A5)...")
                        openL1Session()
                        return true
                    } else {
                        activeTransport = ActiveTransportKind.CLASSIC_SPP_V1
                        _state.update { it.copy(activeTransport = ActiveTransportKind.CLASSIC_SPP_V1) }
                        log("Khóa giao thức Classic SPP V1 (BA DC FE)!")
                        return true
                    }
                }
                delay(50L)
            }
        }
        return false
    }

    private fun handleSppV1Frame(frame: MiWearSppV1Frame) {
        log("RX SPP-V1 frame: flag=0x${frame.flag.toString(16)}, op=0x${frame.opCode.toString(16)}, len=${frame.payload.size}")
        if (frame.flag == 0 && frame.opCode == 0 && frame.payload.size in 4..16 && sppV1VersionResponse == null) {
            // Check if this is Version Response (starts with protocol version 0x01 or 0x02) rather than a Protobuf WearPacket
            val maybePb = MiWearProtobuf.parsePacket(frame.payload)
            if (maybePb == null || maybePb.type !in 1..40) {
                sppV1VersionResponse = frame
                return
            }
        }

        val raw = frame.payload
        if (raw.isEmpty()) return

        // Try direct or L2-prefixed plain/encrypted protobuf decoding
        val candidates = buildList {
            add(Pair(if (frame.flag != 0) MiWearOpcode.ENCRYPTED else MiWearOpcode.PLAIN, raw))
            if (raw.size > 2) {
                val l2Ch = MiWearChannel.fromRaw(raw[0].toInt() and 0xFF)
                val l2Op = MiWearOpcode.fromRaw(raw[1].toInt() and 0xFF)
                if (l2Ch == MiWearChannel.PROTOBUF && l2Op != null) {
                    add(Pair(l2Op, raw.copyOfRange(2, raw.size)))
                }
            }
            if (frame.flag == 0) {
                add(Pair(MiWearOpcode.ENCRYPTED, raw))
            } else {
                add(Pair(MiWearOpcode.PLAIN, raw))
            }
        }

        for ((op, payload) in candidates) {
            val parsed = decodeInboundProtobuf(op, payload, frameSequence = 0)
            if (parsed != null && isStrictValidWearPacket(parsed)) {
                consecutiveDecryptFailures = 0
                handleParsedPacket(parsed)
                return
            }
        }
        log("Cảnh báo SPP-V1: chưa giải mã được payload (${raw.size}B): ${MiWearCrypto.hexString(raw, 20)}")
    }

    fun disconnect() {
        val ref = targetAppRef
        if (ref != null && interconnectOpen && _state.value.connectionState.isReady) {
            scope.launch {
                runCatching { sendEncryptedProtobuf(MiWearProtobuf.buildPhoneAppStatus(ref, 2), "Disconnect") }
                closeTransportInternal()
                resetSessionState()
                _state.update { it.copy(connectionState = BandConnectionState.Disconnected) }
                log("Đã ngắt kết nối thiết bị.")
            }
        } else {
            closeTransportInternal()
            resetSessionState()
            _state.update { it.copy(connectionState = BandConnectionState.Disconnected) }
            log("Đã ngắt kết nối thiết bị.")
        }
    }

    private fun closeTransportInternal() {
        closeGattInternal()
        closeSppInternal()
        activeTransport = null
    }

    private fun closeGattInternal() {
        val g = activeGatt
        activeGatt = null
        runCatching { g?.disconnect() }
        runCatching { g?.close() }
    }

    private fun closeSppInternal() {
        val sock = activeSppSocket
        activeSppSocket = null
        sppReadJob?.cancel()
        sppReadJob = null
        runCatching { sock?.close() }
    }

    private fun resetSessionState() {
        connectDeferred?.cancel()
        mtuDeferred?.cancel()
        servicesDeferred?.cancel()
        descriptorWriteDeferred?.cancel()
        charWriteDeferred?.cancel()
        packetWaiters.forEach { it.deferred.cancel() }
        packetWaiters.clear()
        interconnectWaiters.forEach { it.deferred.cancel() }
        interconnectWaiters.clear()

        txCodec.reset()
        rxCodecs.clear()
        sppV2Codec.reset()
        sppV1Codec.reset()
        activeSppV1Wrap = SppV1ProtobufWrap.CHANNEL_OP1
        writeCharacteristic = null
        notifyCharacteristics = emptyList()
        negotiatedPayloadMtu = 20
        sessionKeys = null
        activeCipherMode = null
        rxCipherMode = null
        watchHMACVerified = null
        isProbing = false
        sessionHijackDetected = false
        sessionConfigReceived = false
        sppV1VersionResponse = null
        interconnectOpen = false
        targetAppRef = null
        ccmTxCounter = 0L
        ccmRxCounter = 0L
        consecutiveDecryptFailures = 0
        lastRpkInstallResult = null

        _state.update { st ->
            st.copy(
                activeTransport = null,
                deviceInfo = null,
                activeCipherMode = null,
                rxCipherMode = null,
                watchHMACVerified = null,
                supportsThirdPartyApp = null,
                isProbing = false,
                sessionHijackDetected = false,
                installedApps = emptyList(),
                targetAppRef = null
            )
        }
    }

    // MARK: - GATT Setup (Serialized CCCD on 005E & 005F)
    private suspend fun setupFE95Characteristics(gatt: BluetoothGatt) {
        val fe95 = gatt.getService(SERVICE_FE95_UUID)
            ?: throw IllegalStateException("Không tìm thấy dịch vụ BLE FE95 trên thiết bị.")
        val chars = fe95.characteristics ?: emptyList()

        fun propsStr(p: Int): String = buildList {
            if ((p and BluetoothGattCharacteristic.PROPERTY_READ) != 0) add("R")
            if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) add("W")
            if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) add("WNR")
            if ((p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) add("N")
            if ((p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) add("I")
        }.joinToString("/")

        log("Đặc tính FE95: " + chars.joinToString(", ") { "${it.uuid.toString().uppercase().take(8)}[${propsStr(it.properties)}]" })

        fun matchesShort(ch: BluetoothGattCharacteristic, shortHex: String): Boolean {
            val u = ch.uuid.toString().uppercase()
            return u == shortHex || u.startsWith("0000$shortHex")
        }

        fun canNotify(p: Int) = (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
        fun canWrite(p: Int) = (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0

        var notifyChar: BluetoothGattCharacteristic? = null
        var writeChar: BluetoothGattCharacteristic? = null

        val v2Chars = chars.filter { matchesShort(it, NOTIFY_V2_SHORT) || matchesShort(it, WRITE_V2_SHORT) }
        for (c in v2Chars) {
            if (notifyChar == null && canNotify(c.properties)) notifyChar = c
            if (writeChar == null && canWrite(c.properties)) writeChar = c
        }
        if (v2Chars.size >= 2 && notifyChar?.uuid == writeChar?.uuid) {
            v2Chars.firstOrNull { it.uuid != notifyChar?.uuid && canWrite(it.properties) }?.let { writeChar = it }
        }

        if (notifyChar == null || writeChar == null) {
            val v1Chars = chars.filter { matchesShort(it, NOTIFY_V1_SHORT) || matchesShort(it, WRITE_V1_SHORT) }
            for (c in v1Chars) {
                if (notifyChar == null && canNotify(c.properties)) notifyChar = c
                if (writeChar == null && canWrite(c.properties)) writeChar = c
            }
        }

        val w = writeChar ?: throw IllegalStateException("Không tìm thấy đặc tính Write (005F/0052) trên FE95.")
        val notifies = buildList {
            notifyChar?.let { add(it) }
            if (w.uuid != notifyChar?.uuid && canNotify(w.properties)) add(w)
        }
        if (notifies.isEmpty()) throw IllegalStateException("Không tìm thấy đặc tính Notify (005E/0051) trên FE95.")

        writeCharacteristic = w
        notifyCharacteristics = notifies
        log("Ghép GATT: Notify=${notifies.joinToString("+") { it.uuid.toString().uppercase().take(8) }} | Write=${w.uuid.toString().uppercase().take(8)}")

        // Subscribe sequentially (Android drops concurrent CCCD writes!)
        for (ch in notifies) {
            rxCodecs[ch.uuid.toString().uppercase()] = MiWearFrameCodec()
            gatt.setCharacteristicNotification(ch, true)
            val cccd = ch.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                val enableVal = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                }
                val def = CompletableDeferred<Boolean>().also { descriptorWriteDeferred = it }
                val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(cccd, enableVal) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = enableVal
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(cccd)
                }
                if (started) {
                    withTimeoutOrNull(3000L) { def.await() }
                }
                log("Notify sẵn sàng: ${ch.uuid.toString().uppercase().take(8)}")
            }
        }
        delay(150L)
    }

    private suspend fun waitForSessionConfig(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (sessionConfigReceived) return true
            delay(50L)
        }
        return sessionConfigReceived
    }

    private suspend fun openL1Session(attempts: Int = 3, waitMs: Long = 2000L) {
        if (waitForSessionConfig(500L)) {
            log("Thiết bị chủ động gửi SessionConfig — kênh L1 đã mở.")
            delay(200L)
            return
        }

        val req = MiWearFrameCodec.encodeSessionConfigRequest(0)
        for (attempt in 1..attempts) {
            log("TX SessionConfig(30B) lần $attempt/$attempts...")
            writeRawFrame(req, "SessionConfig($attempt)")
            if (waitForSessionConfig(waitMs)) {
                log("Thiết bị đã phản hồi SessionConfig — kênh L1 đã mở.")
                delay(200L)
                return
            }
        }
        throw IllegalStateException("Thiết bị không mở phiên L1 (không nhận được SessionConfig). Hãy đóng hẳn Mi Fitness, đợi ~10 giây rồi kết nối lại.")
    }

    // MARK: - miwear-auth (Step 1 / 2 / 3; BLE uses device_type=1 iOS, Classic SPP uses device_type=0 Android)
    private suspend fun performMiWearAuth(authKey: ByteArray, region: String, isClassicSpp: Boolean) {
        val phoneNonce = MiWearCrypto.randomBytes(16)
        var step2Packet: MiWearParsedPacket? = null
        var matchedVariant = MiWearAuthVariant.COMMAND_AUTH_FIELD30

        val wrapsToTry = if (activeTransport == ActiveTransportKind.CLASSIC_SPP_V1) {
            SppV1ProtobufWrap.entries
        } else {
            listOf(SppV1ProtobufWrap.CHANNEL_OP1)
        }

        outer@ for (wrap in wrapsToTry) {
            if (activeTransport == ActiveTransportKind.CLASSIC_SPP_V1) {
                activeSppV1Wrap = wrap
            }
            for (variant in MiWearAuthVariant.entries) {
                val step1 = MiWearProtobuf.buildAuthStep1(phoneNonce, variant)
                val wrapTag = if (activeTransport == ActiveTransportKind.CLASSIC_SPP_V1) " [${wrap.label}]" else ""
                log("TX Auth Step 1 [${variant.label}]$wrapTag: phoneNonce=${MiWearCrypto.hexString(phoneNonce, 6)}...")
                sendPlainProtobuf(step1, "AuthStep1")
                val candidate = runCatching {
                    waitForPacket(3500L, "Auth Step 2 [${variant.label}]") { pkt ->
                        pkt.type == MiWearProtobuf.CommandType.ACCOUNT && pkt.subtype == 26
                    }
                }.getOrNull()
                if (candidate != null) {
                    step2Packet = candidate
                    matchedVariant = variant
                    log("RX Auth Step 2 OK với ${variant.label}$wrapTag!")
                    break@outer
                } else {
                    log("Chưa có phản hồi với ${variant.label}$wrapTag, thử biến thể kế tiếp...")
                }
            }
        }

        val step2 = step2Packet
            ?: throw IllegalStateException("Thiết bị không phản hồi Step 1. Hãy đóng hẳn Mi Fitness rồi thử lại.")
        val (watchNonce, watchHMAC) = MiWearProtobuf.parseAuthStep2(step2)
            ?: throw IllegalStateException("Không parse được watchNonce ở Step 2.")
        log("RX watchNonce=${MiWearCrypto.hexString(watchNonce, 6)}...")

        val keys = MiWearCrypto.deriveSessionKeys(authKey, phoneNonce, watchNonce)
        sessionKeys = keys

        val expectedWatchHMAC = MiWearCrypto.hmacSha256(keys.decKey, watchNonce + phoneNonce)
        val hmacMatches = expectedWatchHMAC.contentEquals(watchHMAC)
        watchHMACVerified = hmacMatches
        _state.update { it.copy(watchHMACVerified = hmacMatches) }
        if (hmacMatches) {
            log("Watch HMAC khớp 100% với AuthKey!")
        } else {
            log("CẢNH BÁO: Watch HMAC KHÔNG KHỚP với AuthKey (AuthKey có thể sai hoặc cũ) — tiếp tục gửi Step 3...")
        }

        val encryptedNonces = MiWearCrypto.hmacSha256(keys.encKey, phoneNonce + watchNonce)
        val devInfoProto = if (isClassicSpp) {
            MiWearProtobuf.buildAuthDeviceInfo(phoneModel = "Android", apiLevel = 34.0f, region = region, deviceType = 0)
        } else {
            MiWearProtobuf.buildAuthDeviceInfo(phoneModel = "iPhone", apiLevel = 18.0f, region = region, deviceType = 1)
        }
        val encryptedDevInfo = MiWearCrypto.aes128CCMEncrypt(
            plaintext = devInfoProto,
            key = keys.encKey,
            noncePrefix4 = keys.encNonce,
            counter = 0L
        )
        val step3 = MiWearProtobuf.buildAuthStep3(encryptedNonces, encryptedDevInfo, matchedVariant)
        val devTypeDesc = if (isClassicSpp) "Android(0)" else "iOS(1)"
        log("TX Auth Step 3 [${matchedVariant.label}]: deviceType=$devTypeDesc, ${encryptedDevInfo.size}B...")
        sendPlainProtobuf(step3, "AuthStep3")

        val step3Result = waitForPacket(6000L, "Auth Step 3") { pkt ->
            pkt.type == MiWearProtobuf.CommandType.ACCOUNT && pkt.subtype == 27
        }
        val st = MiWearProtobuf.parseAuthStep3Status(step3Result)
        log("RX Auth Step 3: status=${st?.toString() ?: "nil"}")
        if (st != null && st != 0 && st != 1) {
            throw IllegalStateException("Thiết bị từ chối Step 3 (status=$st — hãy kiểm tra lại AuthKey).")
        }
    }

    // MARK: - 10-Cipher Post-Auth Probe (Band 9 / 10 / 11 & Vela Watches)
    suspend fun probeBandCapabilities() {
        if (isProbing) return
        isProbing = true
        _state.update { it.copy(isProbing = true) }
        try {
            val getInfo = MiWearProtobuf.buildGetDeviceInfo()
            var foundInfo: MiWearDeviceInfo? = null

            val probeOrder = listOf(
                MiWearPostAuthCipherMode.VELA_V5_CTR,
                MiWearPostAuthCipherMode.MIWEAR_CTR_NONCE_BE,
                MiWearPostAuthCipherMode.CCM_SEQUENCE_LE,
                MiWearPostAuthCipherMode.CCM_COUNTER_0,
                MiWearPostAuthCipherMode.CCM_COUNTER_1,
                MiWearPostAuthCipherMode.MIWEAR_CTR_NONCE_LE,
                MiWearPostAuthCipherMode.CCM_COUNTER_0_BE,
                MiWearPostAuthCipherMode.CCM_TAG8_LE,
                MiWearPostAuthCipherMode.MIWEAR_CTR_ZERO_IV,
                MiWearPostAuthCipherMode.PLAIN
            )

            for (mode in probeOrder) {
                activeCipherMode = mode
                rxCipherMode = null
                ccmTxCounter = 0L
                ccmRxCounter = 0L
                log("PROBE GetDeviceInfo [${mode.label}]...")
                val resp = runCatching {
                    sendPostAuthProtobuf(getInfo, mode, "GetDeviceInfo")
                    waitForPacket(1800L, "GetDeviceInfo (${mode.label})") { pkt ->
                        pkt.type == MiWearProtobuf.CommandType.SYSTEM
                    }
                }.getOrNull()

                if (resp != null) {
                    foundInfo = MiWearProtobuf.parseDeviceInfo(resp)
                    var lockedTx = mode
                    val detectedRx = rxCipherMode
                    if (mode == MiWearPostAuthCipherMode.PLAIN && detectedRx != null && detectedRx.isEncrypted) {
                        log("RX đã khớp [${detectedRx.label}] qua Plain — thử xác nhận TX bằng [${detectedRx.label}]...")
                        val confirmResp = runCatching {
                            sendPostAuthProtobuf(getInfo, detectedRx, "GetDeviceInfo(confirm)")
                            waitForPacket(1800L, "GetDeviceInfo (${detectedRx.label})") { pkt ->
                                pkt.type == MiWearProtobuf.CommandType.SYSTEM
                            }
                        }.getOrNull()
                        if (confirmResp != null) {
                            foundInfo = MiWearProtobuf.parseDeviceInfo(confirmResp)
                            lockedTx = detectedRx
                            log("Xác nhận thành công TX/RX đồng bộ với [${detectedRx.label}]!")
                        } else {
                            lockedTx = MiWearPostAuthCipherMode.PLAIN
                            log("Giữ chế độ lai tương thích: TX=Plain(op=1), RX=${detectedRx.label}.")
                        }
                    }
                    activeCipherMode = lockedTx
                    val rxDesc = rxCipherMode?.let { " / RX=${it.label}" } ?: ""
                    log("Kênh sau Auth THÔNG với [TX=${lockedTx.label}$rxDesc]! Model=${foundInfo?.model ?: "?"}, FW=${foundInfo?.firmware ?: "?"}")
                    break
                } else {
                    log("GetDeviceInfo [${mode.label}] chưa phản hồi.")
                }
            }

            if (foundInfo == null) {
                activeCipherMode = null
                rxCipherMode = null
                _state.update { it.copy(activeCipherMode = null, rxCipherMode = null, supportsThirdPartyApp = null) }
                if (watchHMACVerified == false) {
                    log("CẢNH BÁO: AuthKey không khớp Watch HMAC ở Step 2. Hãy kiểm tra lại AuthKey!")
                } else {
                    log("Cảnh báo: Thiết bị chưa phản hồi GetDeviceInfo ở mọi chế độ mã hóa.")
                }
                return
            }

            _state.update {
                it.copy(
                    deviceInfo = foundInfo,
                    activeCipherMode = activeCipherMode,
                    rxCipherMode = rxCipherMode
                )
            }

            runCatching {
                val apps = refreshInstalledApps()
                _state.update { it.copy(supportsThirdPartyApp = true) }
                log("THIRDPARTY_APP (type=20) HỖ TRỢ! Tìm thấy ${apps.size} QuickApp đã cài.")
            }.onFailure {
                _state.update { it.copy(supportsThirdPartyApp = false) }
                log("GetDeviceInfo OK nhưng THIRDPARTY_APP (type=20) không phản hồi (firmware có thể khóa cài .rpk qua giao thức này).")
            }
        } finally {
            isProbing = false
            _state.update { it.copy(isProbing = false) }
        }
    }

    suspend fun refreshInstalledApps(): List<RpkAppInfo> {
        sendEncryptedProtobuf(MiWearProtobuf.buildGetAppList(), "GetAppList")
        val resp = waitForPacket(4000L, "GetAppList (20/0)") { pkt ->
            pkt.type == MiWearProtobuf.CommandType.THIRD_PARTY_APP && pkt.subtype == 0
        }
        val apps = MiWearProtobuf.parseAppList(resp)
        val summary = apps.joinToString(", ") { "${it.packageName}(v${it.versionCode})" }
        log("GetAppList: [$summary]")
        val found = apps.firstOrNull { it.packageName == TARGET_PACKAGE_NAME }
        targetAppRef = found?.ref
        if (found != null) {
            log("Đã thấy BandNotes v${found.versionCode} trên đồng hồ.")
        }
        _state.update { it.copy(installedApps = apps, targetAppRef = targetAppRef) }
        return apps
    }

    // MARK: - Install Signed .rpk over Mass Ch2 Plain (op=1)
    suspend fun installRpk(data: ByteArray): RpkAppInfo {
        if (!_state.value.connectionState.isReady) throw IllegalStateException("Chưa kết nối với thiết bị.")
        if (isProbing) throw IllegalStateException("Đang dò kênh mã hóa — vui lòng đợi vài giây rồi bấm lại.")
        if (activeCipherMode == null) throw IllegalStateException("Kênh mã hóa sau Auth chưa thông. Hãy kết nối lại.")
        if (_state.value.supportsThirdPartyApp == false) {
            throw IllegalStateException("Firmware không phản hồi THIRDPARTY_APP (type=20).")
        }
        if (sessionHijackDetected) {
            throw IllegalStateException("Phát hiện Mi Fitness đang chạy nền chiếm phiên Bluetooth. Hãy đóng hẳn Mi Fitness rồi kết nối lại.")
        }

        val meta = MiWearInstallSupport.parseRpkMetadata(data)
            ?: throw IllegalStateException("File .rpk không chứa manifest.json hợp lệ.")
        if (!meta.hasCertificate) {
            log("Cảnh báo: .rpk thiếu META-INF/CERT — Vela OS có thể từ chối cài.")
        }

        lastRpkInstallResult = null
        _state.update {
            it.copy(
                isInstallingRpk = true,
                installProgress = 0f,
                installStatusText = "Đang chuẩn bị cài đặt .rpk (${data.size / 1024} KB)..."
            )
        }

        try {
            val md5 = MiWearCrypto.md5(data)
            log("Chuẩn bị cài ${meta.packageName} v${meta.versionCode} (${data.size}B, MD5=${MiWearCrypto.hexString(md5)}) [mode=${activeCipherMode?.label}]...")

            sendEncryptedProtobuf(
                MiWearProtobuf.buildPrepareInstall(meta.packageName, meta.versionCode, data.size),
                "PrepareInstall"
            )
            val prepResp = waitForPacket(6000L, "PrepareInstall (20/1)") { pkt ->
                pkt.type == MiWearProtobuf.CommandType.THIRD_PARTY_APP
            }
            log("RX PrepareInstall: ${MiWearInstallSupport.describe(prepResp)}")
            val approvalCmd = MiWearProtobuf.parsePrepareInstallCmd(prepResp)
            if (approvalCmd != null) {
                if (approvalCmd != 0) throw IllegalStateException("Thiết bị từ chối cài đặt RPK (cmd=$approvalCmd).")
                log("Thiết bị đã PHÊ DUYỆT cài đặt RPK (cmd=0)!")
            } else if (prepResp.status != null && prepResp.status != 0) {
                throw IllegalStateException("Thiết bị từ chối PrepareInstall (status=${prepResp.status}).")
            }

            _state.update { it.copy(installStatusText = "Đang thương lượng truyền tệp (DataUpload)...") }
            sendEncryptedProtobuf(MiWearProtobuf.buildDataUploadRequest(md5, data.size, 64), "DataUploadReq")
            val uploadResp = waitForPacket(6000L, "DataUploadAck (22/0)") { pkt ->
                pkt.type == MiWearProtobuf.CommandType.DATA_UPLOAD
            }
            val ack = MiWearProtobuf.parseDataUploadAck(uploadResp)
            val resumePos = ack?.resumePosition ?: 0
            log("DataUpload sẵn sàng: resume=$resumePos, suggestedChunk=${ack?.chunkSize ?: 880}")

            val massBlock = MiWearInstallSupport.buildMassDataBlock(data, md5, resumePos)
            val fragments = MiWearInstallSupport.fragmentMassBlock(massBlock, maxFragmentSize = 880)
            log("Bắt đầu truyền 1 khối Mass (${fragments.size} mảnh, op=1 Plain, 70ms/mảnh)...")

            fragments.forEachIndexed { idx, frag ->
                sendChannelFrame(
                    channel = MiWearChannel.MASS,
                    opcode = MiWearOpcode.PLAIN,
                    payload = frag,
                    label = "Mass(${idx + 1}/${fragments.size})",
                    logVerbose = idx == 0 || idx + 1 == fragments.size
                )
                val prog = (idx + 1).toFloat() / maxOf(1, fragments.size)
                _state.update {
                    it.copy(
                        installProgress = prog,
                        installStatusText = "Đang cài BandNotes lên thiết bị (${(prog * 100).toInt()}%)..."
                    )
                }
                delay(70L)
            }

            log("Truyền xong ${fragments.size} mảnh, chờ thiết bị giải nén & xác nhận (tối đa 15s)...")
            _state.update { it.copy(installStatusText = "Đang chờ thiết bị giải nén & xác nhận...") }
            if (lastRpkInstallResult == null) {
                runCatching {
                    val resPkt = waitForPacket(15_000L, "InstallResult (20/2)") { pkt ->
                        pkt.type == MiWearProtobuf.CommandType.THIRD_PARTY_APP && pkt.subtype == 2
                    }
                    MiWearProtobuf.parseInstallResult(resPkt)?.let { lastRpkInstallResult = it }
                }
            }
            lastRpkInstallResult?.let { (st, pkg) ->
                log("Band báo InstallResult (20/2): pkg=$pkg, status=$st")
                delay(400L)
            }

            sendEncryptedProtobuf(MiWearProtobuf.buildGetAppList(), "GetAppList(verify)")
            val listReply = waitForPacket(5000L, "GetAppList sau cài (20/0)") { pkt ->
                pkt.type == MiWearProtobuf.CommandType.THIRD_PARTY_APP && pkt.subtype == 0
            }
            val apps = MiWearProtobuf.parseAppList(listReply)
            log("GetAppList sau cài: ${apps.map { it.packageName }}")

            val confirmed = apps.firstOrNull { it.packageName == meta.packageName }
                ?: (if (String(listReply.rawData, Charsets.ISO_8859_1).contains(meta.packageName)) {
                    RpkAppInfo(meta.packageName, ByteArray(0), meta.versionCode, true, meta.name)
                } else null)
                ?: throw IllegalStateException("Đã truyền xong Mass nhưng GetAppList chưa thấy ${meta.packageName}.")

            targetAppRef = confirmed.ref
            _state.update { it.copy(installedApps = apps, targetAppRef = confirmed.ref) }
            log("Cài đặt THÀNH CÔNG ${confirmed.name} v${confirmed.versionCode}!")

            val launched = runCatching { sendLaunchAndWaitForStatus(confirmed.ref) }.getOrDefault(false)
            runCatching { sendEncryptedProtobuf(MiWearProtobuf.buildPhoneAppStatus(confirmed.ref, 1), "PhoneAppStatus(1)") }
            interconnectOpen = true
            if (!launched) {
                log("Lưu ý: Thiết bị chưa tự báo 20/6 sau LaunchApp — hãy bấm 'Mở BandNotes trên đồng hồ' hoặc mở app trên cổ tay.")
            }
            return confirmed
        } finally {
            _state.update { it.copy(isInstallingRpk = false, installStatusText = "") }
        }
    }

    private suspend fun sendLaunchAndWaitForStatus(ref: RpkRef): Boolean {
        log("TX LaunchApp (20/4) page=pages/home...")
        sendEncryptedProtobuf(MiWearProtobuf.buildLaunchApp(ref, "pages/home"), "LaunchApp(pages/home)")
        val got1 = runCatching {
            waitForPacket(1800L, "AppStatusRequest (20/6)") { pkt ->
                pkt.type == MiWearProtobuf.CommandType.THIRD_PARTY_APP && pkt.subtype == 6
            }
        }.isSuccess
        if (got1) return true

        log("Thử lại LaunchApp (20/4) không kèm pageName (trang mặc định)...")
        sendEncryptedProtobuf(MiWearProtobuf.buildLaunchApp(ref, null), "LaunchApp(default)")
        return runCatching {
            waitForPacket(1800L, "AppStatusRequest (20/6)") { pkt ->
                pkt.type == MiWearProtobuf.CommandType.THIRD_PARTY_APP && pkt.subtype == 6
            }
        }.isSuccess
    }

    suspend fun launchTargetApp(packageName: String = TARGET_PACKAGE_NAME): Boolean {
        if (!_state.value.connectionState.isReady) throw IllegalStateException("Chưa kết nối với thiết bị.")
        if (targetAppRef == null || targetAppRef?.packageName != packageName) {
            val apps = refreshInstalledApps()
            val found = apps.firstOrNull { it.packageName == packageName }
                ?: throw IllegalStateException("Chưa cài QuickApp $packageName trên đồng hồ.")
            targetAppRef = found.ref
        }
        val ref = targetAppRef ?: throw IllegalStateException("Thiếu RpkRef cho $packageName.")
        val acked = sendLaunchAndWaitForStatus(ref)
        sendEncryptedProtobuf(MiWearProtobuf.buildPhoneAppStatus(ref, 1), "PhoneAppStatus(1)")
        interconnectOpen = true
        return acked
    }

    // MARK: - Interconnect Channel (20/4, 20/6, 20/7, 20/8, 20/9)
    suspend fun ensureInterconnectReady(packageName: String = TARGET_PACKAGE_NAME): RpkRef {
        if (!_state.value.connectionState.isReady) throw IllegalStateException("Chưa kết nối với thiết bị.")
        if (targetAppRef == null || targetAppRef?.fingerprint?.isEmpty() == true || targetAppRef?.packageName != packageName) {
            val apps = refreshInstalledApps()
            val found = apps.firstOrNull { it.packageName == packageName }
                ?: throw IllegalStateException("Chưa cài QuickApp $packageName trên đồng hồ.")
            targetAppRef = found.ref
        }
        val ref = targetAppRef ?: throw IllegalStateException("Thiếu RpkRef cho $packageName.")

        if (!interconnectOpen) {
            log("Mở QuickApp ${ref.packageName} (20/4) & bắt tay Interconnect (20/7)...")
            runCatching { sendLaunchAndWaitForStatus(ref) }
            sendEncryptedProtobuf(MiWearProtobuf.buildPhoneAppStatus(ref, 1), "PhoneAppStatus(1)")
            interconnectOpen = true
            delay(500L)
        } else {
            sendEncryptedProtobuf(MiWearProtobuf.buildPhoneAppStatus(ref, 1), "PhoneAppStatus(1)")
            delay(120L)
        }
        return ref
    }

    suspend fun sendInterconnectJson(
        obj: JSONObject,
        expectingCmd: String? = null,
        timeoutMs: Long = 4000L
    ): JSONObject? {
        val ref = targetAppRef ?: throw IllegalStateException("Kênh Interconnect chưa sẵn sàng.")
        val payload = obj.toString().toByteArray(Charsets.UTF_8)
        val pkt = MiWearProtobuf.buildSendInterconnectMessage(ref, payload)
        val cmdName = obj.optString("cmd", "")

        return if (expectingCmd != null) {
            val waiter = InterconnectWaiter(
                predicate = { it.optString("cmd") == expectingCmd },
                deferred = CompletableDeferred()
            )
            interconnectWaiters.add(waiter)
            try {
                sendEncryptedProtobuf(pkt, "IC:$cmdName")
                withTimeout(timeoutMs) { waiter.deferred.await() }
            } finally {
                interconnectWaiters.remove(waiter)
            }
        } else {
            sendEncryptedProtobuf(pkt, "IC:$cmdName", logVerbose = false)
            null
        }
    }

    suspend fun waitForInterconnectJson(
        timeoutMs: Long,
        predicate: (JSONObject) -> Boolean
    ): JSONObject {
        val waiter = InterconnectWaiter(predicate, CompletableDeferred())
        interconnectWaiters.add(waiter)
        return try {
            withTimeout(timeoutMs) { waiter.deferred.await() }
        } finally {
            interconnectWaiters.remove(waiter)
        }
    }

    private suspend fun waitForPacket(
        timeoutMs: Long,
        description: String,
        predicate: (MiWearParsedPacket) -> Boolean
    ): MiWearParsedPacket {
        val waiter = PacketWaiter(predicate, CompletableDeferred())
        packetWaiters.add(waiter)
        return try {
            withTimeout(timeoutMs) { waiter.deferred.await() }
        } catch (_: Exception) {
            throw IllegalStateException("Quá thời gian chờ: $description")
        } finally {
            packetWaiters.remove(waiter)
        }
    }

    // MARK: - Unified TX Helpers (BLE GATT + Classic SPP V2 + Classic SPP V1)
    private suspend fun sendChannelFrame(
        channel: MiWearChannel,
        opcode: MiWearOpcode,
        payload: ByteArray,
        label: String,
        logVerbose: Boolean = true
    ) {
        val frame = if (activeTransport == ActiveTransportKind.CLASSIC_SPP_V1) {
            MiWearSppV1Codec.encodeData(channel, opcode, payload, activeSppV1Wrap)
        } else {
            txCodec.encodeDataFrame(channel, opcode, payload)
        }
        writeRawFrame(frame, label, logVerbose)
    }

    private suspend fun sendPlainProtobuf(protobuf: ByteArray, label: String) {
        sendChannelFrame(MiWearChannel.PROTOBUF, MiWearOpcode.PLAIN, protobuf, label)
    }

    private suspend fun sendEncryptedProtobuf(
        protobuf: ByteArray,
        label: String = "EncPB",
        logVerbose: Boolean = true
    ) {
        sendPostAuthProtobuf(protobuf, activeCipherMode ?: MiWearPostAuthCipherMode.VELA_V5_CTR, label, logVerbose)
    }

    private suspend fun sendPostAuthProtobuf(
        protobuf: ByteArray,
        mode: MiWearPostAuthCipherMode,
        label: String,
        logVerbose: Boolean = true
    ) {
        val keys = sessionKeys
        if (keys == null) {
            sendPlainProtobuf(protobuf, label)
            return
        }
        val frameSeq = txCodec.peekNextSequence()
        val payload = MiWearCrypto.encryptPostAuth(protobuf, keys, mode, ccmTxCounter, frameSeq)
        val opcode = if (mode.isEncrypted) MiWearOpcode.ENCRYPTED else MiWearOpcode.PLAIN
        if (mode.isEncrypted) {
            ccmTxCounter = (ccmTxCounter + 1L) and 0xFFFFFFFFL
        }
        sendChannelFrame(MiWearChannel.PROTOBUF, opcode, payload, label, logVerbose)
    }

    private suspend fun writeRawFrame(frame: ByteArray, label: String, logVerbose: Boolean = true) {
        val spp = activeSppSocket
        if (spp != null) {
            if (logVerbose) {
                log("TX [SPP] $label (${frame.size}B): ${MiWearCrypto.hexString(frame, 20)}")
            }
            writeMutex.withLock {
                withContext(Dispatchers.IO) {
                    spp.outputStream.write(frame)
                    spp.outputStream.flush()
                }
            }
            return
        }

        val gatt = activeGatt ?: return
        val ch = writeCharacteristic ?: return
        val writeNoResp = (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        val writeType = if (writeNoResp) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        val mtu = maxOf(20, negotiatedPayloadMtu)
        val slices = MiWearFrameCodec.fragmentForMTU(frame, mtu)

        if (logVerbose) {
            log("TX [${ch.uuid.toString().uppercase().take(8)}] $label (${frame.size}B, mtu=$mtu): ${MiWearCrypto.hexString(frame, 20)}")
        }

        writeMutex.withLock {
            for (slice in slices) {
                val def = CompletableDeferred<Boolean>().also { charWriteDeferred = it }
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(ch, slice, writeType) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    ch.writeType = writeType
                    @Suppress("DEPRECATION")
                    ch.value = slice
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(ch)
                }
                if (ok) {
                    withTimeoutOrNull(1500L) { def.await() }
                } else {
                    delay(15L)
                }
            }
        }
    }

    // MARK: - RX Frame Decoding & Auto Cipher Detection
    private fun handleFrame(frame: MiWearFrame) {
        when (frame.type) {
            MiWearFrameType.ACK -> return
            MiWearFrameType.SESSION_CONFIG -> {
                log("RX SessionConfig (${frame.body.size}B): ${MiWearCrypto.hexString(frame.body, 22)}")
                sessionConfigReceived = true
                scope.launch {
                    runCatching {
                        writeRawFrame(MiWearFrameCodec.encodeAck(frame.sequence), "ACK-SessionConfig(${frame.sequence})")
                    }
                }
            }
            MiWearFrameType.DATA -> {
                scope.launch {
                    runCatching {
                        writeRawFrame(MiWearFrameCodec.encodeAck(frame.sequence), "ACK(${frame.sequence})", logVerbose = false)
                    }
                }
                if (frame.l2Channel != MiWearChannel.PROTOBUF) return
                val rawPayload = frame.l2Payload
                val parsed = decodeInboundProtobuf(frame.l2Opcode ?: MiWearOpcode.PLAIN, rawPayload, frame.sequence)
                if (parsed == null) {
                    consecutiveDecryptFailures++
                    val hmacStr = watchHMACVerified?.let { if (it) "OK" else "MISMATCH" } ?: "nil"
                    log("Cảnh báo: không giải mã được gói RX op=${frame.l2Opcode?.raw ?: 0} (seq=${frame.sequence}, ${rawPayload.size}B, watchHMAC=$hmacStr)")
                    if (!isProbing && consecutiveDecryptFailures >= 2 && !sessionHijackDetected) {
                        sessionHijackDetected = true
                        _state.update { it.copy(sessionHijackDetected = true) }
                        log("CẢNH BÁO: Mi Fitness chạy nền đang chiếm phiên Bluetooth! Hãy đóng hẳn Mi Fitness rồi kết nối lại.")
                    }
                    return
                }
                consecutiveDecryptFailures = 0
                handleParsedPacket(parsed)
            }
        }
    }

    private fun isStrictValidWearPacket(pkt: MiWearParsedPacket): Boolean {
        if (pkt.type !in 1..40 || pkt.subtype > 64) return false
        if (pkt.fields.none { it.number == 1 && it.varint != null }) return false
        if (pkt.fields.none { it.number == 2 && it.varint != null }) return false
        if (!pkt.fields.all { it.number in 1..120 }) return false
        if (pkt.type == MiWearProtobuf.CommandType.SYSTEM && pkt.subtype == 2 && pkt.rawData.size >= 12) {
            val body = pkt.firstBytes(4) ?: pkt.firstBytes(3) ?: return false
            if (body.isEmpty()) return false
            if (ProtoReader.parse(body) != null) return true
            val printable = body.count { (it.toInt() and 0xFF) in 0x20..0x7E }
            return printable >= 4
        }
        return true
    }

    private fun decodeInboundProtobuf(
        opcode: MiWearOpcode,
        payload: ByteArray,
        frameSequence: Int
    ): MiWearParsedPacket? {
        if (opcode == MiWearOpcode.PLAIN) return MiWearProtobuf.parsePacket(payload)
        val keys = sessionKeys ?: return null

        fun dedup(vararg vals: Long): List<Long> = vals.toList().distinct()

        fun tryMode(mode: MiWearPostAuthCipherMode, strictCTR: Boolean): Pair<MiWearParsedPacket, Long>? {
            if (!mode.isEncrypted) return null
            return when (mode) {
                MiWearPostAuthCipherMode.CCM_SEQUENCE_LE -> {
                    val seqCtr = (frameSequence and 0xFF).toLong()
                    val pt = MiWearCrypto.decryptPostAuth(payload, keys, mode, seqCtr, frameSequence) ?: return null
                    val pkt = MiWearProtobuf.parsePacket(pt) ?: return null
                    pkt to seqCtr
                }
                MiWearPostAuthCipherMode.CCM_COUNTER_0,
                MiWearPostAuthCipherMode.CCM_COUNTER_1,
                MiWearPostAuthCipherMode.CCM_COUNTER_0_BE,
                MiWearPostAuthCipherMode.CCM_TAG8_LE -> {
                    for (ctr in dedup(ccmRxCounter, (ccmRxCounter + 1L) and 0xFFFFFFFFL, frameSequence.toLong(), 0L, 1L, 2L, 3L, 4L, 5L)) {
                        val pt = MiWearCrypto.decryptPostAuth(payload, keys, mode, ctr, frameSequence) ?: continue
                        val pkt = MiWearProtobuf.parsePacket(pt) ?: continue
                        return pkt to ctr
                    }
                    null
                }
                MiWearPostAuthCipherMode.VELA_V5_CTR,
                MiWearPostAuthCipherMode.MIWEAR_CTR_ZERO_IV -> {
                    val pt = MiWearCrypto.decryptPostAuth(payload, keys, mode, 0L, frameSequence) ?: return null
                    val pkt = MiWearProtobuf.parsePacket(pt) ?: return null
                    if (!strictCTR || isStrictValidWearPacket(pkt)) pkt to 0L else null
                }
                MiWearPostAuthCipherMode.MIWEAR_CTR_NONCE_BE,
                MiWearPostAuthCipherMode.MIWEAR_CTR_NONCE_LE -> {
                    for (ctr in dedup(ccmRxCounter, 0L, 1L, frameSequence.toLong())) {
                        val pt = MiWearCrypto.decryptPostAuth(payload, keys, mode, ctr, frameSequence) ?: continue
                        val pkt = MiWearProtobuf.parsePacket(pt) ?: continue
                        if (isStrictValidWearPacket(pkt)) return pkt to ctr
                    }
                    null
                }
                MiWearPostAuthCipherMode.PLAIN -> null
            }
        }

        fun commitMatch(mode: MiWearPostAuthCipherMode, matchedCtr: Long, pkt: MiWearParsedPacket): MiWearParsedPacket {
            val effective = if (rxCipherMode == null && mode == MiWearPostAuthCipherMode.CCM_COUNTER_0 && ccmRxCounter == 0L && matchedCtr == 1L) {
                MiWearPostAuthCipherMode.CCM_COUNTER_1
            } else mode

            if (rxCipherMode != effective) {
                rxCipherMode = effective
                _state.update { it.copy(rxCipherMode = effective) }
                log("RX tự khớp chế độ giải mã: [${effective.label}] (ctr=$matchedCtr, seq=$frameSequence)")
            }

            when (effective) {
                MiWearPostAuthCipherMode.CCM_COUNTER_1 -> ccmRxCounter = matchedCtr
                MiWearPostAuthCipherMode.CCM_COUNTER_0,
                MiWearPostAuthCipherMode.CCM_COUNTER_0_BE,
                MiWearPostAuthCipherMode.CCM_TAG8_LE,
                MiWearPostAuthCipherMode.MIWEAR_CTR_NONCE_BE,
                MiWearPostAuthCipherMode.MIWEAR_CTR_NONCE_LE -> ccmRxCounter = (matchedCtr + 1L) and 0xFFFFFFFFL
                else -> ccmRxCounter = (ccmRxCounter + 1L) and 0xFFFFFFFFL
            }
            if (activeCipherMode == null) activeCipherMode = effective
            return pkt
        }

        // 1. Locked RX mode (or locked TX mode outside probe)
        rxCipherMode?.takeIf { it.isEncrypted }?.let { locked ->
            tryMode(locked, strictCTR = false)?.let { (pkt, ctr) -> return commitMatch(locked, ctr, pkt) }
        } ?: if (!isProbing) {
            activeCipherMode?.takeIf { it.isEncrypted }?.let { active ->
                tryMode(active, strictCTR = false)?.let { (pkt, ctr) -> return commitMatch(active, ctr, pkt) }
            }
        } else Unit

        // 2. Authenticated CCM modes first (zero false positives)
        for (m in listOf(
            MiWearPostAuthCipherMode.CCM_SEQUENCE_LE,
            MiWearPostAuthCipherMode.CCM_COUNTER_0,
            MiWearPostAuthCipherMode.CCM_COUNTER_0_BE,
            MiWearPostAuthCipherMode.CCM_TAG8_LE
        )) {
            tryMode(m, strictCTR = false)?.let { (pkt, ctr) -> return commitMatch(m, ctr, pkt) }
        }

        // 2b. Prepended 4-byte LE counter CCM check
        if (payload.size > 8) {
            val prependedLE = (payload[0].toLong() and 0xFFL) or
                ((payload[1].toLong() and 0xFFL) shl 8) or
                ((payload[2].toLong() and 0xFFL) shl 16) or
                ((payload[3].toLong() and 0xFFL) shl 24)
            val body = payload.copyOfRange(4, payload.size)
            val pt = MiWearCrypto.aes128CCMDecrypt(body, keys.decKey, keys.decNonce, prependedLE, tagLength = 4, bigEndianCounter = false)
            val pkt = pt?.let { MiWearProtobuf.parsePacket(it) }
            if (pkt != null) {
                log("RX khớp MiWear-CCM(prepended-ctr=$prependedLE)!")
                ccmRxCounter = (prependedLE + 1L) and 0xFFFFFFFFL
                return pkt
            }
        }

        // 3. CTR modes with strict WearPacket validation
        val ctrModes = mutableListOf<MiWearPostAuthCipherMode>()
        activeCipherMode?.takeIf { it.isEncrypted && !it.isCCM }?.let { ctrModes.add(it) }
        for (m in listOf(
            MiWearPostAuthCipherMode.VELA_V5_CTR,
            MiWearPostAuthCipherMode.MIWEAR_CTR_NONCE_BE,
            MiWearPostAuthCipherMode.MIWEAR_CTR_NONCE_LE,
            MiWearPostAuthCipherMode.MIWEAR_CTR_ZERO_IV
        )) {
            if (m !in ctrModes) ctrModes.add(m)
        }
        for (m in ctrModes) {
            tryMode(m, strictCTR = true)?.let { (pkt, ctr) -> return commitMatch(m, ctr, pkt) }
        }
        return null
    }

    private fun handleParsedPacket(packet: MiWearParsedPacket) {
        log("RX PB ${MiWearInstallSupport.describe(packet)}")

        if (packet.type == MiWearProtobuf.CommandType.THIRD_PARTY_APP && packet.subtype == 2) {
            MiWearProtobuf.parseInstallResult(packet)?.let { res ->
                lastRpkInstallResult = res
                log("Thiết bị báo InstallResult (20/2): pkg=${res.second}, status=${res.first}")
            }
        }

        if (packet.type == MiWearProtobuf.CommandType.THIRD_PARTY_APP && packet.subtype == 6) {
            MiWearProtobuf.parseAppStatusRequest(packet)?.let { ref ->
                if (ref.packageName == TARGET_PACKAGE_NAME) {
                    targetAppRef = ref
                    interconnectOpen = true
                    _state.update { it.copy(targetAppRef = ref) }
                    scope.launch {
                        runCatching { sendEncryptedProtobuf(MiWearProtobuf.buildPhoneAppStatus(ref, 1), "Auto-PhoneAppStatus(1)") }
                    }
                    log("Thiết bị mở ${ref.packageName} → tự động trả 20/7 (connected).")
                }
            }
        }

        if (packet.type == MiWearProtobuf.CommandType.THIRD_PARTY_APP && packet.subtype == 9) {
            MiWearProtobuf.parseInterconnectMessage(packet)?.let { (ref, payload) ->
                if (ref.packageName == TARGET_PACKAGE_NAME) {
                    targetAppRef = ref
                    interconnectOpen = true
                    _state.update { it.copy(targetAppRef = ref) }
                }
                val text = payload.toString(Charsets.UTF_8)
                log("RX Interconnect (20/9) [${ref.packageName}]: $text")
                runCatching { JSONObject(text) }.getOrNull()?.let { json ->
                    val waiter = interconnectWaiters.firstOrNull { it.predicate(json) }
                    if (waiter != null) {
                        interconnectWaiters.remove(waiter)
                        waiter.deferred.complete(json)
                        return
                    }
                }
            }
        }

        val waiter = packetWaiters.firstOrNull { it.predicate(packet) }
        if (waiter != null) {
            packetWaiters.remove(waiter)
            waiter.deferred.complete(packet)
        }
    }

    // MARK: - BluetoothGattCallback (API 26..35 Compatible)
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt != activeGatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                log("Đã kết nối GATT tới ${gatt.device?.name ?: "Xiaomi Band"}.")
                connectDeferred?.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val pending = connectDeferred
                if (pending != null && !pending.isCompleted) {
                    pending.completeExceptionally(IllegalStateException("Mất kết nối GATT (status=$status)."))
                    log("GATT ngắt trong lúc kết nối (status=$status).")
                    return
                }
                closeGattInternal()
                resetSessionState()
                _state.update { it.copy(connectionState = BandConnectionState.Disconnected) }
                log("Thiết bị đã ngắt kết nối BLE (status=$status).")
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt != activeGatt) return
            mtuDeferred?.complete(if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt != activeGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                servicesDeferred?.complete(Unit)
            } else {
                servicesDeferred?.completeExceptionally(IllegalStateException("discoverServices thất bại (status=$status)."))
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (gatt != activeGatt) return
            descriptorWriteDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (gatt != activeGatt) return
            charWriteDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (gatt != activeGatt) return
            onIncomingBytes(characteristic, value)
        }

        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (gatt != activeGatt) return
            val value = characteristic.value ?: return
            onIncomingBytes(characteristic, value)
        }

        private fun onIncomingBytes(characteristic: BluetoothGattCharacteristic, data: ByteArray) {
            if (data.isEmpty()) return
            val key = characteristic.uuid.toString().uppercase()
            log("RX [${key.take(8)}] (${data.size}B): ${MiWearCrypto.hexString(data, 24)}")
            val codec = synchronized(rxCodecs) {
                rxCodecs.getOrPut(key) { MiWearFrameCodec() }
            }
            val frames = codec.appendReceivedBytes(data)
            for (frame in frames) {
                handleFrame(frame)
            }
        }
    }
}
