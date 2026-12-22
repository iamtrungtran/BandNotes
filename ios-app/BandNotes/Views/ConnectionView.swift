import SwiftUI
import UIKit
import UniformTypeIdentifiers

public struct ConnectionView: View {
    @ObservedObject public var repo: NoteRepository
    @ObservedObject public var ble: MiBandBLEManager
    @ObservedObject public var syncEngine: BandSyncEngine
    public let onTriggerSync: () -> Void

    @State private var isScanningAuthKey = false
    @State private var connectTask: Task<Void, Never>?
    @State private var extractedCredentials: [ExtractedBandCredential] = []
    @State private var alertMessage: String?
    @State private var exportRpkURL: URL?
    @State private var showShareSheet = false

    public init(
        repo: NoteRepository,
        ble: MiBandBLEManager,
        syncEngine: BandSyncEngine,
        onTriggerSync: @escaping () -> Void
    ) {
        self.repo = repo
        self.ble = ble
        self.syncEngine = syncEngine
        self.onTriggerSync = onTriggerSync
    }

    private var bundledRpkURL: URL? {
        Bundle.main.url(forResource: "BandNotes", withExtension: "rpk")
    }

    public var body: some View {
        NavigationStack {
            Form {
                statusSection
                authKeySection
                deviceDiscoverySection
                rpkInstallSection
                syncSection
                logsSection
            }
            .navigationTitle("Thiết bị Xiaomi")
            .alert("Thông báo", isPresented: Binding(
                get: { alertMessage != nil },
                set: { if !$0 { alertMessage = nil } }
            )) {
                Button("OK", role: .cancel) {}
            } message: {
                Text(alertMessage ?? "")
            }
            .sheet(isPresented: $showShareSheet) {
                if let url = exportRpkURL {
                    ShareSheet(items: [url])
                }
            }
        }
    }

    private var statusSection: some View {
        Section("Trạng thái kết nối") {
            HStack {
                Circle()
                    .fill(ble.connectionState.isReady ? Color.green : Color.orange)
                    .frame(width: 10, height: 10)
                Text(ble.connectionState.label)
                    .font(.headline)
                Spacer()
                if ble.connectionState.isReady {
                    Button("Ngắt") { ble.disconnect() }
                        .buttonStyle(.bordered)
                }
            }

            if let info = ble.deviceInfo {
                LabeledContent("Model", value: info.model)
                LabeledContent("Firmware", value: info.firmware)
            }
            if ble.isProbing {
                HStack(spacing: 8) {
                    ProgressView()
                    Text("Đang dò kênh mã hóa & dịch vụ QuickApp...")
                        .font(.caption)
                        .foregroundColor(.blue)
                }
            }
            if ble.watchHMACVerified == false {
                Label(
                    "Watch HMAC không khớp AuthKey! Có thể bạn đang chọn nhầm AuthKey cũ hoặc của thiết bị khác — hãy trích xuất lại từ Mi Fitness.",
                    systemImage: "exclamationmark.shield.fill"
                )
                .font(.caption)
                .foregroundColor(.red)
            }
            if ble.sessionHijackDetected {
                Label(
                    "Mi Fitness đang chạy nền chiếm phiên BLE! Hãy vuốt tắt hẳn Mi Fitness rồi bấm Kết nối lại.",
                    systemImage: "exclamationmark.triangle.fill"
                )
                .font(.caption)
                .foregroundColor(.red)
            }
            if let mode = ble.activeCipherMode {
                if let rxMode = ble.rxCipherMode, rxMode != mode {
                    LabeledContent("Mã hóa phiên", value: "TX: \(mode.rawValue) / RX: \(rxMode.rawValue)")
                } else {
                    LabeledContent("Mã hóa phiên", value: mode.rawValue)
                }
            }
            if let supports = ble.supportsThirdPartyApp {
                Label(
                    supports ? "Hỗ trợ QuickApp (.rpk) qua BLE" : "Firmware chưa phản hồi ThirdPartyApp (type=20)",
                    systemImage: supports ? "checkmark.seal.fill" : "exclamationmark.triangle.fill"
                )
                .font(.caption)
                .foregroundColor(supports ? .green : .orange)
            }
            if let ref = ble.targetAppRef {
                LabeledContent("BandNotes trên đồng hồ", value: "Đã cài (\(ref.packageName))")
            }
        }
    }

    private var authKeySection: some View {
        Section {
            HStack {
                TextField("AuthKey (32 ký tự hex)", text: $repo.bandProfile.authKeyHex)
                    .font(.system(.footnote, design: .monospaced))
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .onChange(of: repo.bandProfile.authKeyHex) { _ in repo.saveProfile() }

                Button {
                    if let clip = UIPasteboard.general.string {
                        let cleaned = clip.trimmingCharacters(in: .whitespacesAndNewlines)
                        repo.bandProfile.authKeyHex = cleaned
                        repo.saveProfile()
                    }
                } label: {
                    Image(systemName: "doc.on.clipboard")
                }
                .buttonStyle(.borderless)
            }

            Picker("Vùng Firmware", selection: $repo.bandProfile.region) {
                Text("Nội địa (CN)").tag("CN")
                Text("Quốc tế (GL)").tag("GL")
            }
            .onChange(of: repo.bandProfile.region) { _ in repo.saveProfile() }

            if isScanningAuthKey {
                HStack(spacing: 10) {
                    ProgressView()
                    Text("Đang quét tìm AuthKey...")
                        .font(.subheadline)
                        .foregroundColor(.secondary)
                }
            }

            Button {
                openMiFitnessFolderPicker()
            } label: {
                Label("Chọn thư mục Mi Fitness / MHWCahe", systemImage: "folder.badge.gearshape")
            }
            .disabled(isScanningAuthKey)

            Button {
                openMiFitnessFilePicker()
            } label: {
                Label("Nhập file MHWCahe.zip hoặc manifest.sqlite", systemImage: "doc.zipper")
            }
            .disabled(isScanningAuthKey)

            Button {
                scanOwnAppDocumentsFolder()
            } label: {
                Label("Tự quét thư mục BandNotes (không cần cấp quyền)", systemImage: "tray.and.arrow.down")
            }
            .disabled(isScanningAuthKey)

            if !extractedCredentials.isEmpty {
                ForEach(extractedCredentials) { cred in
                    Button {
                        repo.bandProfile.authKeyHex = cred.authKeyHex
                        repo.bandProfile.region = cred.region
                        repo.saveProfile()
                        alertMessage = "Đã chọn AuthKey cho \(cred.name) (\(cred.region))."
                    } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("\(cred.name) (\(cred.region))").font(.subheadline).bold()
                            Text(cred.authKeyHex).font(.caption2.monospaced()).foregroundColor(.secondary)
                        }
                    }
                }
            }
        } header: {
            Text("Xác thực miwear-auth")
        } footer: {
            Text("Mẹo cho iOS 18/26: Nếu chọn thư mục gốc Mi Fitness bị hạn chế, hãy bấm vào sâu bên trong chọn thư mục MHWCahe, chọn file MHWCahe.zip / manifest.sqlite, hoặc sao chép MHWCahe vào Trên iPhone → BandNotes rồi bấm 'Tự quét thư mục BandNotes'.")
        }
    }

    private var deviceDiscoverySection: some View {
        Section("Thiết bị BLE (Service FE95)") {
            Button {
                ble.startDiscovery()
            } label: {
                Label("Tìm Xiaomi Band / Watch gần đây", systemImage: "antenna.radiowaves.left.and.right")
            }

            if !repo.bandProfile.peripheralID.isEmpty && !ble.connectionState.isReady {
                Button {
                    if let uuid = UUID(uuidString: repo.bandProfile.peripheralID) {
                        connectTo(uuid: uuid, name: repo.bandProfile.deviceName)
                    }
                } label: {
                    Label("Kết nối nhanh: \(repo.bandProfile.deviceName.isEmpty ? "Band đã lưu" : repo.bandProfile.deviceName)", systemImage: "bolt.fill")
                }
            }

            ForEach(ble.discoveredDevices) { dev in
                Button {
                    connectTo(uuid: dev.id, name: dev.name)
                } label: {
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(dev.name).font(.headline)
                            Text(dev.isSystemConnected ? "Đang nối với iOS" : "RSSI \(dev.rssi) dBm")
                                .font(.caption)
                                .foregroundColor(.secondary)
                        }
                        Spacer()
                        Text("Kết nối").foregroundColor(.accentColor)
                    }
                }
            }
        }
    }

    private var rpkInstallSection: some View {
        Section {
            if let bundled = bundledRpkURL {
                Button {
                    if let data = try? Data(contentsOf: bundled) {
                        installRpk(data: data)
                    }
                } label: {
                    Label("Cài / Cập nhật BandNotes.rpk tích hợp sẵn", systemImage: "arrow.down.app.fill")
                }
                .disabled(!ble.connectionState.isReady || ble.isProbing || ble.isInstallingRpk || ble.supportsThirdPartyApp == false)

                Button {
                    exportBundledRpk(from: bundled)
                } label: {
                    Label("Xuất file BandNotes.rpk (Chia sẻ / AstroBox)", systemImage: "square.and.arrow.up")
                }
            }

            Button {
                launchBandNotesOnWatch()
            } label: {
                Label("Mở BandNotes trên đồng hồ (LaunchApp)", systemImage: "play.circle.fill")
            }
            .disabled(!ble.connectionState.isReady || ble.isProbing || ble.isInstallingRpk || ble.targetAppRef == nil)

            Button {
                openRpkFilePicker()
            } label: {
                Label("Chọn file .rpk từ ứng dụng Tệp...", systemImage: "doc.badge.plus")
            }
            .disabled(!ble.connectionState.isReady || ble.isProbing || ble.isInstallingRpk || ble.supportsThirdPartyApp == false)

            if ble.isInstallingRpk {
                VStack(alignment: .leading, spacing: 4) {
                    ProgressView(value: ble.installProgress)
                    Text(ble.installStatusText.isEmpty
                         ? "Đang truyền .rpk qua Mass Ch2: \(Int(ble.installProgress * 100))%"
                         : ble.installStatusText)
                        .font(.caption)
                        .foregroundColor(.secondary)
                }
            }
        } header: {
            Text("QuickApp trên thiết bị (.rpk)")
        } footer: {
            Text("File .rpk hỗ trợ màn hình Band 9 (192×490) và Band 10/11 (212×520). Trên Band 9 Quốc tế, nếu không thấy icon ở màn hình chính, hãy bấm 'Mở BandNotes trên đồng hồ' ở trên hoặc kiểm tra Mi Fitness → Hệ thống → Sắp xếp ứng dụng.")
        }
    }

    private var syncSection: some View {
        Section("Đồng bộ văn bản (1 chiều: iPhone → Band)") {
            Toggle("Tự động đồng bộ khi mở app & sửa bài", isOn: $repo.bandProfile.autoSyncEnabled)
                .onChange(of: repo.bandProfile.autoSyncEnabled) { _ in repo.saveProfile() }

            Button {
                onTriggerSync()
            } label: {
                Label("Đồng bộ Delta Sync ngay (\(repo.syncEnabledNotes.count) bài)", systemImage: "arrow.triangle.2.circlepath")
            }
            .disabled(!ble.connectionState.isReady || ble.isProbing || syncEngine.isSyncing)

            if syncEngine.isSyncing {
                ProgressView(value: syncEngine.progress)
            }
            Text(syncEngine.statusText)
                .font(.caption)
                .foregroundColor(.secondary)
        }
    }

    private var logsSection: some View {
        Section("Nhật ký kỹ thuật BLE") {
            if ble.logs.isEmpty {
                Text("Chưa có nhật ký.")
                    .font(.caption)
                    .foregroundColor(.secondary)
            } else {
                ForEach(Array(ble.logs.prefix(40).enumerated()), id: \.offset) { _, line in
                    Text(line)
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundColor(.secondary)
                }
            }
        }
    }

    // MARK: - Native Document Pickers (matching Band11PhotoVault synchronous security-scope pattern)
    private func openMiFitnessFolderPicker() {
        NativeDocumentPicker.shared.presentFolderPicker { folderURL in
            // Acquire security scope SYNCHRONOUSLY inside didPickDocumentsAt before spawning background Task!
            let didAccess = folderURL.startAccessingSecurityScopedResource()
            isScanningAuthKey = true
            ble.log("Bắt đầu quét thư mục: \(folderURL.lastPathComponent) (scope=\(didAccess))")
            Task.detached(priority: .userInitiated) {
                defer {
                    if didAccess {
                        folderURL.stopAccessingSecurityScopedResource()
                    }
                }
                let report = MiFitnessFolderParser.scanFolderAlreadyAccessedWithReport(at: folderURL)
                await MainActor.run {
                    isScanningAuthKey = false
                    handleScanReport(report, source: folderURL.lastPathComponent)
                }
            }
        }
    }

    private func openMiFitnessFilePicker() {
        NativeDocumentPicker.shared.presentFilePicker(
            contentTypes: NativeDocumentPicker.miFitnessFileTypes,
            allowsMultipleSelection: false,
            asCopy: true
        ) { urls in
            // NativeDocumentPicker already copied the file synchronously to a stable temp path!
            guard let stableURL = urls.first else { return }
            let fileName = stableURL.lastPathComponent
            isScanningAuthKey = true
            ble.log("Đang phân tích tệp: \(fileName)")
            Task.detached(priority: .userInitiated) {
                let report = MiFitnessFolderParser.scanSingleFileWithReport(at: stableURL)
                await MainActor.run {
                    isScanningAuthKey = false
                    handleScanReport(report, source: fileName)
                }
            }
        }
    }

    private func scanOwnAppDocumentsFolder() {
        isScanningAuthKey = true
        ble.log("Đang tự quét thư mục Trên iPhone → BandNotes...")
        Task.detached(priority: .userInitiated) {
            let report = MiFitnessFolderParser.scanAppDocumentsFolderWithReport()
            await MainActor.run {
                isScanningAuthKey = false
                handleScanReport(report, source: "Trên iPhone → BandNotes")
            }
        }
    }

    private func openRpkFilePicker() {
        NativeDocumentPicker.shared.presentFilePicker(
            contentTypes: NativeDocumentPicker.rpkFileTypes,
            allowsMultipleSelection: false,
            asCopy: true
        ) { urls in
            guard let file = urls.first, let data = try? Data(contentsOf: file) else {
                alertMessage = "Không đọc được nội dung file .rpk."
                return
            }
            installRpk(data: data)
        }
    }

    private func handleScanReport(_ report: MiFitnessScanReport, source: String) {
        let diag = "Đã quét \(report.filesScanned) file, \(report.sqliteOpened) SQLite, \(report.rowsInspected) dòng, \(report.blobsDecoded) blob."
        ble.log(diag)
        for note in report.notes.prefix(5) {
            ble.log("Parser: \(note)")
        }

        let found = report.credentials
        extractedCredentials = found
        if let first = found.first {
            repo.bandProfile.authKeyHex = first.authKeyHex
            repo.bandProfile.region = first.region
            repo.saveProfile()
            ble.log("Trích xuất thành công \(found.count) AuthKey từ \(source) (vùng \(first.region)).")
            alertMessage = "Tìm thấy \(found.count) thiết bị từ \(source). Đã tự điền AuthKey của \(first.name)."
        } else {
            ble.log("Không tìm thấy AuthKey trong \(source).")
            alertMessage = "Không tìm thấy AuthKey trong \(source).\n(\(diag))\nHãy thử chép thêm thư mục com.xiaomi.miwear.deviceconfig hoặc DataBase vào BandNotes rồi bấm Tự quét."
        }
    }

    private func connectTo(uuid: UUID, name: String) {
        connectTask?.cancel()
        repo.bandProfile.peripheralID = uuid.uuidString
        repo.bandProfile.deviceName = name
        repo.saveProfile()

        connectTask = Task {
            do {
                try await ble.connect(
                    deviceID: uuid,
                    authKeyHex: repo.bandProfile.authKeyHex,
                    region: repo.bandProfile.region
                )
                if repo.bandProfile.autoSyncEnabled && ble.targetAppRef != nil {
                    onTriggerSync()
                }
            } catch is CancellationError {
                // Superseded by a newer connect attempt
            } catch {
                alertMessage = error.localizedDescription
            }
        }
    }

    private func launchBandNotesOnWatch() {
        Task {
            do {
                let opened = try await ble.launchTargetApp()
                alertMessage = opened
                    ? "Đã mở BandNotes trên màn hình đồng hồ (nhận phản hồi 20/6)!"
                    : "Đã gửi lệnh mở BandNotes (20/4). Nếu đồng hồ chưa tự bật màn hình, hãy kiểm tra mục Sắp xếp ứng dụng trong Mi Fitness."
            } catch {
                alertMessage = error.localizedDescription
            }
        }
    }

    private func installRpk(data: Data) {
        Task {
            do {
                let app = try await ble.installRpk(data: data)
                alertMessage = "Đã cài thành công \(app.name) v\(app.versionCode) lên Mi Band!"
            } catch {
                alertMessage = error.localizedDescription
            }
        }
    }

    private func exportBundledRpk(from bundledURL: URL) {
        let outURL = FileManager.default.temporaryDirectory.appendingPathComponent("BandNotes.rpk")
        do {
            let data = try Data(contentsOf: bundledURL)
            try data.write(to: outURL, options: .atomic)
            exportRpkURL = outURL
            showShareSheet = true
        } catch {
            alertMessage = "Không xuất được file BandNotes.rpk: \(error.localizedDescription)"
        }
    }
}
