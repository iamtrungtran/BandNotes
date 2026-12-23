package com.bandnotes.app.protocol

import java.io.ByteArrayOutputStream

class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun toByteArray(): ByteArray = out.toByteArray()

    fun writeVarint(value: Long) {
        var v = value
        while (v < 0 || v >= 0x80L) {
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    fun writeTag(field: Int, wireType: Int) {
        writeVarint(((field shl 3) or wireType).toLong())
    }

    fun writeUInt32(field: Int, value: Long) {
        writeTag(field, 0)
        writeVarint(value and 0xFFFFFFFFL)
    }

    fun writeFloat(field: Int, value: Float) {
        writeTag(field, 5)
        val bits = java.lang.Float.floatToRawIntBits(value)
        out.write(bits and 0xFF)
        out.write((bits ushr 8) and 0xFF)
        out.write((bits ushr 16) and 0xFF)
        out.write((bits ushr 24) and 0xFF)
    }

    fun writeBytes(field: Int, value: ByteArray) {
        writeTag(field, 2)
        writeVarint(value.size.toLong())
        out.write(value)
    }

    fun writeString(field: Int, value: String) {
        writeBytes(field, value.toByteArray(Charsets.UTF_8))
    }

    fun writeMessage(field: Int, builder: ProtoWriter.() -> Unit) {
        val nested = ProtoWriter()
        nested.builder()
        writeBytes(field, nested.toByteArray())
    }
}

data class ProtoField(
    val number: Int,
    val wireType: Int,
    val varint: Long? = null,
    val bytes: ByteArray? = null,
    val fixed32: Int? = null,
    val fixed64: Long? = null
)

object ProtoReader {
    fun parse(data: ByteArray): List<ProtoField>? {
        var offset = 0
        val fields = mutableListOf<ProtoField>()

        while (offset < data.size) {
            val tagRes = readVarint(data, offset) ?: return null
            val tag = tagRes.first
            offset = tagRes.second
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            if (fieldNumber <= 0) return null

            when (wireType) {
                0 -> {
                    val v = readVarint(data, offset) ?: return null
                    offset = v.second
                    fields.add(ProtoField(fieldNumber, 0, varint = v.first))
                }
                1 -> {
                    if (offset + 8 > data.size) return null
                    var v = 0L
                    for (i in 0 until 8) {
                        v = v or ((data[offset + i].toLong() and 0xFFL) shl (i * 8))
                    }
                    offset += 8
                    fields.add(ProtoField(fieldNumber, 1, fixed64 = v))
                }
                2 -> {
                    val lenRes = readVarint(data, offset) ?: return null
                    val len = lenRes.first.toInt()
                    offset = lenRes.second
                    if (len < 0 || offset + len > data.size) return null
                    val slice = data.copyOfRange(offset, offset + len)
                    offset += len
                    fields.add(ProtoField(fieldNumber, 2, bytes = slice))
                }
                5 -> {
                    if (offset + 4 > data.size) return null
                    val v = (data[offset].toInt() and 0xFF) or
                        ((data[offset + 1].toInt() and 0xFF) shl 8) or
                        ((data[offset + 2].toInt() and 0xFF) shl 16) or
                        ((data[offset + 3].toInt() and 0xFF) shl 24)
                    offset += 4
                    fields.add(ProtoField(fieldNumber, 5, fixed32 = v))
                }
                else -> return null
            }
        }
        return fields
    }

    private fun readVarint(data: ByteArray, startOffset: Int): Pair<Long, Int>? {
        var offset = startOffset
        var result = 0L
        var shift = 0
        while (offset < data.size) {
            val b = data[offset].toInt() and 0xFF
            offset += 1
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result to offset
            shift += 7
            if (shift >= 64) return null
        }
        return null
    }
}

data class RpkRef(
    val packageName: String,
    val fingerprint: ByteArray
)

data class RpkAppInfo(
    val packageName: String,
    val fingerprint: ByteArray,
    val versionCode: Int,
    val canRemove: Boolean,
    val name: String
) {
    val ref: RpkRef get() = RpkRef(packageName, fingerprint)
}

data class MiWearDeviceInfo(
    val model: String,
    val firmware: String,
    val serial: String
)

data class MiWearDataUploadAck(
    val md5sum: ByteArray,
    val status: Int,
    val resumePosition: Int,
    val chunkSize: Int
)

data class MiWearParsedPacket(
    val type: Int,
    val subtype: Int,
    val status: Int?,
    val fields: List<ProtoField>,
    val rawData: ByteArray
) {
    fun firstBytes(field: Int): ByteArray? = fields.firstOrNull { it.number == field }?.bytes
    fun firstVarint(field: Int): Long? = fields.firstOrNull { it.number == field }?.varint
}

enum class MiWearAuthVariant(val label: String) {
    COMMAND_AUTH_FIELD30("MiWear(f3.30/id26)"),
    VELA_V5_FIELD7_WITH_ID("VelaV5(f7+id26)")
}

object MiWearProtobuf {
    object CommandType {
        const val ACCOUNT = 1
        const val SYSTEM = 2
        const val THIRD_PARTY_APP = 20
        const val DATA_UPLOAD = 22
    }

    fun buildAuthStep1(
        phoneNonce: ByteArray,
        variant: MiWearAuthVariant = MiWearAuthVariant.COMMAND_AUTH_FIELD30
    ): ByteArray = ProtoWriter().apply {
        writeUInt32(1, CommandType.ACCOUNT.toLong())
        writeUInt32(2, 26)
        when (variant) {
            MiWearAuthVariant.COMMAND_AUTH_FIELD30 -> writeMessage(3) {
                writeMessage(30) { writeBytes(1, phoneNonce) }
            }
            MiWearAuthVariant.VELA_V5_FIELD7_WITH_ID -> writeMessage(7) {
                writeMessage(1) { writeBytes(1, phoneNonce) }
            }
        }
    }.toByteArray()

    // CRITICAL: device_type MUST be 1 (iOS) on BLE so Xiaomi Vela keeps BLE V2 005E/005F open!
    // Over Classic Bluetooth SPP (Watch S1 Pro / Watch S3 / Android Mi Fitness), pass deviceType = 0 (Android).
    fun buildAuthDeviceInfo(
        phoneModel: String = "iPhone",
        apiLevel: Float = 18.0f,
        region: String = "CN",
        deviceType: Int = 1
    ): ByteArray = ProtoWriter().apply {
        writeUInt32(1, deviceType.toLong())
        writeFloat(2, apiLevel)
        writeString(3, phoneModel)
        writeUInt32(4, 224)
        writeString(5, region)
    }.toByteArray()

    fun buildAuthStep3(
        encryptedNonces: ByteArray,
        encryptedDeviceInfo: ByteArray,
        variant: MiWearAuthVariant = MiWearAuthVariant.COMMAND_AUTH_FIELD30
    ): ByteArray = ProtoWriter().apply {
        writeUInt32(1, CommandType.ACCOUNT.toLong())
        writeUInt32(2, 27)
        when (variant) {
            MiWearAuthVariant.COMMAND_AUTH_FIELD30 -> writeMessage(3) {
                writeMessage(32) {
                    writeBytes(1, encryptedNonces)
                    writeBytes(2, encryptedDeviceInfo)
                }
            }
            MiWearAuthVariant.VELA_V5_FIELD7_WITH_ID -> writeMessage(7) {
                writeMessage(3) {
                    writeBytes(1, encryptedNonces)
                    writeBytes(2, encryptedDeviceInfo)
                }
            }
        }
    }.toByteArray()

    fun buildGetDeviceInfo(): ByteArray = ProtoWriter().apply {
        writeUInt32(1, CommandType.SYSTEM.toLong())
        writeUInt32(2, 2)
    }.toByteArray()

    private fun ProtoWriter.writeRpkRef(field: Int, ref: RpkRef) {
        writeMessage(field) {
            writeString(1, ref.packageName)
            if (ref.fingerprint.isNotEmpty()) {
                writeBytes(2, ref.fingerprint)
            }
        }
    }

    fun buildGetAppList(): ByteArray = ProtoWriter().apply {
        writeUInt32(1, CommandType.THIRD_PARTY_APP.toLong())
        writeUInt32(2, 0)
    }.toByteArray()

    fun buildPrepareInstall(packageName: String, versionCode: Int, size: Int): ByteArray = ProtoWriter().apply {
        writeUInt32(1, CommandType.THIRD_PARTY_APP.toLong())
        writeUInt32(2, 1)
        writeMessage(22) {
            writeMessage(2) {
                writeString(1, packageName)
                writeUInt32(2, versionCode.toLong())
                writeUInt32(3, size.toLong())
            }
        }
    }.toByteArray()

    fun buildLaunchApp(ref: RpkRef, pageName: String? = "pages/home"): ByteArray = ProtoWriter().apply {
        writeUInt32(1, CommandType.THIRD_PARTY_APP.toLong())
        writeUInt32(2, 4)
        writeMessage(22) {
            writeMessage(6) {
                writeRpkRef(1, ref)
                if (!pageName.isNullOrEmpty()) {
                    writeString(2, pageName)
                }
            }
        }
    }.toByteArray()

    fun buildPhoneAppStatus(ref: RpkRef, status: Int): ByteArray = ProtoWriter().apply {
        writeUInt32(1, CommandType.THIRD_PARTY_APP.toLong())
        writeUInt32(2, 7)
        writeMessage(22) {
            writeMessage(8) {
                writeRpkRef(1, ref)
                writeUInt32(2, status.toLong())
            }
        }
    }.toByteArray()

    fun buildSendInterconnectMessage(ref: RpkRef, payload: ByteArray): ByteArray = ProtoWriter().apply {
        writeUInt32(1, CommandType.THIRD_PARTY_APP.toLong())
        writeUInt32(2, 8)
        writeMessage(22) {
            writeMessage(9) {
                writeRpkRef(1, ref)
                writeBytes(2, payload)
            }
        }
    }.toByteArray()

    fun buildDataUploadRequest(md5sum: ByteArray, size: Int, uploadType: Int = 64): ByteArray = ProtoWriter().apply {
        writeUInt32(1, CommandType.DATA_UPLOAD.toLong())
        writeUInt32(2, 0)
        writeMessage(24) {
            writeMessage(1) {
                writeUInt32(1, uploadType.toLong())
                writeBytes(2, md5sum)
                writeUInt32(3, size.toLong())
            }
        }
    }.toByteArray()

    fun parsePacket(data: ByteArray): MiWearParsedPacket? {
        val fields = ProtoReader.parse(data) ?: return null
        val typeU64 = fields.firstOrNull { it.number == 1 }?.varint ?: return null
        if (typeU64 < 1L || typeU64 > 100L) return null
        val subtypeU64 = fields.firstOrNull { it.number == 2 }?.varint ?: 0L
        val statusU64 = fields.firstOrNull { it.number == 100 }?.varint
        return MiWearParsedPacket(
            type = typeU64.toInt(),
            subtype = subtypeU64.toInt(),
            status = statusU64?.toInt(),
            fields = fields,
            rawData = data
        )
    }

    fun parseAuthStep2(packet: MiWearParsedPacket): Pair<ByteArray, ByteArray>? {
        packet.firstBytes(3)?.let { authBytes ->
            val wnBytes = ProtoReader.parse(authBytes)?.firstOrNull { it.number == 31 }?.bytes
            val wnFields = wnBytes?.let { ProtoReader.parse(it) }
            val nonce = wnFields?.firstOrNull { it.number == 1 }?.bytes
            val hmac = wnFields?.firstOrNull { it.number == 2 }?.bytes
            if (nonce != null && hmac != null) return nonce to hmac
        }
        packet.firstBytes(7)?.let { altBytes ->
            val wnBytes = ProtoReader.parse(altBytes)?.firstOrNull { it.number == 2 }?.bytes
            val wnFields = wnBytes?.let { ProtoReader.parse(it) }
            val nonce = wnFields?.firstOrNull { it.number == 1 }?.bytes
            val hmac = wnFields?.firstOrNull { it.number == 2 }?.bytes
            if (nonce != null && hmac != null) return nonce to hmac
        }
        val nonces = mutableListOf<ByteArray>()
        val hmacs = mutableListOf<ByteArray>()
        fun inspect(fields: List<ProtoField>, depth: Int) {
            if (depth >= 5) return
            for (f in fields) {
                val b = f.bytes ?: continue
                if (b.size == 16) nonces.add(b)
                else if (b.size == 32) hmacs.add(b)
                else if (b.size > 16) ProtoReader.parse(b)?.let { inspect(it, depth + 1) }
            }
        }
        inspect(packet.fields, 0)
        if (nonces.isNotEmpty() && hmacs.isNotEmpty()) return nonces.first() to hmacs.first()
        return null
    }

    fun parseAuthStep3Status(packet: MiWearParsedPacket): Int? {
        packet.firstBytes(3)?.let { authBytes ->
            val resBytes = ProtoReader.parse(authBytes)?.firstOrNull { it.number == 33 }?.bytes
            val st = resBytes?.let { ProtoReader.parse(it) }?.firstOrNull { it.number == 1 }?.varint
            if (st != null) return st.toInt()
        }
        packet.firstBytes(7)?.let { altBytes ->
            val resBytes = ProtoReader.parse(altBytes)?.firstOrNull { it.number == 4 }?.bytes
            val st = resBytes?.let { ProtoReader.parse(it) }?.firstOrNull { it.number == 1 }?.varint
            if (st != null) return st.toInt()
        }
        return packet.status
    }

    fun parseDeviceInfo(packet: MiWearParsedPacket): MiWearDeviceInfo {
        val strings = mutableListOf<String>()
        fun collect(data: ByteArray, depth: Int) {
            if (depth >= 4) return
            val fields = ProtoReader.parse(data) ?: return
            for (f in fields) {
                val b = f.bytes ?: continue
                if (b.isEmpty()) continue
                val sub = ProtoReader.parse(b)
                if (sub != null && sub.isNotEmpty() && sub.all { it.number < 64 }) {
                    collect(b, depth + 1)
                }
                if (b.size >= 3 && b.all { (it.toInt() and 0xFF) in 32..126 }) {
                    strings.add(String(b, Charsets.US_ASCII))
                }
            }
        }
        (packet.firstBytes(4) ?: packet.firstBytes(3))?.let { collect(it, 0) }
        val model = strings.firstOrNull {
            it.startsWith("miwear.") || it.startsWith("M2") || it.startsWith("N6")
        } ?: strings.firstOrNull() ?: "Xiaomi Band"
        val fw = strings.firstOrNull {
            it.split(".").size >= 3 && it.firstOrNull()?.isDigit() == true
        } ?: "Unknown"
        val serial = strings.firstOrNull { it != model && it != fw && it.length >= 8 } ?: ""
        return MiWearDeviceInfo(model = model, firmware = fw, serial = serial)
    }

    fun parseAppList(packet: MiWearParsedPacket): List<RpkAppInfo> {
        val rpkBytes = packet.firstBytes(22) ?: return emptyList()
        val rpkFields = ProtoReader.parse(rpkBytes) ?: return emptyList()
        val listBytes = rpkFields.firstOrNull { it.number == 1 }?.bytes ?: return emptyList()
        val listFields = ProtoReader.parse(listBytes) ?: return emptyList()

        val apps = mutableListOf<RpkAppInfo>()
        for (item in listFields) {
            if (item.number != 1) continue
            val itemBytes = item.bytes ?: continue
            val f = ProtoReader.parse(itemBytes) ?: continue
            val pkg = f.firstOrNull { it.number == 1 }?.bytes?.toString(Charsets.UTF_8) ?: continue
            val fp = f.firstOrNull { it.number == 2 }?.bytes ?: ByteArray(0)
            val vc = f.firstOrNull { it.number == 3 }?.varint?.toInt() ?: 0
            val canRemove = (f.firstOrNull { it.number == 4 }?.varint ?: 1L) != 0L
            val name = f.firstOrNull { it.number == 5 }?.bytes?.toString(Charsets.UTF_8) ?: pkg
            apps.add(RpkAppInfo(pkg, fp, vc, canRemove, name))
        }
        return apps
    }

    fun parsePrepareInstallCmd(packet: MiWearParsedPacket): Int? {
        val rpkBytes = packet.firstBytes(22) ?: return null
        val startBytes = ProtoReader.parse(rpkBytes)?.firstOrNull { it.number == 3 }?.bytes ?: return null
        return ProtoReader.parse(startBytes)?.firstOrNull { it.number == 1 }?.varint?.toInt()
    }

    fun parseInstallResult(packet: MiWearParsedPacket): Pair<Int, String>? {
        val rpkBytes = packet.firstBytes(22) ?: return null
        val rpkFields = ProtoReader.parse(rpkBytes) ?: return null
        val resBytes = rpkFields.firstOrNull { it.number == 4 }?.bytes ?: return null
        val resFields = ProtoReader.parse(resBytes) ?: return null
        val status = resFields.firstOrNull { it.number == 1 }?.varint?.toInt() ?: 0
        var pkg = resFields.firstOrNull { it.number == 2 }?.bytes?.toString(Charsets.UTF_8) ?: ""
        if (pkg.isEmpty()) {
            resFields.firstOrNull { it.number == 3 }?.bytes?.let { appBytes ->
                pkg = ProtoReader.parse(appBytes)?.firstOrNull { it.number == 1 }?.bytes?.toString(Charsets.UTF_8) ?: ""
            }
        }
        return status to pkg
    }

    fun parseAppStatusRequest(packet: MiWearParsedPacket): RpkRef? {
        val rpkBytes = packet.firstBytes(22) ?: return null
        val appBytes = ProtoReader.parse(rpkBytes)?.firstOrNull { it.number == 5 }?.bytes ?: return null
        val appFields = ProtoReader.parse(appBytes) ?: return null
        val pkg = appFields.firstOrNull { it.number == 1 }?.bytes?.toString(Charsets.UTF_8) ?: return null
        val fp = appFields.firstOrNull { it.number == 2 }?.bytes ?: ByteArray(0)
        return RpkRef(pkg, fp)
    }

    fun parseInterconnectMessage(packet: MiWearParsedPacket): Pair<RpkRef, ByteArray>? {
        val rpkBytes = packet.firstBytes(22) ?: return null
        val msgBytes = ProtoReader.parse(rpkBytes)?.firstOrNull { it.number == 9 }?.bytes ?: return null
        val msgFields = ProtoReader.parse(msgBytes) ?: return null
        val appBytes = msgFields.firstOrNull { it.number == 1 }?.bytes ?: return null
        val payload = msgFields.firstOrNull { it.number == 2 }?.bytes ?: return null
        val appFields = ProtoReader.parse(appBytes) ?: return null
        val pkg = appFields.firstOrNull { it.number == 1 }?.bytes?.toString(Charsets.UTF_8) ?: return null
        val fp = appFields.firstOrNull { it.number == 2 }?.bytes ?: ByteArray(0)
        return RpkRef(pkg, fp) to payload
    }

    fun parseDataUploadAck(packet: MiWearParsedPacket): MiWearDataUploadAck? {
        val duBytes = packet.firstBytes(24) ?: return null
        val ackBytes = ProtoReader.parse(duBytes)?.firstOrNull { it.number == 2 }?.bytes ?: return null
        val f = ProtoReader.parse(ackBytes) ?: return null
        val md5 = f.firstOrNull { it.number == 1 }?.bytes ?: ByteArray(0)
        val status = f.firstOrNull { it.number == 2 }?.varint?.toInt() ?: 0
        val resume = f.firstOrNull { it.number == 4 }?.varint?.toInt() ?: 0
        val chunk = f.firstOrNull { it.number == 5 }?.varint?.toInt() ?: 880
        return MiWearDataUploadAck(md5, status, resume, chunk)
    }
}
