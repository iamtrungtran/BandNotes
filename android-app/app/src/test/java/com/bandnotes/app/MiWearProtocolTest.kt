package com.bandnotes.app

import com.bandnotes.app.model.BandTransportMode
import com.bandnotes.app.protocol.MiWearChannel
import com.bandnotes.app.protocol.MiWearCrypto
import com.bandnotes.app.protocol.MiWearFrameCodec
import com.bandnotes.app.protocol.MiWearFrameType
import com.bandnotes.app.protocol.MiWearInstallSupport
import com.bandnotes.app.protocol.MiWearOpcode
import com.bandnotes.app.protocol.MiWearPostAuthCipherMode
import com.bandnotes.app.protocol.MiWearProtobuf
import com.bandnotes.app.protocol.MiWearSessionKeys
import com.bandnotes.app.protocol.MiWearSppV1Codec
import com.bandnotes.app.protocol.ProtoReader
import com.bandnotes.app.protocol.SppV1ProtobufWrap
import com.bandnotes.app.service.AuthKeyFileParser
import com.bandnotes.app.service.BandTransportPlanner
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class MiWearProtocolTest {
    @Test
    fun testCRC16ARCTestVector() {
        assertEquals(0xBB3D, MiWearCrypto.crc16ARC("123456789".toByteArray()))
    }

    @Test
    fun testCRC32IEEETestVector() {
        assertEquals(0xCBF43926L, MiWearCrypto.crc32IEEE("123456789".toByteArray()))
    }

    @Test
    fun testHKDFSessionKeyDerivation() {
        val keys = MiWearCrypto.deriveSessionKeys(
            authKey = ByteArray(16) { 0x11 },
            phoneNonce = ByteArray(16) { 0x22 },
            watchNonce = ByteArray(16) { 0x33 }
        )
        assertEquals(16, keys.decKey.size)
        assertEquals(16, keys.encKey.size)
        assertEquals(4, keys.decNonce.size)
        assertEquals(4, keys.encNonce.size)
        assertTrue(!keys.decKey.contentEquals(keys.encKey))
    }

    @Test
    fun testAllPostAuthCipherModesRoundTripAndCCMTamperDetection() {
        val txKeys = MiWearCrypto.deriveSessionKeys(
            authKey = ByteArray(16) { it.toByte() },
            phoneNonce = ByteArray(16) { (16 + it).toByte() },
            watchNonce = ByteArray(16) { (32 + it).toByte() }
        )
        val rxMirrored = MiWearSessionKeys(
            decKey = txKeys.encKey,
            encKey = txKeys.decKey,
            decNonce = txKeys.encNonce,
            encNonce = txKeys.decNonce
        )
        val plaintext = MiWearProtobuf.buildGetDeviceInfo()

        for (mode in MiWearPostAuthCipherMode.entries) {
            val ct = MiWearCrypto.encryptPostAuth(plaintext, txKeys, mode, counter = 3L, frameSequence = 7)
            val pt = MiWearCrypto.decryptPostAuth(ct, rxMirrored, mode, counter = 3L, frameSequence = 7)
            assertNotNull("Decrypt failed for ${mode.label}", pt)
            assertArrayEquals("Mismatch for ${mode.label}", plaintext, pt)

            if (mode.isCCM) {
                val expectedTagLen = if (mode == MiWearPostAuthCipherMode.CCM_TAG8_LE) 8 else 4
                assertEquals(plaintext.size + expectedTagLen, ct.size)

                val tampered = ct.copyOf()
                tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0x01).toByte()
                assertNull("Tamper should fail for ${mode.label}", MiWearCrypto.decryptPostAuth(tampered, rxMirrored, mode, counter = 3L, frameSequence = 7))
                assertNull("Wrong ctr/seq should fail for ${mode.label}", MiWearCrypto.decryptPostAuth(ct, rxMirrored, mode, counter = 4L, frameSequence = 8))
            } else {
                assertEquals(plaintext.size, ct.size)
            }
        }
    }

    @Test
    fun testFrameCodecSessionConfigVectorAndRecovery() {
        val hex = "a5a5020016004d6a02010300030212020200008003020003000402007017"
        val frameData = MiWearCrypto.bytesFromHex(hex)!!
        val codec = MiWearFrameCodec()
        val stream = byteArrayOf(0x00, 0xFF.toByte(), 0xA5.toByte(), 0x99.toByte()) + frameData

        val parsed = MiWearFrameCodec.fragmentForMTU(stream, 20).flatMap { codec.appendReceivedBytes(it) }
        assertEquals(1, parsed.size)
        assertEquals(MiWearFrameType.SESSION_CONFIG, parsed[0].type)
        assertEquals(0, parsed[0].sequence)
        assertEquals(22, parsed[0].body.size)
    }

    @Test
    fun testAuthDeviceInfoUsesIOSDeviceTypeAndFloatWireType() {
        val data = MiWearProtobuf.buildAuthDeviceInfo(phoneModel = "iPhone", apiLevel = 18.0f, region = "CN")
        val fields = ProtoReader.parse(data)!!
        assertEquals(1L, fields.first { it.number == 1 }.varint)
        val apiField = fields.first { it.number == 2 }
        assertEquals(5, apiField.wireType)
        assertEquals(18.0f, java.lang.Float.intBitsToFloat(apiField.fixed32!!), 0.001f)
    }

    @Test
    fun testMassBlockAndOneBasedFragmentation() {
        val sampleRpk = ByteArray(2000) { 0x5A }
        val block = MiWearInstallSupport.buildMassDataBlock(sampleRpk)
        assertEquals(0x00, block[0].toInt() and 0xFF)
        assertEquals(0x40, block[1].toInt() and 0xFF)
        assertEquals(2 + 16 + 4 + sampleRpk.size + 4, block.size)

        val frags = MiWearInstallSupport.fragmentMassBlock(block, 880)
        assertEquals(3, frags.size)
        frags.forEachIndexed { idx, f ->
            val total = (f[0].toInt() and 0xFF) or ((f[1].toInt() and 0xFF) shl 8)
            val oneBased = (f[2].toInt() and 0xFF) or ((f[3].toInt() and 0xFF) shl 8)
            assertEquals(3, total)
            assertEquals(idx + 1, oneBased)
        }
    }

    @Test
    fun testAuthKeyFileParserExtractsHexAndBase64Keys() {
        val rawKey = ByteArray(16) { it.toByte() }
        val b64 = Base64.getEncoder().encodeToString(rawKey)
        assertArrayEquals(rawKey, MiWearCrypto.parseAuthKeyData(b64))

        val logSample = """
            {"deviceName":"Xiaomi Smart Band 10","mac":"AA:BB:CC:DD:EE:FF","encryptKey":"$b64","region":"GL"}
            [INFO] model=miwear.watch.m2616 connect_key=abcdef0123456789abcdef0123456789
        """.trimIndent()
        val found = AuthKeyFileParser.parseBytes(logSample.toByteArray(), "registerList_sg.json")
        assertEquals(2, found.size)
        val hexes = found.map { it.authKeyHex }.toSet()
        assertTrue("000102030405060708090a0b0c0d0e0f" in hexes)
        assertTrue("abcdef0123456789abcdef0123456789" in hexes)
    }

    @Test
    fun testBuildLaunchAppEncodesPageNameAndOptionalFallback() {
        val ref = com.bandnotes.app.protocol.RpkRef("com.band11.notes", ByteArray(20) { 0xAB.toByte() })

        val withPage = MiWearProtobuf.buildLaunchApp(ref, "pages/home")
        val pkt1 = MiWearProtobuf.parsePacket(withPage)!!
        val rpk1 = ProtoReader.parse(pkt1.firstBytes(22)!!)!!
        val launch1 = ProtoReader.parse(rpk1.first { it.number == 6 }.bytes!!)!!
        val pageStr = launch1.first { it.number == 2 }.bytes!!.toString(Charsets.UTF_8)
        assertEquals("pages/home", pageStr)

        val defaultEntry = MiWearProtobuf.buildLaunchApp(ref, null)
        val pkt2 = MiWearProtobuf.parsePacket(defaultEntry)!!
        val rpk2 = ProtoReader.parse(pkt2.firstBytes(22)!!)!!
        val launch2 = ProtoReader.parse(rpk2.first { it.number == 6 }.bytes!!)!!
        assertNull(launch2.firstOrNull { it.number == 2 })
    }

    @Test
    fun testSppV1CodecMatchesWatchS1ProWireVectorsAndReassembly() {
        val verReq = MiWearSppV1Codec.encodeVersionRequest()
        assertEquals("badcfe00c00300000000ef", MiWearCrypto.hexString(verReq))

        val watchResp = MiWearCrypto.bytesFromHex("badcfe0000060001000000020eef")!!
        val stream = byteArrayOf(0x00, 0xBA.toByte(), 0x11) + watchResp
        val codec = MiWearSppV1Codec()
        val parsed = stream.toList().chunked(3).flatMap { chunk ->
            codec.appendReceivedBytes(chunk.toByteArray())
        }
        assertEquals(1, parsed.size)
        assertEquals(0, parsed[0].flag)
        assertEquals(0, parsed[0].opCode)
        assertEquals(6, parsed[0].payload.size)
        assertEquals(1, parsed[0].negotiatedProtocolVersion)

        val samplePb = MiWearProtobuf.buildGetDeviceInfo()
        for (wrap in SppV1ProtobufWrap.entries) {
            val encoded = MiWearSppV1Codec.encodeData(MiWearChannel.PROTOBUF, MiWearOpcode.PLAIN, samplePb, wrap)
            val decoded = MiWearSppV1Codec().appendReceivedBytes(encoded)
            assertEquals("Failed wrap ${wrap.label}", 1, decoded.size)
        }
    }

    @Test
    fun testTransportPlannerAndSppUuidFiltering() {
        val watchOrder = BandTransportPlanner.planOrder(
            mode = BandTransportMode.AUTO,
            deviceName = "Xiaomi Watch S1 Pro BEF4",
            deviceType = 3, // DEVICE_TYPE_DUAL
            isBonded = true,
            seenViaBleScan = false
        )
        assertEquals(
            listOf(BandTransportPlanner.LinkAttempt.CLASSIC_SPP, BandTransportPlanner.LinkAttempt.BLE),
            watchOrder
        )
        assertTrue(BandTransportPlanner.isLikelyLegacySppV1Watch("Xiaomi Watch S1 Pro BEF4"))

        val bandOrder = BandTransportPlanner.planOrder(
            mode = BandTransportMode.AUTO,
            deviceName = "Xiaomi Smart Band 10",
            deviceType = 2, // DEVICE_TYPE_LE
            isBonded = true,
            seenViaBleScan = true
        )
        assertEquals(
            listOf(BandTransportPlanner.LinkAttempt.BLE, BandTransportPlanner.LinkAttempt.CLASSIC_SPP),
            bandOrder
        )

        val hfpUuid = UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb")
        val vendorUuid = UUID.fromString("12345678-1234-5678-1234-56789abcdef0")
        val candidates = BandTransportPlanner.candidateSppUuids(listOf(hfpUuid, vendorUuid))
        assertEquals(BandTransportPlanner.STANDARD_SPP_UUID, candidates.first())
        assertTrue(vendorUuid in candidates)
        assertTrue(hfpUuid !in candidates)

        val androidDevInfo = MiWearProtobuf.buildAuthDeviceInfo(
            phoneModel = "Android",
            apiLevel = 34.0f,
            region = "GL",
            deviceType = 0
        )
        val fields = ProtoReader.parse(androidDevInfo)!!
        assertEquals(0L, fields.first { it.number == 1 }.varint)
    }
}
