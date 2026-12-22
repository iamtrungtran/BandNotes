import Foundation

// MARK: - Zero-Dependency Protobuf Writer & Reader

public struct ProtoWriter {
    public private(set) var data = Data()

    public init() {}

    public mutating func writeVarint(_ value: UInt64) {
        var v = value
        while v >= 0x80 {
            data.append(UInt8((v & 0x7F) | 0x80))
            v >>= 7
        }
        data.append(UInt8(v))
    }

    public mutating func writeTag(field: Int, wireType: Int) {
        writeVarint(UInt64((field << 3) | wireType))
    }

    public mutating func writeUInt32(field: Int, value: UInt32) {
        writeTag(field: field, wireType: 0)
        writeVarint(UInt64(value))
    }

    public mutating func writeUInt64(field: Int, value: UInt64) {
        writeTag(field: field, wireType: 0)
        writeVarint(value)
    }

    public mutating func writeFloat(field: Int, value: Float) {
        writeTag(field: field, wireType: 5)
        var le = value.bitPattern.littleEndian
        withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
    }

    public mutating func writeBytes(field: Int, value: Data) {
        writeTag(field: field, wireType: 2)
        writeVarint(UInt64(value.count))
        data.append(value)
    }

    public mutating func writeString(field: Int, value: String) {
        writeBytes(field: field, value: Data(value.utf8))
    }

    public mutating func writeMessage(field: Int, _ builder: (inout ProtoWriter) -> Void) {
        var nested = ProtoWriter()
        builder(&nested)
        writeBytes(field: field, value: nested.data)
    }
}

public struct ProtoField: Equatable, Sendable {
    public let number: Int
    public let wireType: Int
    public let varint: UInt64?
    public let bytes: Data?
    public let fixed32: UInt32?
    public let fixed64: UInt64?
}

public enum ProtoReader {
    public static func parse(_ data: Data) -> [ProtoField]? {
        let bytes = [UInt8](data)
        var offset = 0
        var fields: [ProtoField] = []

        while offset < bytes.count {
            guard let tag = readVarint(bytes, &offset) else { return nil }
            let fieldNumber = Int(tag >> 3)
            let wireType = Int(tag & 0x07)
            guard fieldNumber > 0 else { return nil }

            switch wireType {
            case 0:
                guard let val = readVarint(bytes, &offset) else { return nil }
                fields.append(ProtoField(number: fieldNumber, wireType: 0, varint: val, bytes: nil, fixed32: nil, fixed64: nil))
            case 1:
                guard offset + 8 <= bytes.count else { return nil }
                var val: UInt64 = 0
                for i in 0..<8 { val |= UInt64(bytes[offset + i]) << (i * 8) }
                offset += 8
                fields.append(ProtoField(number: fieldNumber, wireType: 1, varint: nil, bytes: nil, fixed32: nil, fixed64: val))
            case 2:
                guard let lenU64 = readVarint(bytes, &offset) else { return nil }
                let len = Int(lenU64)
                guard len >= 0, offset + len <= bytes.count else { return nil }
                let slice = Data(bytes[offset..<(offset + len)])
                offset += len
                fields.append(ProtoField(number: fieldNumber, wireType: 2, varint: nil, bytes: slice, fixed32: nil, fixed64: nil))
            case 5:
                guard offset + 4 <= bytes.count else { return nil }
                let val = UInt32(bytes[offset])
                    | (UInt32(bytes[offset + 1]) << 8)
                    | (UInt32(bytes[offset + 2]) << 16)
                    | (UInt32(bytes[offset + 3]) << 24)
                offset += 4
                fields.append(ProtoField(number: fieldNumber, wireType: 5, varint: nil, bytes: nil, fixed32: val, fixed64: nil))
            default:
                return nil
            }
        }
        return fields
    }

    private static func readVarint(_ bytes: [UInt8], _ offset: inout Int) -> UInt64? {
        var result: UInt64 = 0
        var shift: UInt64 = 0
        while offset < bytes.count {
            let b = bytes[offset]
            offset += 1
            result |= UInt64(b & 0x7F) << shift
            if (b & 0x80) == 0 {
                return result
            }
            shift += 7
            if shift >= 64 { return nil }
        }
        return nil
    }
}

// MARK: - WearPacket Models

public struct RpkRef: Equatable, Hashable, Sendable {
    public let packageName: String
    public let fingerprint: Data

    public init(packageName: String, fingerprint: Data) {
        self.packageName = packageName
        self.fingerprint = fingerprint
    }
}

public struct RpkAppInfo: Equatable, Sendable {
    public let packageName: String
    public let fingerprint: Data
    public let versionCode: UInt32
    public let canRemove: Bool
    public let name: String

    public var ref: RpkRef {
        RpkRef(packageName: packageName, fingerprint: fingerprint)
    }
}

public struct MiWearDeviceInfo: Equatable, Sendable {
    public let model: String
    public let firmware: String
    public let serial: String
}

public struct MiWearDataUploadAck: Equatable, Sendable {
    public let md5sum: Data
    public let status: UInt32
    public let resumePosition: UInt32
    public let chunkSize: UInt32
}

public struct MiWearParsedPacket: Sendable {
    public let type: UInt32
    public let subtype: UInt32
    public let status: UInt32?
    public let fields: [ProtoField]
    public let rawData: Data

    public func firstBytes(field: Int) -> Data? {
        fields.first(where: { $0.number == field })?.bytes
    }

    public func firstVarint(field: Int) -> UInt64? {
        fields.first(where: { $0.number == field })?.varint
    }
}

public enum MiWearAuthVariant: String, CaseIterable, Sendable {
    case commandAuthField30 = "MiWear(f3.30/id26)"
    case velaV5Field7WithId = "VelaV5(f7+id26)"
}

// MARK: - WearPacket Builders & Parsers

public enum MiWearProtobuf {
    public enum CommandType {
        public static let account: UInt32 = 1
        public static let system: UInt32 = 2
        public static let thirdPartyApp: UInt32 = 20
        public static let dataUpload: UInt32 = 22
    }

    // MARK: Auth (type = 1)
    public static func buildAuthStep1(
        phoneNonce: Data,
        variant: MiWearAuthVariant = .commandAuthField30
    ) -> Data {
        var w = ProtoWriter()
        w.writeUInt32(field: 1, value: CommandType.account)
        w.writeUInt32(field: 2, value: 26)
        switch variant {
        case .commandAuthField30:
            w.writeMessage(field: 3) { auth in
                auth.writeMessage(field: 30) { req in
                    req.writeBytes(field: 1, value: phoneNonce)
                }
            }
        case .velaV5Field7WithId:
            w.writeMessage(field: 7) { account in
                account.writeMessage(field: 1) { verify in
                    verify.writeBytes(field: 1, value: phoneNonce)
                }
            }
        }
        return w.data
    }

    public static func buildAuthDeviceInfo(
        phoneModel: String = "iPhone",
        apiLevel: Float = 18.0,
        region: String = "CN"
    ) -> Data {
        // CRITICAL: device_type MUST be 1 (iOS) and api_level MUST be IEEE 754 float (wireType=5).
        var w = ProtoWriter()
        w.writeUInt32(field: 1, value: 1)
        w.writeFloat(field: 2, value: apiLevel)
        w.writeString(field: 3, value: phoneModel)
        w.writeUInt32(field: 4, value: 224)
        w.writeString(field: 5, value: region)
        return w.data
    }

    public static func buildAuthStep3(
        encryptedNonces: Data,
        encryptedDeviceInfo: Data,
        variant: MiWearAuthVariant = .commandAuthField30
    ) -> Data {
        var w = ProtoWriter()
        w.writeUInt32(field: 1, value: CommandType.account)
        w.writeUInt32(field: 2, value: 27)
        switch variant {
        case .commandAuthField30:
            w.writeMessage(field: 3) { auth in
                auth.writeMessage(field: 32) { step3 in
                    step3.writeBytes(field: 1, value: encryptedNonces)
                    step3.writeBytes(field: 2, value: encryptedDeviceInfo)
                }
            }
        case .velaV5Field7WithId:
            w.writeMessage(field: 7) { account in
                account.writeMessage(field: 3) { confirm in
                    confirm.writeBytes(field: 1, value: encryptedNonces)
                    confirm.writeBytes(field: 2, value: encryptedDeviceInfo)
                }
            }
        }
        return w.data
    }

    // MARK: System (type = 2)
    public static func buildGetDeviceInfo() -> Data {
        var w = ProtoWriter()
        w.writeUInt32(field: 1, value: CommandType.system)
        w.writeUInt32(field: 2, value: 2)
        return w.data
    }

    // MARK: ThirdPartyApp / QuickApp (type = 20, Command.field 22)
    private static func writeRpkRef(_ writer: inout ProtoWriter, field: Int, ref: RpkRef) {
        writer.writeMessage(field: field) { r in
            r.writeString(field: 1, value: ref.packageName)
            if !ref.fingerprint.isEmpty {
                r.writeBytes(field: 2, value: ref.fingerprint)
            }
        }
    }

    public static func buildGetAppList() -> Data {
        var w = ProtoWriter()
        w.writeUInt32(field: 1, value: CommandType.thirdPartyApp)
        w.writeUInt32(field: 2, value: 0)
        return w.data
    }

    public static func buildPrepareInstall(packageName: String, versionCode: UInt32, size: UInt32) -> Data {
        var w = ProtoWriter()
        w.writeUInt32(field: 1, value: CommandType.thirdPartyApp)
        w.writeUInt32(field: 2, value: 1)
        w.writeMessage(field: 22) { rpk in
            rpk.writeMessage(field: 2) { info in
                info.writeString(field: 1, value: packageName)
                info.writeUInt32(field: 2, value: versionCode)
                info.writeUInt32(field: 3, value: size)
            }
        }
        return w.data
    }

    public static func buildUninstallApp(ref: RpkRef) -> Data {
        var w = ProtoWriter()
        w.writeUInt32(field: 1, value: CommandType.thirdPartyApp)
        w.writeUInt32(field: 2, value: 3)
        w.writeMessage(field: 22) { rpk in
            writeRpkRef(&rpk, field: 5, ref: ref)
        }
        return w.data
    }

    public static func buildLaunchApp(ref: RpkRef, pageName: String? = "pages/home") -> Data {
        var w = ProtoWriter()
        w.writeUInt32(field: 1, value: CommandType.thirdPartyApp)
        w.writeUInt32(field: 2, value: 4)
        w.writeMessage(field: 22) { rpk in
            rpk.writeMessage(field: 6) { launch in
                writeRpkRef(&launch, field: 1, ref: ref)
                if let page = pageName, !page.isEmpty {
                    launch.writeString(field: 2, value: page)
                }
            }
        }
        return w.data
    }

    public static func buildPhoneAppStatus(ref: RpkRef, status: UInt32) -> Data {
        // status: 1 = connected, 2 = disconnected, 3 = not installed
        var w = ProtoWriter()
        w.writeUInt32(field: 1, value: CommandType.thirdPartyApp)
        w.writeUInt32(field: 2, value: 7)
        w.writeMessage(field: 22) { rpk in
            rpk.writeMessage(field: 8) { st in
                writeRpkRef(&st, field: 1, ref: ref)
                st.writeUInt32(field: 2, value: status)
            }
        }
        return w.data
    }

    public static func buildSendInterconnectMessage(ref: RpkRef, payload: Data) -> Data {
        var w = ProtoWriter()
        w.writeUInt32(field: 1, value: CommandType.thirdPartyApp)
        w.writeUInt32(field: 2, value: 8)
        w.writeMessage(field: 22) { rpk in
            rpk.writeMessage(field: 9) { msg in
                writeRpkRef(&msg, field: 1, ref: ref)
                msg.writeBytes(field: 2, value: payload)
            }
        }
        return w.data
    }

    // MARK: DataUpload (type = 22, Command.field 24)
    public static func buildDataUploadRequest(md5sum: Data, size: UInt32, uploadType: UInt32 = 64) -> Data {
        var w = ProtoWriter()
        w.writeUInt32(field: 1, value: CommandType.dataUpload)
        w.writeUInt32(field: 2, value: 0)
        w.writeMessage(field: 24) { du in
            du.writeMessage(field: 1) { req in
                req.writeUInt32(field: 1, value: uploadType)
                req.writeBytes(field: 2, value: md5sum)
                req.writeUInt32(field: 3, value: size)
            }
        }
        return w.data
    }

    // MARK: Parsers
    public static func parsePacket(_ data: Data) -> MiWearParsedPacket? {
        guard let fields = ProtoReader.parse(data),
              let typeU64 = fields.first(where: { $0.number == 1 })?.varint,
              typeU64 >= 1 && typeU64 <= 100 else {
            return nil
        }
        let subtypeU64 = fields.first(where: { $0.number == 2 })?.varint ?? 0
        let statusU64 = fields.first(where: { $0.number == 100 })?.varint
        return MiWearParsedPacket(
            type: UInt32(truncatingIfNeeded: typeU64),
            subtype: UInt32(truncatingIfNeeded: subtypeU64),
            status: statusU64.map { UInt32(truncatingIfNeeded: $0) },
            fields: fields,
            rawData: data
        )
    }

    public static func parseAuthStep2(_ packet: MiWearParsedPacket) -> (watchNonce: Data, watchHMAC: Data)? {
        // Primary: auth(3).watchNonce(31) { nonce(1), hmac(2) }
        if let authBytes = packet.firstBytes(field: 3),
           let authFields = ProtoReader.parse(authBytes),
           let wnBytes = authFields.first(where: { $0.number == 31 })?.bytes,
           let wnFields = ProtoReader.parse(wnBytes),
           let nonce = wnFields.first(where: { $0.number == 1 })?.bytes,
           let hmac = wnFields.first(where: { $0.number == 2 })?.bytes {
            return (nonce, hmac)
        }
        // Fallback VelaV5 alt: field 7 -> field 2 { 1, 2 }
        if let altBytes = packet.firstBytes(field: 7),
           let altFields = ProtoReader.parse(altBytes),
           let wnBytes = altFields.first(where: { $0.number == 2 })?.bytes,
           let wnFields = ProtoReader.parse(wnBytes),
           let nonce = wnFields.first(where: { $0.number == 1 })?.bytes,
           let hmac = wnFields.first(where: { $0.number == 2 })?.bytes {
            return (nonce, hmac)
        }
        // Fallback deep scan for any nested 16-byte nonce + 32-byte HMAC
        var candidateNonces: [Data] = []
        var candidateHMACs: [Data] = []
        func inspect(_ fields: [ProtoField], depth: Int) {
            guard depth < 5 else { return }
            for f in fields {
                guard let b = f.bytes else { continue }
                if b.count == 16 {
                    candidateNonces.append(b)
                } else if b.count == 32 {
                    candidateHMACs.append(b)
                } else if b.count > 16, let sub = ProtoReader.parse(b) {
                    inspect(sub, depth: depth + 1)
                }
            }
        }
        inspect(packet.fields, depth: 0)
        if let nonce = candidateNonces.first, let hmac = candidateHMACs.first {
            return (nonce, hmac)
        }
        return nil
    }

    public static func parseAuthStep3Status(_ packet: MiWearParsedPacket) -> UInt32? {
        if let authBytes = packet.firstBytes(field: 3),
           let authFields = ProtoReader.parse(authBytes),
           let resBytes = authFields.first(where: { $0.number == 33 })?.bytes,
           let resFields = ProtoReader.parse(resBytes),
           let status = resFields.first(where: { $0.number == 1 })?.varint {
            return UInt32(truncatingIfNeeded: status)
        }
        if let altBytes = packet.firstBytes(field: 7),
           let altFields = ProtoReader.parse(altBytes),
           let resBytes = altFields.first(where: { $0.number == 4 })?.bytes,
           let resFields = ProtoReader.parse(resBytes),
           let status = resFields.first(where: { $0.number == 1 })?.varint {
            return UInt32(truncatingIfNeeded: status)
        }
        return packet.status
    }

    public static func parseDeviceInfo(_ packet: MiWearParsedPacket) -> MiWearDeviceInfo {
        var strings: [String] = []
        func collectStrings(_ data: Data, depth: Int) {
            guard depth < 4, let fields = ProtoReader.parse(data) else { return }
            for f in fields {
                guard let b = f.bytes, !b.isEmpty else { continue }
                if let sub = ProtoReader.parse(b), !sub.isEmpty, sub.allSatisfy({ $0.number < 64 }) {
                    collectStrings(b, depth: depth + 1)
                }
                if let str = String(data: b, encoding: .utf8),
                   str.count >= 3,
                   str.unicodeScalars.allSatisfy({ $0.value >= 32 && $0.value < 127 }) {
                    strings.append(str)
                }
            }
        }
        if let sysBytes = packet.firstBytes(field: 4) ?? packet.firstBytes(field: 3) {
            collectStrings(sysBytes, depth: 0)
        }

        let model = strings.first(where: {
            $0.hasPrefix("miwear.") || $0.hasPrefix("M2") || $0.hasPrefix("N6")
        }) ?? strings.first ?? "Xiaomi Band"
        let fw = strings.first(where: { $0.split(separator: ".").count >= 3 && $0.first?.isNumber == true }) ?? "Unknown"
        let serial = strings.first(where: { $0 != model && $0 != fw && $0.count >= 8 }) ?? ""
        return MiWearDeviceInfo(model: model, firmware: fw, serial: serial)
    }

    public static func parseAppList(_ packet: MiWearParsedPacket) -> [RpkAppInfo] {
        guard let rpkBytes = packet.firstBytes(field: 22),
              let rpkFields = ProtoReader.parse(rpkBytes),
              let listBytes = rpkFields.first(where: { $0.number == 1 })?.bytes,
              let listFields = ProtoReader.parse(listBytes) else {
            return []
        }

        var apps: [RpkAppInfo] = []
        for itemField in listFields where itemField.number == 1 {
            guard let itemBytes = itemField.bytes,
                  let f = ProtoReader.parse(itemBytes),
                  let pkgData = f.first(where: { $0.number == 1 })?.bytes,
                  let pkg = String(data: pkgData, encoding: .utf8) else {
                continue
            }
            let fp = f.first(where: { $0.number == 2 })?.bytes ?? Data()
            let ver = UInt32(truncatingIfNeeded: f.first(where: { $0.number == 3 })?.varint ?? 0)
            let canRemove = (f.first(where: { $0.number == 4 })?.varint ?? 1) != 0
            let name = f.first(where: { $0.number == 5 })?.bytes.flatMap { String(data: $0, encoding: .utf8) } ?? pkg
            apps.append(RpkAppInfo(packageName: pkg, fingerprint: fp, versionCode: ver, canRemove: canRemove, name: name))
        }
        return apps
    }

    public static func parsePrepareInstallCmd(_ packet: MiWearParsedPacket) -> UInt32? {
        guard let rpkBytes = packet.firstBytes(field: 22),
              let rpkFields = ProtoReader.parse(rpkBytes),
              let startBytes = rpkFields.first(where: { $0.number == 3 })?.bytes,
              let startFields = ProtoReader.parse(startBytes) else {
            return nil
        }
        return UInt32(truncatingIfNeeded: startFields.first(where: { $0.number == 1 })?.varint ?? 0)
    }

    public static func parseInstallResult(_ packet: MiWearParsedPacket) -> (status: UInt32, packageName: String)? {
        guard let rpkBytes = packet.firstBytes(field: 22),
              let rpkFields = ProtoReader.parse(rpkBytes),
              let resBytes = rpkFields.first(where: { $0.number == 4 })?.bytes,
              let resFields = ProtoReader.parse(resBytes) else {
            return nil
        }
        let status = UInt32(truncatingIfNeeded: resFields.first(where: { $0.number == 1 })?.varint ?? 0)
        var pkg = resFields.first(where: { $0.number == 2 })?.bytes.flatMap { String(data: $0, encoding: .utf8) } ?? ""
        // On Band 11 success (status=0), packageName lives inside field 3 (RpkApp { packageName(1), fingerprint(2)... })
        if pkg.isEmpty,
           let appBytes = resFields.first(where: { $0.number == 3 })?.bytes,
           let appFields = ProtoReader.parse(appBytes),
           let pkgBytes = appFields.first(where: { $0.number == 1 })?.bytes {
            pkg = String(data: pkgBytes, encoding: .utf8) ?? ""
        }
        return (status, pkg)
    }

    public static func parseAppStatusRequest(_ packet: MiWearParsedPacket) -> RpkRef? {
        guard let rpkBytes = packet.firstBytes(field: 22),
              let rpkFields = ProtoReader.parse(rpkBytes),
              let appBytes = rpkFields.first(where: { $0.number == 5 })?.bytes else {
            return nil
        }
        return parseRpkRef(appBytes)
    }

    public static func parseInterconnectMessage(_ packet: MiWearParsedPacket) -> (ref: RpkRef, payload: Data)? {
        guard let rpkBytes = packet.firstBytes(field: 22),
              let rpkFields = ProtoReader.parse(rpkBytes),
              let msgBytes = rpkFields.first(where: { $0.number == 9 })?.bytes,
              let msgFields = ProtoReader.parse(msgBytes),
              let appBytes = msgFields.first(where: { $0.number == 1 })?.bytes,
              let ref = parseRpkRef(appBytes) else {
            return nil
        }
        let payload = msgFields.first(where: { $0.number == 2 })?.bytes ?? Data()
        return (ref, payload)
    }

    public static func parseDataUploadAck(_ packet: MiWearParsedPacket) -> MiWearDataUploadAck? {
        guard let duBytes = packet.firstBytes(field: 24) ?? packet.firstBytes(field: 22),
              let duFields = ProtoReader.parse(duBytes),
              let ackBytes = duFields.first(where: { $0.number == 2 })?.bytes,
              let ackFields = ProtoReader.parse(ackBytes) else {
            return nil
        }
        return MiWearDataUploadAck(
            md5sum: ackFields.first(where: { $0.number == 1 })?.bytes ?? Data(),
            status: UInt32(truncatingIfNeeded: ackFields.first(where: { $0.number == 2 })?.varint ?? 0),
            resumePosition: UInt32(truncatingIfNeeded: ackFields.first(where: { $0.number == 4 })?.varint ?? 0),
            chunkSize: UInt32(truncatingIfNeeded: ackFields.first(where: { $0.number == 5 })?.varint ?? 880)
        )
    }

    private static func parseRpkRef(_ data: Data) -> RpkRef? {
        guard let f = ProtoReader.parse(data),
              let pkgData = f.first(where: { $0.number == 1 })?.bytes,
              let pkg = String(data: pkgData, encoding: .utf8) else {
            return nil
        }
        let fp = f.first(where: { $0.number == 2 })?.bytes ?? Data()
        return RpkRef(packageName: pkg, fingerprint: fp)
    }
}
