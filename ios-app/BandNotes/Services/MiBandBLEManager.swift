import Foundation
import CoreBluetooth

public struct DiscoveredBandDevice: Identifiable, Equatable {
    public let id: UUID
    public let name: String
    public let rssi: Int
    public let isSystemConnected: Bool
}

public enum BandConnectionState: Equatable {
    case disconnected
    case scanning
    case connecting
    case handshaking
    case authenticating
    case ready
    case failed(String)

    public var label: String {
        switch self {
        case .disconnected: return "Chưa kết nối"
        case .scanning: return "Đang tìm Mi Band..."
        case .connecting: return "Đang kết nối BLE..."
        case .handshaking: return "Đang mở phiên L1..."
        case .authenticating: return "Đang xác thực..."
        case .ready: return "Đã kết nối"
        case .failed(let msg): return "Lỗi: \(msg)"
        }
    }

    public var isReady: Bool {
        if case .ready = self { return true }
        return false
    }
}

@MainActor
public final class MiBandBLEManager: NSObject, ObservableObject {
    public nonisolated static let targetPackageName = "com.band11.notes"

    private nonisolated static let serviceFE95 = CBUUID(string: "FE95")
    private nonisolated static let notifyCharShortV2 = "005E"
    private nonisolated static let writeCharShortV2  = "005F"
    private nonisolated static let notifyCharShortV1 = "0051"
    private nonisolated static let writeCharShortV1  = "0052"

    @Published public var bluetoothState: CBManagerState = .unknown
    @Published public var connectionState: BandConnectionState = .disconnected
    @Published public var discoveredDevices: [DiscoveredBandDevice] = []
    @Published public var connectedPeripheralName: String = ""
    @Published public var deviceInfo: MiWearDeviceInfo?
    @Published public var activeCipherMode: MiWearPostAuthCipherMode?
    @Published public var rxCipherMode: MiWearPostAuthCipherMode?
    @Published public var watchHMACVerified: Bool?
    @Published public var supportsThirdPartyApp: Bool?
    @Published public var isProbing: Bool = false
    @Published public var sessionHijackDetected: Bool = false
    @Published public var installedApps: [RpkAppInfo] = []
    @Published public var targetAppRef: RpkRef?
    @Published public var interconnectOpen: Bool = false
    @Published public var installProgress: Double = 0
    @Published public var installStatusText: String = ""
    @Published public var isInstallingRpk: Bool = false
    @Published public var logs: [String] = []

    private var centralManager: CBCentralManager!
    private var peripheralsById: [UUID: CBPeripheral] = [:]
    private var activePeripheral: CBPeripheral?
    private var writeCharacteristic: CBCharacteristic?
    private var notifyCharacteristics: [CBCharacteristic] = []

    private let txCodec = MiWearFrameCodec()
    private var rxCodecs: [String: MiWearFrameCodec] = [:]
    private let handshakeGate = MiWearHandshakeGate()
    private let packetWaiter = MiWearPacketWaiter()

    private var sessionKeys: MiWearSessionKeys?
    private var ccmTxCounter: UInt32 = 0
    private var ccmRxCounter: UInt32 = 0
    private var consecutiveDecryptFailures: Int = 0
    private var lastRPKInstallResult: (status: UInt32, packageName: String)?
    private var pendingConnectContinuation: CheckedContinuation<Void, Error>?
    private var pendingDiscoveryContinuation: CheckedContinuation<Void, Error>?

    private struct PendingInterconnectWaiter {
        let id: UUID
        let predicate: ([String: Any]) -> Bool
        let continuation: CheckedContinuation<[String: Any], Error>
        var timeoutTask: Task<Void, Never>?
    }
    private var interconnectWaiters: [PendingInterconnectWaiter] = []

    public override init() {
        super.init()
        centralManager = CBCentralManager(delegate: self, queue: nil)
    }

    public func log(_ message: String) {
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss"
        let line = "[\(formatter.string(from: Date()))] \(message)"
        logs.insert(line, at: 0)
        if logs.count > 200 {
            logs.removeLast(logs.count - 200)
        }
    }

    // MARK: - AuthKey Parsing (accepts 32-char hex OR 16-byte Base64)
    nonisolated public static func parseAuthKeyData(_ input: String) -> Data? {
        let trimmed = input.trimmingCharacters(in: .whitespacesAndNewlines)
        if let hex = MiWearCrypto.dataFromHex(trimmed), hex.count == 16 {
            return hex
        }
        if let b64 = Data(base64Encoded: trimmed, options: .ignoreUnknownCharacters), b64.count == 16 {
            return b64
        }
        return nil
    }

    // MARK: - Discovery (retrieveConnectedPeripherals + scanForPeripherals)
    public func startDiscovery() {
        guard centralManager.state == .poweredOn else {
            log("Bluetooth chưa bật (state=\(centralManager.state.rawValue)).")
            return
        }
        discoveredDevices.removeAll()
        peripheralsById.removeAll()
        if !connectionState.isReady {
            connectionState = .scanning
        }

        let connected = centralManager.retrieveConnectedPeripherals(withServices: [Self.serviceFE95])
        for p in connected {
            peripheralsById[p.identifier] = p
            upsertDevice(p, rssi: -45, isSystemConnected: true)
        }
        log("Tìm thấy \(connected.count) thiết bị FE95 đang nối hệ thống; quét BLE 8s...")

        centralManager.scanForPeripherals(
            withServices: [Self.serviceFE95],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )

        Task {
            try? await Task.sleep(nanoseconds: 8_000_000_000)
            self.stopDiscovery()
        }
    }

    public func stopDiscovery() {
        centralManager.stopScan()
        if case .scanning = connectionState {
            connectionState = .disconnected
        }
    }

    private func upsertDevice(_ peripheral: CBPeripheral, rssi: Int, isSystemConnected: Bool) {
        let item = DiscoveredBandDevice(
            id: peripheral.identifier,
            name: peripheral.name ?? "Xiaomi Band",
            rssi: rssi,
            isSystemConnected: isSystemConnected
        )
        if let idx = discoveredDevices.firstIndex(where: { $0.id == item.id }) {
            discoveredDevices[idx] = item
        } else {
            discoveredDevices.append(item)
        }
    }

    // MARK: - Connect & Full Handshake (matching battle-tested Band11PhotoVault sequence)
    public func connect(deviceID: UUID, authKeyHex: String, region: String = "CN") async throws {
        guard let authKey = Self.parseAuthKeyData(authKeyHex) else {
            connectionState = .failed("AuthKey phải dài đúng 32 ký tự hex (hoặc Base64 16 byte)")
            throw MiWearProtocolError.invalidAuthKey
        }
        guard centralManager.state == .poweredOn else {
            throw MiWearProtocolError.notConnected
        }

        stopDiscovery()
        let peripheral: CBPeripheral
        if let cached = peripheralsById[deviceID] {
            peripheral = cached
        } else if let sys = centralManager.retrieveConnectedPeripherals(withServices: [Self.serviceFE95]).first(where: { $0.identifier == deviceID }) {
            peripheralsById[deviceID] = sys
            peripheral = sys
        } else if let retrieved = centralManager.retrievePeripherals(withIdentifiers: [deviceID]).first {
            peripheralsById[deviceID] = retrieved
            peripheral = retrieved
        } else {
            throw MiWearProtocolError.notConnected
        }

        resetSessionState()
        activePeripheral = peripheral
        connectedPeripheralName = peripheral.name ?? "Xiaomi Band"
        connectionState = .connecting
        log("Kết nối tới \(connectedPeripheralName) (key \(MiWearCrypto.hexString(authKey).prefix(8))...)...")

        do {
            try await connectPeripheral(peripheral)
            try await discoverFE95Characteristics(peripheral)

            connectionState = .handshaking
            try await openL1Session()

            connectionState = .authenticating
            try await performMiWearAuth(authKey: authKey, region: region)

            connectionState = .ready
            log("Xác thực miwear-auth THÀNH CÔNG! Đang dò kênh mã hóa & firmware...")

            // Give Band 11 a brief moment to process ACK(1) and switch into post-auth mode
            try? await Task.sleep(nanoseconds: 150_000_000)
            await probeBandCapabilities()
        } catch {
            connectionState = .failed(error.localizedDescription)
            log("Kết nối thất bại: \(error.localizedDescription)")
            throw error
        }
    }

    public func disconnect() {
        if let ref = targetAppRef, interconnectOpen, connectionState.isReady {
            let pkt = MiWearProtobuf.buildPhoneAppStatus(ref: ref, status: 2)
            try? sendEncryptedProtobuf(pkt)
        }
        if let p = activePeripheral {
            centralManager.cancelPeripheralConnection(p)
        }
        resetSessionState()
        connectionState = .disconnected
        log("Đã ngắt kết nối Mi Band.")
    }

    private func resetSessionState() {
        pendingConnectContinuation?.resume(throwing: CancellationError())
        pendingConnectContinuation = nil
        pendingDiscoveryContinuation?.resume(throwing: CancellationError())
        pendingDiscoveryContinuation = nil
        txCodec.reset()
        rxCodecs.removeAll()
        handshakeGate.reset()
        packetWaiter.cancelAll()
        cancelAllInterconnectWaiters(error: CancellationError())
        sessionKeys = nil
        activeCipherMode = nil
        rxCipherMode = nil
        watchHMACVerified = nil
        supportsThirdPartyApp = nil
        isProbing = false
        sessionHijackDetected = false
        ccmTxCounter = 0
        ccmRxCounter = 0
        consecutiveDecryptFailures = 0
        lastRPKInstallResult = nil
        writeCharacteristic = nil
        notifyCharacteristics.removeAll()
        interconnectOpen = false
        targetAppRef = nil
        deviceInfo = nil
    }

    // MARK: - BLE Low-Level Steps
    private func connectPeripheral(_ peripheral: CBPeripheral) async throws {
        peripheral.delegate = self
        if peripheral.state == .connected { return }
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            self.pendingConnectContinuation = cont
            self.centralManager.connect(peripheral, options: nil)
        }
    }

    private func discoverFE95Characteristics(_ peripheral: CBPeripheral) async throws {
        peripheral.delegate = self
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            self.pendingDiscoveryContinuation = cont
            peripheral.discoverServices([Self.serviceFE95])
        }

        let notifyIDs = notifyCharacteristics.map { $0.uuid.uuidString }
        guard !notifyIDs.isEmpty, writeCharacteristic != nil else {
            throw MiWearProtocolError.handshakeFailed("Không tìm thấy cặp đặc tính Notify/Write trên FE95.")
        }

        handshakeGate.expectNotifications(ids: notifyIDs)
        for ch in notifyCharacteristics {
            rxCodecs[ch.uuid.uuidString] = MiWearFrameCodec()
            peripheral.setNotifyValue(true, for: ch)
        }
        log("Đợi xác nhận CCCD cho \(notifyIDs.joined(separator: ", "))...")
        try await handshakeGate.waitForAllNotifications(timeoutSeconds: 6.0)
        // Safety settling delay after both 005E & 005F finish CCCD confirmation
        try await Task.sleep(nanoseconds: 150_000_000)
    }

    private func openL1Session() async throws {
        if await handshakeGate.waitForSessionConfig(timeoutSeconds: 0.5) {
            log("Band chủ động gửi SessionConfig — kênh L1 đã mở.")
            try await Task.sleep(nanoseconds: 200_000_000)
            return
        }

        let reqFrame = MiWearFrameCodec.encodeSessionConfigRequest(sequence: 0)
        for attempt in 1...3 {
            log("TX SessionConfig(22B) lần \(attempt)/3...")
            writeRawFrame(reqFrame, label: "SessionConfig(\(attempt))")
            if await handshakeGate.waitForSessionConfig(timeoutSeconds: 2.0) {
                log("Band đã phản hồi SessionConfig — kênh L1 đã mở.")
                try await Task.sleep(nanoseconds: 200_000_000)
                return
            }
        }
        throw MiWearProtocolError.handshakeFailed("Band không mở phiên L1 (không nhận được SessionConfig). Hãy vuốt tắt hẳn Mi Fitness, đợi ~10 giây rồi kết nối lại.")
    }

    // MARK: - Auth Step 1 / 2 / 3 (miwear-auth)
    private func performMiWearAuth(authKey: Data, region: String) async throws {
        let phoneNonce = MiWearCrypto.randomBytes(16)
        var step2Packet: MiWearParsedPacket?
        var matchedVariant: MiWearAuthVariant = .commandAuthField30

        for variant in MiWearAuthVariant.allCases {
            let step1 = MiWearProtobuf.buildAuthStep1(phoneNonce: phoneNonce, variant: variant)
            log("TX Auth Step 1 [\(variant.rawValue)]: phoneNonce=\(MiWearCrypto.hexString(phoneNonce).prefix(12))...")
            sendPlainProtobuf(step1, label: "AuthStep1")
            do {
                let candidate = try await packetWaiter.wait(timeoutSeconds: 4.0, description: "Auth Step 2 [\(variant.rawValue)]") { pkt in
                    pkt.type == MiWearProtobuf.CommandType.account && pkt.subtype == 26
                }
                step2Packet = candidate
                matchedVariant = variant
                log("RX Auth Step 2 OK với \(variant.rawValue)!")
                break
            } catch {
                log("Chưa có phản hồi với \(variant.rawValue), thử biến thể kế tiếp...")
            }
        }

        guard let step2 = step2Packet else {
            throw MiWearProtocolError.authFailed("Band không phản hồi Step 1. Hãy vuốt tắt hẳn Mi Fitness rồi thử lại.")
        }

        guard let (watchNonce, watchHMAC) = MiWearProtobuf.parseAuthStep2(step2) else {
            throw MiWearProtocolError.authFailed("Không parse được watchNonce ở Step 2.")
        }
        log("RX watchNonce=\(MiWearCrypto.hexString(watchNonce).prefix(12))...")

        let keys = MiWearCrypto.deriveSessionKeys(authKey: authKey, phoneNonce: phoneNonce, watchNonce: watchNonce)
        self.sessionKeys = keys

        var watchProofInput = Data()
        watchProofInput.append(watchNonce)
        watchProofInput.append(phoneNonce)
        let expectedWatchHMAC = MiWearCrypto.hmacSHA256(key: keys.decKey, message: watchProofInput)
        let hmacMatches = (expectedWatchHMAC == watchHMAC)
        self.watchHMACVerified = hmacMatches
        if hmacMatches {
            log("Watch HMAC khớp 100% với AuthKey!")
        } else {
            log("CẢNH BÁO: Watch HMAC KHÔNG KHỚP với AuthKey (AuthKey có thể sai hoặc cũ) — tiếp tục gửi Step 3 để kiểm chứng...")
        }

        var phoneProofInput = Data()
        phoneProofInput.append(phoneNonce)
        phoneProofInput.append(watchNonce)
        let encryptedNonces = MiWearCrypto.hmacSHA256(key: keys.encKey, message: phoneProofInput)

        let devInfoProto = MiWearProtobuf.buildAuthDeviceInfo(phoneModel: "iPhone", apiLevel: 18.0, region: region)
        let encryptedDevInfo = MiWearCrypto.aes128CCMEncrypt(
            plaintext: devInfoProto,
            key: keys.encKey,
            noncePrefix4: keys.encNonce,
            counter: 0
        )
        let step3 = MiWearProtobuf.buildAuthStep3(
            encryptedNonces: encryptedNonces,
            encryptedDeviceInfo: encryptedDevInfo,
            variant: matchedVariant
        )

        log("TX Auth Step 3 [\(matchedVariant.rawValue)]: deviceType=iOS(1), \(encryptedDevInfo.count)B...")
        sendPlainProtobuf(step3, label: "AuthStep3")
        let step3Result = try await packetWaiter.wait(timeoutSeconds: 6.0, description: "Auth Step 3") { pkt in
            pkt.type == MiWearProtobuf.CommandType.account && pkt.subtype == 27
        }
        let status = MiWearProtobuf.parseAuthStep3Status(step3Result)
        log("RX Auth Step 3: status=\(status.map(String.init) ?? "nil")")
        if let st = status, st != 0 && st != 1 {
            throw MiWearProtocolError.authFailed("Band từ chối Step 3 (status=\(st) — hãy kiểm tra lại AuthKey).")
        }
    }

    // MARK: - Post-Auth Cipher Probe & App List (Band 9 / 10 / 11 & Vela Watches)
    public func probeBandCapabilities() async {
        guard !isProbing else { return }
        isProbing = true
        defer { isProbing = false }

        let getInfo = MiWearProtobuf.buildGetDeviceInfo()
        var foundDeviceInfo: MiWearDeviceInfo?

        let probeOrder: [MiWearPostAuthCipherMode] = [
            .velaV5CTR,
            .miWearCTRNonceBE,
            .ccmSequenceLE,
            .ccmCounter0,
            .ccmCounter1,
            .miWearCTRNonceLE,
            .ccmCounter0BE,
            .ccmTag8LE,
            .miWearCTRZeroIV,
            .plain
        ]

        for mode in probeOrder {
            activeCipherMode = mode
            rxCipherMode = nil
            ccmTxCounter = 0
            ccmRxCounter = 0
            log("PROBE GetDeviceInfo [\(mode.rawValue)]...")
            do {
                try sendPostAuthProtobuf(getInfo, mode: mode, label: "GetDeviceInfo")
                let resp = try await packetWaiter.wait(timeoutSeconds: 1.8, description: "GetDeviceInfo (\(mode.rawValue))") { pkt in
                    pkt.type == MiWearProtobuf.CommandType.system
                }
                foundDeviceInfo = MiWearProtobuf.parseDeviceInfo(resp)
                var lockedTxMode = mode

                // If Band accepted Plain(op=1) on TX and replied with an auto-detected encrypted RX mode,
                // verify whether Band also accepts that encrypted mode on TX; otherwise keep hybrid mode.
                if mode == .plain, let detectedRx = rxCipherMode, detectedRx.isEncrypted {
                    log("RX đã khớp [\(detectedRx.rawValue)] qua Plain — thử xác nhận TX bằng [\(detectedRx.rawValue)]...")
                    do {
                        try sendPostAuthProtobuf(getInfo, mode: detectedRx, label: "GetDeviceInfo(confirm)")
                        let confirmResp = try await packetWaiter.wait(timeoutSeconds: 1.8, description: "GetDeviceInfo (\(detectedRx.rawValue))") { pkt in
                            pkt.type == MiWearProtobuf.CommandType.system
                        }
                        foundDeviceInfo = MiWearProtobuf.parseDeviceInfo(confirmResp)
                        lockedTxMode = detectedRx
                        log("Xác nhận thành công TX/RX đồng bộ với [\(detectedRx.rawValue)]!")
                    } catch {
                        lockedTxMode = .plain
                        log("Giữ chế độ lai tương thích: TX=Plain(op=1), RX=\(detectedRx.rawValue).")
                    }
                }

                activeCipherMode = lockedTxMode
                let rxDesc = rxCipherMode.map { " / RX=\($0.rawValue)" } ?? ""
                log("Kênh sau Auth THÔNG với [TX=\(lockedTxMode.rawValue)\(rxDesc)]! Model=\(foundDeviceInfo?.model ?? "?"), FW=\(foundDeviceInfo?.firmware ?? "?")")
                break
            } catch {
                log("GetDeviceInfo [\(mode.rawValue)] chưa phản hồi.")
            }
        }

        guard let info = foundDeviceInfo else {
            activeCipherMode = nil
            rxCipherMode = nil
            supportsThirdPartyApp = nil
            if watchHMACVerified == false {
                log("CẢNH BÁO: AuthKey không khớp với Watch HMAC ở Step 2 nên không thể giải mã gói từ thiết bị. Hãy kiểm tra hoặc trích xuất lại AuthKey mới nhất từ Mi Fitness!")
            } else {
                let hmacStr = watchHMACVerified.map { $0 ? "OK" : "MISMATCH" } ?? "nil"
                log("Cảnh báo: Thiết bị chưa phản hồi GetDeviceInfo ở mọi chế độ mã hóa (watchHMAC=\(hmacStr)).")
            }
            return
        }
        self.deviceInfo = info

        do {
            let apps = try await refreshInstalledApps()
            supportsThirdPartyApp = true
            log("THIRDPARTY_APP (type=20) HỖ TRỢ! Tìm thấy \(apps.count) QuickApp đã cài.")
        } catch {
            supportsThirdPartyApp = false
            log("GetDeviceInfo OK nhưng THIRDPARTY_APP (type=20) không phản hồi (firmware Global stock có thể khóa cài .rpk qua BLE).")
        }
    }

    public func refreshInstalledApps() async throws -> [RpkAppInfo] {
        try sendEncryptedProtobuf(MiWearProtobuf.buildGetAppList(), label: "GetAppList")
        let resp = try await packetWaiter.wait(timeoutSeconds: 4.0, description: "GetAppList (20/0)") { pkt in
            pkt.type == MiWearProtobuf.CommandType.thirdPartyApp && pkt.subtype == 0
        }
        let apps = MiWearProtobuf.parseAppList(resp)
        self.installedApps = apps
        let summary = apps.map { "\($0.packageName)(v\($0.versionCode))" }.joined(separator: ", ")
        log("GetAppList: [\(summary)]")
        if let found = apps.first(where: { $0.packageName == Self.targetPackageName }) {
            self.targetAppRef = found.ref
            log("Đã thấy BandNotes v\(found.versionCode) trên đồng hồ.")
        } else {
            self.targetAppRef = nil
        }
        return apps
    }

    // MARK: - Install Signed .rpk over Mass Channel 2 (op=1 Plain)
    public func installRpk(data: Data) async throws -> RpkAppInfo {
        guard connectionState.isReady else { throw MiWearProtocolError.notConnected }
        guard !isProbing else {
            throw MiWearProtocolError.installFailed("Đang dò kênh mã hóa & kiểm tra thiết bị — vui lòng đợi vài giây rồi bấm lại.")
        }
        guard activeCipherMode != nil else {
            throw MiWearProtocolError.installFailed("Kênh mã hóa sau Auth chưa thông (GetDeviceInfo chưa phản hồi). Hãy kết nối lại.")
        }
        if supportsThirdPartyApp == false {
            throw MiWearProtocolError.thirdPartyUnsupported
        }
        if sessionHijackDetected {
            throw MiWearProtocolError.installFailed("Phát hiện Mi Fitness chạy nền đã chiếm lại phiên BLE. Hãy vuốt tắt hẳn Mi Fitness rồi bấm Kết nối lại.")
        }
        guard let meta = MiWearInstallSupport.parseRpkMetadata(from: data) else {
            throw MiWearProtocolError.installFailed("File .rpk không chứa manifest.json hợp lệ.")
        }
        if !meta.hasCertificate {
            log("Cảnh báo: .rpk thiếu META-INF/CERT — Vela OS có thể từ chối cài.")
        }

        isInstallingRpk = true
        installProgress = 0
        installStatusText = "Đang chuẩn bị cài đặt .rpk (\(data.count / 1024) KB)..."
        lastRPKInstallResult = nil
        defer {
            isInstallingRpk = false
            installStatusText = ""
        }

        let size = UInt32(data.count)
        let md5 = MiWearCrypto.md5(data)
        log("Chuẩn bị cài \(meta.packageName) v\(meta.versionCode) (\(data.count)B, MD5=\(MiWearCrypto.hexString(md5))) [mode=\(activeCipherMode?.rawValue ?? "?")]...")

        // 1. 20/1 PrepareInstall (match Band11PhotoVault: accept any type=20 reply & inspect approval cmd/status)
        try sendEncryptedProtobuf(MiWearProtobuf.buildPrepareInstall(
            packageName: meta.packageName,
            versionCode: meta.versionCode,
            size: size
        ), label: "PrepareInstall")
        let prepResp: MiWearParsedPacket
        do {
            prepResp = try await packetWaiter.wait(timeoutSeconds: 6.0, description: "PrepareInstall (20/1)") { pkt in
                pkt.type == MiWearProtobuf.CommandType.thirdPartyApp
            }
        } catch {
            if sessionHijackDetected {
                throw MiWearProtocolError.installFailed("Mi Fitness đang chạy nền cướp phiên BLE nên Band không trả lời PrepareInstall. Hãy vuốt tắt hẳn Mi Fitness rồi kết nối lại.")
            }
            throw MiWearProtocolError.installFailed("Quá thời gian chờ PrepareInstall (20/1). Nếu Mi Fitness đang mở ngầm, hãy vuốt tắt hẳn Mi Fitness rồi kết nối lại.")
        }
        log("RX PrepareInstall: \(MiWearInstallSupport.describe(prepResp))")
        if let approvalCmd = MiWearProtobuf.parsePrepareInstallCmd(prepResp) {
            guard approvalCmd == 0 else {
                throw MiWearProtocolError.installFailed("Band từ chối cài đặt RPK (rpkInstallStart.cmd=\(approvalCmd)).")
            }
            log("Band đã PHÊ DUYỆT cài đặt RPK (cmd=0)!")
        } else if let status = prepResp.status, status != 0 {
            throw MiWearProtocolError.installFailed("Band từ chối PrepareInstall (status=\(status)).")
        }

        // 2. 22/0 DataUploadRequest (type=64)
        installStatusText = "Đang thương lượng truyền tệp (DataUpload)..."
        try sendEncryptedProtobuf(MiWearProtobuf.buildDataUploadRequest(md5sum: md5, size: size, uploadType: 64), label: "DataUploadReq")
        let uploadResp = try await packetWaiter.wait(timeoutSeconds: 6.0, description: "DataUploadAck (22/0)") { pkt in
            pkt.type == MiWearProtobuf.CommandType.dataUpload
        }
        log("RX DataUploadAck: \(MiWearInstallSupport.describe(uploadResp))")
        let ack = MiWearProtobuf.parseDataUploadAck(uploadResp)
        let resumePos = Int(ack?.resumePosition ?? 0)
        log("DataUpload sẵn sàng: resume=\(resumePos), suggestedChunk=\(ack?.chunkSize ?? 880)")

        // 3. Wrap ENTIRE remaining file into ONE Mass Block [0x00, 0x40] & send on Ch2 PLAIN (op=1)
        let massBlock = MiWearInstallSupport.buildMassDataBlock(fileData: data, md5sum: md5, resumeOffset: resumePos)
        let fragments = MiWearInstallSupport.fragmentMassBlock(massBlock, maxFragmentSize: 880)
        log("Bắt đầu truyền 1 khối Mass (\(fragments.count) mảnh, op=1 Plain, 70ms/mảnh)...")

        for (idx, frag) in fragments.enumerated() {
            let frame = txCodec.encodeDataFrame(channel: .mass, opcode: .plain, payload: frag)
            writeRawFrame(frame, label: "Mass(\(idx + 1)/\(fragments.count))", logVerbose: idx == 0 || idx + 1 == fragments.count)
            installProgress = Double(idx + 1) / Double(max(1, fragments.count))
            installStatusText = "Đang cài BandNotes lên thiết bị (\(Int(installProgress * 100))%)..."
            try await Task.sleep(nanoseconds: 70_000_000)
        }

        log("Truyền xong \(fragments.count) mảnh, chờ thiết bị giải nén & xác nhận (tối đa 15s)...")
        installStatusText = "Đang chờ thiết bị giải nén & xác nhận..."
        if lastRPKInstallResult == nil {
            if let resPkt = try? await packetWaiter.wait(timeoutSeconds: 15.0, description: "InstallResult (20/2)", matching: { pkt in
                pkt.type == MiWearProtobuf.CommandType.thirdPartyApp && pkt.subtype == 2
            }), let res = MiWearProtobuf.parseInstallResult(resPkt) {
                lastRPKInstallResult = res
            }
        }
        if let res = lastRPKInstallResult {
            log("Band báo InstallResult (20/2): pkg=\(res.packageName), status=\(res.status)")
            try? await Task.sleep(nanoseconds: 400_000_000)
        }

        // 4. Verify via GetAppList (source of truth)
        try sendEncryptedProtobuf(MiWearProtobuf.buildGetAppList(), label: "GetAppList(verify)")
        let listReply = try await packetWaiter.wait(timeoutSeconds: 5.0, description: "GetAppList sau cài (20/0)") { pkt in
            pkt.type == MiWearProtobuf.CommandType.thirdPartyApp && pkt.subtype == 0
        }
        let apps = MiWearProtobuf.parseAppList(listReply)
        self.installedApps = apps
        log("GetAppList sau cài: \(apps.map(\.packageName))")

        let installed = apps.first(where: { $0.packageName == meta.packageName })
            ?? (listReply.rawData.range(of: Data(meta.packageName.utf8)) != nil
                ? RpkAppInfo(packageName: meta.packageName, fingerprint: Data(), versionCode: meta.versionCode, canRemove: true, name: meta.name)
                : nil)

        guard let confirmedApp = installed else {
            let hint = lastRPKInstallResult.map { " (status=\($0.status))" } ?? ""
            throw MiWearProtocolError.installFailed("Đã truyền xong Mass nhưng GetAppList chưa thấy \(meta.packageName)\(hint).")
        }

        self.targetAppRef = confirmedApp.ref
        log("Cài đặt THÀNH CÔNG \(confirmedApp.name) v\(confirmedApp.versionCode)!")

        let launched = (try? await sendLaunchAndWaitForStatus(ref: confirmedApp.ref)) ?? false
        try? sendEncryptedProtobuf(MiWearProtobuf.buildPhoneAppStatus(ref: confirmedApp.ref, status: 1), label: "PhoneAppStatus(1)")
        interconnectOpen = true
        if !launched {
            log("Lưu ý: Thiết bị chưa tự báo 20/6 sau LaunchApp — hãy bấm 'Mở BandNotes trên đồng hồ' hoặc mở app trực tiếp trên cổ tay.")
        }
        return confirmedApp
    }

    // MARK: - Launch QuickApp (Band 9 requires valid pageName="pages/home" or omitted field 2)
    private func sendLaunchAndWaitForStatus(ref: RpkRef) async throws -> Bool {
        log("TX LaunchApp (20/4) page=pages/home...")
        try sendEncryptedProtobuf(MiWearProtobuf.buildLaunchApp(ref: ref, pageName: "pages/home"), label: "LaunchApp(pages/home)")
        if (try? await packetWaiter.wait(timeoutSeconds: 1.8, description: "AppStatusRequest (20/6)") { pkt in
            pkt.type == MiWearProtobuf.CommandType.thirdPartyApp && pkt.subtype == 6
        }) != nil {
            return true
        }

        log("Thử lại LaunchApp (20/4) không kèm pageName (trang mặc định)...")
        try sendEncryptedProtobuf(MiWearProtobuf.buildLaunchApp(ref: ref, pageName: nil), label: "LaunchApp(default)")
        if (try? await packetWaiter.wait(timeoutSeconds: 1.8, description: "AppStatusRequest (20/6)") { pkt in
            pkt.type == MiWearProtobuf.CommandType.thirdPartyApp && pkt.subtype == 6
        }) != nil {
            return true
        }
        return false
    }

    public func launchTargetApp(packageName: String = MiBandBLEManager.targetPackageName) async throws -> Bool {
        guard connectionState.isReady else { throw MiWearProtocolError.notConnected }
        if targetAppRef == nil || targetAppRef?.packageName != packageName {
            let apps = try await refreshInstalledApps()
            guard let found = apps.first(where: { $0.packageName == packageName }) else {
                throw MiWearProtocolError.interconnectFailed("Chưa cài QuickApp \(packageName) trên đồng hồ.")
            }
            targetAppRef = found.ref
        }
        guard let ref = targetAppRef else {
            throw MiWearProtocolError.interconnectFailed("Thiếu RpkRef cho \(packageName).")
        }
        let acked = try await sendLaunchAndWaitForStatus(ref: ref)
        try sendEncryptedProtobuf(MiWearProtobuf.buildPhoneAppStatus(ref: ref, status: 1), label: "PhoneAppStatus(1)")
        interconnectOpen = true
        return acked
    }

    // MARK: - Interconnect Channel (20/4, 20/6, 20/7, 20/8, 20/9)
    public func ensureInterconnectReady(packageName: String = MiBandBLEManager.targetPackageName) async throws -> RpkRef {
        guard connectionState.isReady else { throw MiWearProtocolError.notConnected }

        if targetAppRef == nil || targetAppRef?.fingerprint.isEmpty == true || targetAppRef?.packageName != packageName {
            let apps = try await refreshInstalledApps()
            guard let found = apps.first(where: { $0.packageName == packageName }) else {
                throw MiWearProtocolError.interconnectFailed("Chưa cài QuickApp \(packageName) trên đồng hồ.")
            }
            targetAppRef = found.ref
        }

        guard let ref = targetAppRef else {
            throw MiWearProtocolError.interconnectFailed("Thiếu RpkRef cho \(packageName).")
        }

        if !interconnectOpen {
            log("Mở QuickApp \(ref.packageName) (20/4) & bắt tay Interconnect (20/7)...")
            _ = try? await sendLaunchAndWaitForStatus(ref: ref)
            try sendEncryptedProtobuf(MiWearProtobuf.buildPhoneAppStatus(ref: ref, status: 1), label: "PhoneAppStatus(1)")
            interconnectOpen = true
            try await Task.sleep(nanoseconds: 500_000_000)
        } else {
            try sendEncryptedProtobuf(MiWearProtobuf.buildPhoneAppStatus(ref: ref, status: 1), label: "PhoneAppStatus(1)")
            try await Task.sleep(nanoseconds: 120_000_000)
        }

        return ref
    }

    public func sendInterconnectJSON(
        _ object: [String: Any],
        expectingCmd: String? = nil,
        timeoutSeconds: Double = 4.0
    ) async throws -> [String: Any]? {
        guard let ref = targetAppRef else {
            throw MiWearProtocolError.interconnectFailed("Kênh Interconnect chưa sẵn sàng.")
        }
        let payload = try JSONSerialization.data(withJSONObject: object, options: [])
        let pkt = MiWearProtobuf.buildSendInterconnectMessage(ref: ref, payload: payload)

        if let expected = expectingCmd {
            try sendEncryptedProtobuf(pkt, label: "IC:\(object["cmd"] ?? "")")
            return try await waitForInterconnectJSON(timeoutSeconds: timeoutSeconds) { json in
                (json["cmd"] as? String) == expected
            }
        } else {
            try sendEncryptedProtobuf(pkt, label: "IC:\(object["cmd"] ?? "")", logVerbose: false)
            return nil
        }
    }

    public func waitForInterconnectJSON(
        timeoutSeconds: Double,
        matching predicate: @escaping ([String: Any]) -> Bool
    ) async throws -> [String: Any] {
        let waitID = UUID()
        return try await withCheckedThrowingContinuation { cont in
            let timeoutTask = Task { [weak self] in
                try? await Task.sleep(nanoseconds: UInt64(timeoutSeconds * 1_000_000_000))
                self?.expireInterconnectWaiter(id: waitID)
            }
            interconnectWaiters.append(PendingInterconnectWaiter(
                id: waitID,
                predicate: predicate,
                continuation: cont,
                timeoutTask: timeoutTask
            ))
        }
    }

    private func expireInterconnectWaiter(id: UUID) {
        guard let idx = interconnectWaiters.firstIndex(where: { $0.id == id }) else { return }
        let expired = interconnectWaiters.remove(at: idx)
        expired.continuation.resume(throwing: MiWearProtocolError.timeout("Band QuickApp không phản hồi kịp trên kênh Interconnect."))
    }

    private func cancelAllInterconnectWaiters(error: Error) {
        let active = interconnectWaiters
        interconnectWaiters.removeAll()
        for w in active {
            w.timeoutTask?.cancel()
            w.continuation.resume(throwing: error)
        }
    }

    // MARK: - TX Helpers
    private func sendPlainProtobuf(_ protobuf: Data, label: String) {
        let frame = txCodec.encodeDataFrame(channel: .protobuf, opcode: .plain, payload: protobuf)
        writeRawFrame(frame, label: label)
    }

    private func sendEncryptedProtobuf(_ protobuf: Data, label: String = "EncPB", logVerbose: Bool = true) throws {
        try sendPostAuthProtobuf(protobuf, mode: activeCipherMode ?? .velaV5CTR, label: label, logVerbose: logVerbose)
    }

    private func sendPostAuthProtobuf(
        _ protobuf: Data,
        mode: MiWearPostAuthCipherMode,
        label: String,
        logVerbose: Bool = true
    ) throws {
        guard let keys = sessionKeys else {
            sendPlainProtobuf(protobuf, label: label)
            return
        }

        let frameSeq = txCodec.peekNextSequence
        let payload = MiWearCrypto.encryptPostAuth(
            protobuf,
            keys: keys,
            mode: mode,
            counter: ccmTxCounter,
            frameSequence: frameSeq
        )
        let opcode: MiWearOpcode = mode.isEncrypted ? .encrypted : .plain
        if mode.isEncrypted {
            ccmTxCounter &+= 1
        }

        let frame = txCodec.encodeDataFrame(channel: .protobuf, opcode: opcode, payload: payload)
        writeRawFrame(frame, label: label, logVerbose: logVerbose)
    }

    private func writeRawFrame(_ frame: Data, label: String, logVerbose: Bool = true) {
        guard let peripheral = activePeripheral, let ch = writeCharacteristic else { return }
        let writeType: CBCharacteristicWriteType = ch.properties.contains(.writeWithoutResponse) ? .withoutResponse : .withResponse
        let mtu = max(20, peripheral.maximumWriteValueLength(for: writeType))
        let slices = MiWearFrameCodec.fragmentForMTU(frame, mtu: mtu)
        if logVerbose {
            log("TX [\(ch.uuid.uuidString)] \(label) (\(frame.count)B, mtu=\(mtu)): \(MiWearCrypto.hexString(frame.prefix(20)))")
        }
        for slice in slices {
            peripheral.writeValue(slice, for: ch, type: writeType)
        }
    }

    // MARK: - RX Handling
    private func handleFrame(_ frame: MiWearFrame) {
        switch frame.type {
        case .ack:
            return
        case .sessionConfig:
            log("RX SessionConfig (\(frame.body.count)B): \(MiWearCrypto.hexString(frame.body.prefix(22)))")
            handshakeGate.markSessionConfigReceived()
            writeRawFrame(MiWearFrameCodec.encodeAck(sequence: frame.sequence), label: "ACK-SessionConfig(\(frame.sequence))")
        case .data:
            writeRawFrame(MiWearFrameCodec.encodeAck(sequence: frame.sequence), label: "ACK(\(frame.sequence))", logVerbose: false)
            guard frame.l2Channel == .protobuf else { return }
            let rawPayload = frame.l2Payload
            guard let parsed = decodeInboundProtobuf(
                opcode: frame.l2Opcode ?? .plain,
                payload: rawPayload,
                frameSequence: frame.sequence
            ) else {
                consecutiveDecryptFailures += 1
                let hmacStr = watchHMACVerified.map { $0 ? "OK" : "MISMATCH" } ?? "nil"
                log("Cảnh báo: không giải mã được gói RX op=\(frame.l2Opcode?.rawValue ?? 0) (seq=\(frame.sequence), \(rawPayload.count)B, watchHMAC=\(hmacStr))")
                if !isProbing && consecutiveDecryptFailures >= 2 && !sessionHijackDetected {
                    sessionHijackDetected = true
                    log("CẢNH BÁO: Mi Fitness chạy nền đang cướp phiên BLE (session key khác). Hãy vuốt tắt hẳn Mi Fitness rồi kết nối lại!")
                }
                return
            }
            consecutiveDecryptFailures = 0
            handleParsedPacket(parsed)
        }
    }

    private func isStrictValidWearPacket(_ pkt: MiWearParsedPacket) -> Bool {
        guard pkt.type >= 1 && pkt.type <= 40, pkt.subtype <= 64 else { return false }
        guard pkt.fields.contains(where: { $0.number == 1 && $0.varint != nil }),
              pkt.fields.contains(where: { $0.number == 2 && $0.varint != nil }) else {
            return false
        }
        guard pkt.fields.allSatisfy({ $0.number > 0 && $0.number <= 120 }) else {
            return false
        }
        if pkt.type == MiWearProtobuf.CommandType.system && pkt.subtype == 2 && pkt.rawData.count >= 12 {
            guard let body = pkt.firstBytes(field: 4) ?? pkt.firstBytes(field: 3), !body.isEmpty else {
                return false
            }
            if ProtoReader.parse(body) != nil {
                return true
            }
            let printableCount = body.filter { $0 >= 0x20 && $0 <= 0x7E }.count
            return printableCount >= 4
        }
        return true
    }

    private func decodeInboundProtobuf(
        opcode: MiWearOpcode,
        payload: Data,
        frameSequence: UInt8
    ) -> MiWearParsedPacket? {
        if opcode == .plain {
            return MiWearProtobuf.parsePacket(payload)
        }
        guard let keys = sessionKeys else { return nil }

        func dedupCounters(_ raw: [UInt32]) -> [UInt32] {
            var seen = Set<UInt32>()
            var result: [UInt32] = []
            for v in raw where seen.insert(v).inserted {
                result.append(v)
            }
            return result
        }

        func tryMode(_ mode: MiWearPostAuthCipherMode, strictCTR: Bool) -> (MiWearParsedPacket, UInt32)? {
            guard mode.isEncrypted else { return nil }
            switch mode {
            case .ccmSequenceLE:
                let seqCtr = UInt32(frameSequence)
                if let pt = MiWearCrypto.decryptPostAuth(payload, keys: keys, mode: mode, counter: seqCtr, frameSequence: frameSequence),
                   let pkt = MiWearProtobuf.parsePacket(pt) {
                    return (pkt, seqCtr)
                }
                return nil

            case .ccmCounter0, .ccmCounter1, .ccmCounter0BE, .ccmTag8LE:
                let counters = dedupCounters([ccmRxCounter, ccmRxCounter &+ 1, UInt32(frameSequence), 0, 1, 2, 3, 4, 5])
                for ctr in counters {
                    if let pt = MiWearCrypto.decryptPostAuth(payload, keys: keys, mode: mode, counter: ctr, frameSequence: frameSequence),
                       let pkt = MiWearProtobuf.parsePacket(pt) {
                        return (pkt, ctr)
                    }
                }
                return nil

            case .velaV5CTR, .miWearCTRZeroIV:
                if let pt = MiWearCrypto.decryptPostAuth(payload, keys: keys, mode: mode, counter: 0, frameSequence: frameSequence),
                   let pkt = MiWearProtobuf.parsePacket(pt),
                   (!strictCTR || isStrictValidWearPacket(pkt)) {
                    return (pkt, 0)
                }
                return nil

            case .miWearCTRNonceBE, .miWearCTRNonceLE:
                let counters = dedupCounters([ccmRxCounter, 0, 1, UInt32(frameSequence)])
                for ctr in counters {
                    if let pt = MiWearCrypto.decryptPostAuth(payload, keys: keys, mode: mode, counter: ctr, frameSequence: frameSequence),
                       let pkt = MiWearProtobuf.parsePacket(pt),
                       isStrictValidWearPacket(pkt) {
                        return (pkt, ctr)
                    }
                }
                return nil

            case .plain:
                return nil
            }
        }

        func commitMatch(mode: MiWearPostAuthCipherMode, matchedCtr: UInt32, packet: MiWearParsedPacket) -> MiWearParsedPacket {
            let effectiveMode: MiWearPostAuthCipherMode
            if rxCipherMode == nil && mode == .ccmCounter0 && ccmRxCounter == 0 && matchedCtr == 1 {
                effectiveMode = .ccmCounter1
            } else {
                effectiveMode = mode
            }

            if rxCipherMode != effectiveMode {
                rxCipherMode = effectiveMode
                log("RX tự khớp chế độ giải mã: [\(effectiveMode.rawValue)] (ctr=\(matchedCtr), seq=\(frameSequence))")
            }

            switch effectiveMode {
            case .ccmSequenceLE:
                ccmRxCounter &+= 1
            case .ccmCounter1:
                ccmRxCounter = matchedCtr
            case .ccmCounter0, .ccmCounter0BE, .ccmTag8LE, .miWearCTRNonceBE, .miWearCTRNonceLE:
                ccmRxCounter = matchedCtr &+ 1
            case .velaV5CTR, .miWearCTRZeroIV, .plain:
                ccmRxCounter &+= 1
            }

            if activeCipherMode == nil {
                activeCipherMode = effectiveMode
            }
            return packet
        }

        // 1. Try already-locked RX mode (or locked TX mode outside probe) first for fast Band 11 path
        if let locked = rxCipherMode, locked.isEncrypted {
            if let (pkt, ctr) = tryMode(locked, strictCTR: false) {
                return commitMatch(mode: locked, matchedCtr: ctr, packet: pkt)
            }
        } else if !isProbing, let active = activeCipherMode, active.isEncrypted {
            if let (pkt, ctr) = tryMode(active, strictCTR: false) {
                return commitMatch(mode: active, matchedCtr: ctr, packet: pkt)
            }
        }

        // 2. Try all authenticated CCM modes first (MAC tag guarantees zero false positives)
        let ccmModes: [MiWearPostAuthCipherMode] = [.ccmSequenceLE, .ccmCounter0, .ccmCounter0BE, .ccmTag8LE]
        for mode in ccmModes {
            if let (pkt, ctr) = tryMode(mode, strictCTR: false) {
                return commitMatch(mode: mode, matchedCtr: ctr, packet: pkt)
            }
        }

        // 2b. Check prepended 4-byte LE counter CCM (used by some MiWear firmware builds)
        if payload.count > 8 {
            let pBytes = [UInt8](payload)
            let prependedLE = UInt32(pBytes[0])
                | (UInt32(pBytes[1]) << 8)
                | (UInt32(pBytes[2]) << 16)
                | (UInt32(pBytes[3]) << 24)
            let body = Data(payload.dropFirst(4))
            if let pt = MiWearCrypto.aes128CCMDecrypt(
                ciphertextWithTag: body,
                key: keys.decKey,
                noncePrefix4: keys.decNonce,
                counter: prependedLE,
                tagLength: 4,
                bigEndianCounter: false
            ), let pkt = MiWearProtobuf.parsePacket(pt) {
                log("RX khớp MiWear-CCM(prepended-ctr=\(prependedLE))!")
                ccmRxCounter = prependedLE &+ 1
                return pkt
            }
        }

        // 3. Try all CTR modes with strict WearPacket validation
        var ctrCandidates: [MiWearPostAuthCipherMode] = []
        if let active = activeCipherMode, active.isEncrypted && !active.isCCM {
            ctrCandidates.append(active)
        }
        for m in [MiWearPostAuthCipherMode.velaV5CTR, .miWearCTRNonceBE, .miWearCTRNonceLE, .miWearCTRZeroIV] where !ctrCandidates.contains(m) {
            ctrCandidates.append(m)
        }
        for mode in ctrCandidates {
            if let (pkt, ctr) = tryMode(mode, strictCTR: true) {
                return commitMatch(mode: mode, matchedCtr: ctr, packet: pkt)
            }
        }

        return nil
    }

    private func handleParsedPacket(_ packet: MiWearParsedPacket) {
        log("RX PB \(MiWearInstallSupport.describe(packet))")

        // Capture 20/2 InstallResult immediately so fast watch notifications are never missed
        if packet.type == MiWearProtobuf.CommandType.thirdPartyApp && packet.subtype == 2,
           let res = MiWearProtobuf.parseInstallResult(packet) {
            lastRPKInstallResult = res
            log("Band báo InstallResult (20/2): pkg=\(res.packageName), status=\(res.status)")
        }

        // Global auto-responder for 20/6 AppStatusRequest so opening app on watch auto-connects channel
        if packet.type == MiWearProtobuf.CommandType.thirdPartyApp && packet.subtype == 6,
           let ref = MiWearProtobuf.parseAppStatusRequest(packet) {
            if ref.packageName == Self.targetPackageName {
                targetAppRef = ref
                interconnectOpen = true
                try? sendEncryptedProtobuf(MiWearProtobuf.buildPhoneAppStatus(ref: ref, status: 1), label: "Auto-PhoneAppStatus(1)")
                log("Band mở \(ref.packageName) → tự động trả 20/7 (connected).")
            }
        }

        // Handle incoming Interconnect JSON (20/9)
        if packet.type == MiWearProtobuf.CommandType.thirdPartyApp && packet.subtype == 9,
           let (ref, payload) = MiWearProtobuf.parseInterconnectMessage(packet) {
            if ref.packageName == Self.targetPackageName {
                targetAppRef = ref
                interconnectOpen = true
            }
            let textPreview = String(data: payload, encoding: .utf8) ?? MiWearCrypto.hexString(payload.prefix(32))
            log("RX Interconnect (20/9) [\(ref.packageName)]: \(textPreview)")
            if let json = try? JSONSerialization.jsonObject(with: payload) as? [String: Any],
               let idx = interconnectWaiters.firstIndex(where: { $0.predicate(json) }) {
                let waiter = interconnectWaiters.remove(at: idx)
                waiter.timeoutTask?.cancel()
                waiter.continuation.resume(returning: json)
                return
            }
        }

        _ = packetWaiter.deliver(packet)
    }
}

// MARK: - CBCentralManagerDelegate & CBPeripheralDelegate
extension MiBandBLEManager: CBCentralManagerDelegate, CBPeripheralDelegate {
    nonisolated public func centralManagerDidUpdateState(_ central: CBCentralManager) {
        Task { @MainActor in
            self.bluetoothState = central.state
        }
    }

    nonisolated public func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let advName = (advertisementData[CBAdvertisementDataLocalNameKey] as? String)
            ?? peripheral.name
            ?? "Xiaomi Band"
        let rssiVal = RSSI.intValue
        Task { @MainActor in
            self.peripheralsById[peripheral.identifier] = peripheral
            let item = DiscoveredBandDevice(
                id: peripheral.identifier,
                name: advName,
                rssi: rssiVal,
                isSystemConnected: false
            )
            if let idx = self.discoveredDevices.firstIndex(where: { $0.id == item.id }) {
                self.discoveredDevices[idx] = item
            } else {
                self.discoveredDevices.append(item)
            }
        }
    }

    nonisolated public func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        Task { @MainActor in
            self.log("Đã kết nối GATT tới \(peripheral.name ?? "Mi Band").")
            self.pendingConnectContinuation?.resume()
            self.pendingConnectContinuation = nil
        }
    }

    nonisolated public func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        Task { @MainActor in
            let err = error ?? MiWearProtocolError.notConnected
            self.pendingConnectContinuation?.resume(throwing: err)
            self.pendingConnectContinuation = nil
        }
    }

    nonisolated public func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        Task { @MainActor in
            if self.activePeripheral?.identifier == peripheral.identifier {
                self.resetSessionState()
                self.connectionState = .disconnected
                self.log("Mi Band đã ngắt kết nối BLE.")
            }
        }
    }

    nonisolated public func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        Task { @MainActor in
            if let error {
                self.pendingDiscoveryContinuation?.resume(throwing: error)
                self.pendingDiscoveryContinuation = nil
                return
            }
            guard let fe95 = peripheral.services?.first(where: { $0.uuid == Self.serviceFE95 }) else {
                self.pendingDiscoveryContinuation?.resume(throwing: MiWearProtocolError.handshakeFailed("Không thấy dịch vụ FE95."))
                self.pendingDiscoveryContinuation = nil
                return
            }
            peripheral.discoverCharacteristics(nil, for: fe95)
        }
    }

    nonisolated public func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        Task { @MainActor in
            if let error {
                self.pendingDiscoveryContinuation?.resume(throwing: error)
                self.pendingDiscoveryContinuation = nil
                return
            }
            let chars = service.characteristics ?? []

            func describeProps(_ p: CBCharacteristicProperties) -> String {
                var parts: [String] = []
                if p.contains(.read) { parts.append("R") }
                if p.contains(.write) { parts.append("W") }
                if p.contains(.writeWithoutResponse) { parts.append("WNR") }
                if p.contains(.notify) { parts.append("N") }
                if p.contains(.indicate) { parts.append("I") }
                return parts.joined(separator: "/")
            }

            let summary = chars.map { "\($0.uuid.uuidString)[\(describeProps($0.properties))]" }.joined(separator: ", ")
            self.log("Đặc tính FE95: \(summary)")

            var notifyChar: CBCharacteristic?
            var writeChar: CBCharacteristic?

            // Match Xiaomi Vendor UUIDs by prefix ("005E" / "0000005E..." and "005F" / "0000005F...")
            // and bind strictly by actual Notify vs Write properties (battle-tested on Band 11!).
            let v2Chars = chars.filter {
                let u = $0.uuid.uuidString.uppercased()
                return u == Self.notifyCharShortV2 || u.hasPrefix("0000\(Self.notifyCharShortV2)")
                    || u == Self.writeCharShortV2 || u.hasPrefix("0000\(Self.writeCharShortV2)")
            }

            for c in v2Chars {
                if notifyChar == nil && (c.properties.contains(.notify) || c.properties.contains(.indicate)) {
                    notifyChar = c
                }
                if writeChar == nil && (c.properties.contains(.write) || c.properties.contains(.writeWithoutResponse)) {
                    writeChar = c
                }
            }

            if v2Chars.count >= 2 && notifyChar?.uuid == writeChar?.uuid {
                if let otherWrite = v2Chars.first(where: {
                    $0.uuid != notifyChar?.uuid && ($0.properties.contains(.write) || $0.properties.contains(.writeWithoutResponse))
                }) {
                    writeChar = otherWrite
                }
            }

            // Fallback to BLE V1 (0051 / 0052)
            if notifyChar == nil || writeChar == nil {
                for c in chars {
                    let u = c.uuid.uuidString.uppercased()
                    let isV1 = u == Self.notifyCharShortV1 || u.hasPrefix("0000\(Self.notifyCharShortV1)")
                        || u == Self.writeCharShortV1 || u.hasPrefix("0000\(Self.writeCharShortV1)")
                    guard isV1 else { continue }
                    if notifyChar == nil && (c.properties.contains(.notify) || c.properties.contains(.indicate)) {
                        notifyChar = c
                    }
                    if writeChar == nil && (c.properties.contains(.write) || c.properties.contains(.writeWithoutResponse)) {
                        writeChar = c
                    }
                }
            }

            self.writeCharacteristic = writeChar
            var notifies: [CBCharacteristic] = []
            if let n = notifyChar { notifies.append(n) }
            if let w = writeChar, w.uuid != notifyChar?.uuid,
               (w.properties.contains(.notify) || w.properties.contains(.indicate)) {
                notifies.append(w)
            }
            self.notifyCharacteristics = notifies

            if let n = notifyChar, let w = writeChar {
                self.log("Ghép GATT: Notify=\(n.uuid.uuidString)[\(describeProps(n.properties))] | Write=\(w.uuid.uuidString)[\(describeProps(w.properties))]")
            }

            self.pendingDiscoveryContinuation?.resume()
            self.pendingDiscoveryContinuation = nil
        }
    }

    nonisolated public func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        Task { @MainActor in
            if let error {
                self.log("Lỗi bật Notify \(characteristic.uuid.uuidString): \(error.localizedDescription)")
                return
            }
            if characteristic.isNotifying {
                self.handshakeGate.markNotificationReady(id: characteristic.uuid.uuidString)
                self.log("Notify sẵn sàng: \(characteristic.uuid.uuidString)")
            }
        }
    }

    nonisolated public func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard let data = characteristic.value, !data.isEmpty else { return }
        let uuidStr = characteristic.uuid.uuidString
        Task { @MainActor in
            self.log("RX [\(uuidStr)] (\(data.count)B): \(MiWearCrypto.hexString(data.prefix(24)))")
            let codec = self.rxCodecs[uuidStr] ?? {
                let c = MiWearFrameCodec()
                self.rxCodecs[uuidStr] = c
                return c
            }()
            let frames = codec.appendReceivedBytes(data)
            for frame in frames {
                self.handleFrame(frame)
            }
        }
    }
}
