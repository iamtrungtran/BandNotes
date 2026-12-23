package com.bandnotes.app.protocol

/**
 * Codec for Xiaomi Classic Bluetooth SPP V1 framing (`BA DC FE ... EF`)
 * used by dual-mode Xiaomi Watches such as Watch S1 / S1 Pro / S1 Active.
 *
 * Verified wire vectors:
 * - Client Version Request (11B): BA DC FE 00 C0 03 00 00 00 00 EF
 * - Watch Version Response (14B): BA DC FE 00 00 06 00 01 00 00 00 02 0E EF
 *
 * Frame layout:
 *   [0..2]     Magic header: 0xBA, 0xDC, 0xFE
 *   [3]        Flag (u8): 0x00 plain / control, non-zero for encrypted/channel flags
 *   [4]        OpCode / Type (u8): 0xC0 version req, 0x00 version resp / data, 0x01..0xFF channel/cmd
 *   [5..6]     Payload length (u16 little-endian)
 *   [7..7+N-1] Payload (N bytes)
 *   [7+N]      Tail delimiter: 0xEF
 */
data class MiWearSppV1Frame(
    val flag: Int,
    val opCode: Int,
    val payload: ByteArray
) {
    /**
     * Parses protocol version from a Version Response payload (e.g. `01 00 00 00 02 0E` -> version 1).
     */
    val negotiatedProtocolVersion: Int?
        get() = if (flag == 0 && opCode == 0 && payload.size >= 4) {
            payload[0].toInt() and 0xFF
        } else null
}

enum class SppV1ProtobufWrap(val label: String) {
    /** flag=0x00/0x01, opCode=0x01 (Protobuf channel), raw WearPacket payload */
    CHANNEL_OP1("SPP-V1(ch=1)"),
    /** flag=0x00, opCode=0x00, L2 [channel, opcode] + WearPacket payload */
    L2_PREFIXED("SPP-V1(L2)"),
    /** flag=0x01, opCode=0x00, raw WearPacket payload */
    FLAG1_OP0("SPP-V1(f=1,op=0)")
}

class MiWearSppV1Codec {
    companion object {
        const val MAGIC_0: Int = 0xBA
        const val MAGIC_1: Int = 0xDC
        const val MAGIC_2: Int = 0xFE
        const val TAIL: Int = 0xEF
        const val MAX_PAYLOAD_LENGTH: Int = 32768

        fun encodeFrame(flag: Int, opCode: Int, payload: ByteArray): ByteArray {
            val len = payload.size
            val out = ByteArray(8 + len)
            out[0] = MAGIC_0.toByte()
            out[1] = MAGIC_1.toByte()
            out[2] = MAGIC_2.toByte()
            out[3] = (flag and 0xFF).toByte()
            out[4] = (opCode and 0xFF).toByte()
            out[5] = (len and 0xFF).toByte()
            out[6] = ((len ushr 8) and 0xFF).toByte()
            if (len > 0) {
                System.arraycopy(payload, 0, out, 7, len)
            }
            out[7 + len] = TAIL.toByte()
            return out
        }

        /** Standard Xiaomi Watch S1 / S1 Pro SPP V1 Version Request: BA DC FE 00 C0 03 00 00 00 00 EF */
        fun encodeVersionRequest(): ByteArray =
            encodeFrame(flag = 0x00, opCode = 0xC0, payload = byteArrayOf(0x00, 0x00, 0x00))

        fun encodeData(
            channel: MiWearChannel,
            opcode: MiWearOpcode,
            payload: ByteArray,
            wrap: SppV1ProtobufWrap = SppV1ProtobufWrap.CHANNEL_OP1
        ): ByteArray = when (wrap) {
            SppV1ProtobufWrap.CHANNEL_OP1 -> {
                val flag = if (opcode == MiWearOpcode.ENCRYPTED) 0x01 else 0x00
                encodeFrame(flag = flag, opCode = channel.raw, payload = payload)
            }
            SppV1ProtobufWrap.L2_PREFIXED -> {
                val l2 = ByteArray(2 + payload.size)
                l2[0] = channel.raw.toByte()
                l2[1] = opcode.raw.toByte()
                if (payload.isNotEmpty()) System.arraycopy(payload, 0, l2, 2, payload.size)
                encodeFrame(flag = 0x00, opCode = 0x00, payload = l2)
            }
            SppV1ProtobufWrap.FLAG1_OP0 -> {
                val flag = if (opcode == MiWearOpcode.ENCRYPTED) 0x02 else 0x01
                encodeFrame(flag = flag, opCode = if (channel == MiWearChannel.MASS) 0x02 else 0x00, payload = payload)
            }
        }
    }

    private val rxBuffer = ArrayList<Byte>()

    @Synchronized
    fun reset() {
        rxBuffer.clear()
    }

    @Synchronized
    fun appendReceivedBytes(data: ByteArray): List<MiWearSppV1Frame> {
        for (b in data) rxBuffer.add(b)
        val frames = mutableListOf<MiWearSppV1Frame>()

        while (rxBuffer.size >= 8) {
            val magicIdx = findMagicIndex()
            if (magicIdx < 0) {
                // Keep up to 2 trailing bytes in case a BA DC FE header splits across reads
                val keepCount = minOf(2, rxBuffer.size)
                val tail = rxBuffer.subList(rxBuffer.size - keepCount, rxBuffer.size).toList()
                rxBuffer.clear()
                rxBuffer.addAll(tail)
                break
            }

            if (magicIdx > 0) {
                rxBuffer.subList(0, magicIdx).clear()
            }
            if (rxBuffer.size < 8) break

            val flag = rxBuffer[3].toInt() and 0xFF
            val opCode = rxBuffer[4].toInt() and 0xFF
            val payloadLen = (rxBuffer[5].toInt() and 0xFF) or ((rxBuffer[6].toInt() and 0xFF) shl 8)

            if (payloadLen > MAX_PAYLOAD_LENGTH) {
                rxBuffer.subList(0, 3).clear()
                continue
            }

            val totalLen = 8 + payloadLen
            if (rxBuffer.size < totalLen) break

            val tailByte = rxBuffer[7 + payloadLen].toInt() and 0xFF
            if (tailByte != TAIL) {
                rxBuffer.subList(0, 3).clear()
                continue
            }

            val payload = ByteArray(payloadLen) { i -> rxBuffer[7 + i] }
            rxBuffer.subList(0, totalLen).clear()
            frames.add(MiWearSppV1Frame(flag = flag, opCode = opCode, payload = payload))
        }

        return frames
    }

    private fun findMagicIndex(): Int {
        for (i in 0 until rxBuffer.size - 2) {
            if ((rxBuffer[i].toInt() and 0xFF) == MAGIC_0 &&
                (rxBuffer[i + 1].toInt() and 0xFF) == MAGIC_1 &&
                (rxBuffer[i + 2].toInt() and 0xFF) == MAGIC_2
            ) {
                return i
            }
        }
        return -1
    }
}
