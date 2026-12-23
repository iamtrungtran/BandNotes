package com.bandnotes.app.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class BandRenderMode(
    val raw: String,
    val displayName: String,
    val shortBadge: String,
    val descriptionText: String
) {
    MARKDOWN(
        raw = "markdown",
        displayName = "Markdown đẹp",
        shortBadge = "Markdown",
        descriptionText = "Giữ tiêu đề màu, danh sách, checklist, trích dẫn, khung công thức và bảng cuộn ngang trên Band."
    ),
    CLEAN_PLAIN(
        raw = "cleanPlain",
        displayName = "Văn bản sạch",
        shortBadge = "Văn bản sạch",
        descriptionText = "Gỡ toàn bộ ký tự Markdown thành văn bản thuần gọn nhẹ (vẫn giữ bản gốc trên điện thoại)."
    ),
    RAW_PLAIN(
        raw = "rawPlain",
        displayName = "Giữ nguyên gốc",
        shortBadge = "Nguyên gốc",
        descriptionText = "Hiển thị nguyên văn mọi ký tự thô lên Band."
    );

    companion object {
        fun fromRaw(raw: String?): BandRenderMode? = entries.firstOrNull { it.raw == raw }
    }
}

data class BandBlock(
    val kind: Kind,
    val text: String = "",
    val label: String = "",
    val marker: String = "",
    val indent: Int = 0,
    val checked: Boolean = false,
    val headers: List<String> = emptyList(),
    val rows: List<List<String>> = emptyList(),
    val colWidths: List<Int> = emptyList()
) {
    enum class Kind(val raw: String) {
        H1("h1"),
        H2("h2"),
        H3("h3"),
        BOLD("bold"),
        P("p"),
        LI("li"),
        TODO("todo"),
        QUOTE("quote"),
        CODE("code"),
        TABLE("table"),
        HR("hr")
    }

    val totalTableWidth: Int
        get() = colWidths.sum()

    fun toJson(): JSONObject {
        val obj = JSONObject()
        obj.put("t", kind.raw)
        when (kind) {
            Kind.H1, Kind.H2, Kind.H3, Kind.BOLD, Kind.CODE -> obj.put("x", text)
            Kind.P, Kind.QUOTE -> {
                obj.put("x", text)
                if (label.isNotEmpty()) obj.put("l", label)
            }
            Kind.LI -> {
                obj.put("x", text)
                if (marker.isNotEmpty()) obj.put("m", marker)
                if (indent > 0) obj.put("i", indent)
                if (label.isNotEmpty()) obj.put("l", label)
            }
            Kind.TODO -> {
                obj.put("x", text)
                obj.put("c", if (checked) 1 else 0)
            }
            Kind.TABLE -> {
                obj.put("h", JSONArray(headers))
                val rArr = JSONArray()
                for (row in rows) rArr.put(JSONArray(row))
                obj.put("r", rArr)
                obj.put("w", JSONArray(colWidths))
                obj.put("tw", totalTableWidth)
            }
            Kind.HR -> Unit
        }
        return obj
    }

    val plainFallbackText: String
        get() = when (kind) {
            Kind.HR -> "────────"
            Kind.TODO -> (if (checked) "☑ " else "☐ ") + text
            Kind.LI -> {
                val prefix = if (indent > 0) "  " else ""
                val m = marker.ifEmpty { "•" }
                if (label.isEmpty()) "$prefix$m $text" else "$prefix$m $label $text"
            }
            Kind.TABLE -> buildList {
                if (headers.isNotEmpty()) add(headers.joinToString(" | "))
                rows.forEach { add(it.joinToString(" | ")) }
            }.joinToString("\n")
            else -> if (label.isEmpty()) text else "$label $text"
        }

    val approxCharCount: Int
        get() = when (kind) {
            Kind.HR -> 0
            Kind.TABLE -> headers.sumOf { it.length } + rows.sumOf { row -> row.sumOf { it.length } }
            else -> label.length + text.length
        }
}

data class NoteItem(
    val id: String = "n_" + UUID.randomUUID().toString().take(8).lowercase(),
    val title: String,
    val rawContent: String,
    val tag: String = "",
    val isPinned: Boolean = false,
    val syncToBand: Boolean = true,
    val stripMarkdown: Boolean = true,
    val renderMode: BandRenderMode = BandRenderMode.MARKDOWN,
    val updatedAtMillis: Long = System.currentTimeMillis()
)

data class PreparedBandNote(
    val id: String,
    val title: String,
    val tag: String,
    val pin: Int,
    val renderMode: BandRenderMode,
    val blocks: List<BandBlock>,
    val paragraphs: List<String>,
    val contentHash: String,
    val fullHash: String,
    val charCount: Int,
    val bodyJsonBytes: ByteArray
)

enum class BandTransportMode(
    val raw: String,
    val label: String,
    val subtitle: String
) {
    AUTO("auto", "Tự động", "Ưu tiên BLE cho Band, SPP cho Watch và tự động chuyển dự phòng"),
    BLE("ble", "BLE (Band)", "BLE GATT FE95 (có dự phòng autoConnect khi status=147)"),
    CLASSIC_SPP("spp", "SPP (Watch)", "Bluetooth Classic RFCOMM/SPP cho Watch S1 Pro / S2 / S3 / S4");

    companion object {
        fun fromRaw(raw: String?): BandTransportMode =
            entries.firstOrNull { it.raw == raw } ?: AUTO
    }
}

enum class ActiveTransportKind(val label: String) {
    BLE_GATT("BLE GATT"),
    BLE_GATT_AUTOCONNECT("BLE GATT (autoConnect)"),
    CLASSIC_SPP_V2("Classic SPP V2 (A5A5)"),
    CLASSIC_SPP_V1("Classic SPP V1 (BADCFE)")
}

data class BandProfile(
    val deviceAddress: String = "",
    val deviceName: String = "",
    val authKeyHex: String = "",
    val region: String = "CN",
    val autoSyncEnabled: Boolean = true,
    val transportMode: BandTransportMode = BandTransportMode.AUTO
)

data class BandManifestEntry(
    val id: String,
    val hash: String,
    val pin: Int,
    val tag: String,
    val updatedAt: Long
)

data class DeltaSyncPlan(
    val toUpload: List<PreparedBandNote>,
    val toUpdateMeta: List<PreparedBandNote>,
    val toDeleteIds: List<String>
) {
    val isEmpty: Boolean
        get() = toUpload.isEmpty() && toUpdateMeta.isEmpty() && toDeleteIds.isEmpty()

    val totalOperations: Int
        get() = toUpload.size + toUpdateMeta.size + toDeleteIds.size
}

enum class BandFontSize(val code: String, val sp: Int) {
    SMALL("S", 16),
    MEDIUM("M", 19),
    LARGE("L", 23)
}

data class DiscoveredBandDevice(
    val address: String,
    val name: String,
    val rssi: Int,
    val isBondedOrConnected: Boolean,
    val seenViaBleScan: Boolean = false
)

sealed class BandConnectionState {
    data object Disconnected : BandConnectionState()
    data object Scanning : BandConnectionState()
    data object Connecting : BandConnectionState()
    data object Handshaking : BandConnectionState()
    data object Authenticating : BandConnectionState()
    data object Ready : BandConnectionState()
    data class Failed(val message: String) : BandConnectionState()

    val isReady: Boolean get() = this is Ready

    val label: String
        get() = when (this) {
            Disconnected -> "Chưa kết nối"
            Scanning -> "Đang tìm thiết bị..."
            Connecting -> "Đang kết nối Bluetooth..."
            Handshaking -> "Đang mở phiên L1..."
            Authenticating -> "Đang xác thực..."
            Ready -> "Đã kết nối"
            is Failed -> "Lỗi: $message"
        }
}

data class ExtractedBandCredential(
    val name: String,
    val macAddress: String,
    val authKeyHex: String,
    val region: String,
    val source: String
)
