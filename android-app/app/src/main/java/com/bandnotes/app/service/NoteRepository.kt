package com.bandnotes.app.service

import android.content.Context
import com.bandnotes.app.model.BandProfile
import com.bandnotes.app.model.BandRenderMode
import com.bandnotes.app.model.BandTransportMode
import com.bandnotes.app.model.NoteItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class NoteRepository(private val context: Context) {
    private val notesFile = File(context.filesDir, "bandnotes_notes.json")
    private val profileFile = File(context.filesDir, "bandnotes_profile.json")

    private val _notes = MutableStateFlow<List<NoteItem>>(emptyList())
    val notes: StateFlow<List<NoteItem>> = _notes.asStateFlow()

    private val _profile = MutableStateFlow(BandProfile())
    val profile: StateFlow<BandProfile> = _profile.asStateFlow()

    init {
        load()
    }

    val allTags: List<String>
        get() = _notes.value.map { it.tag.trim() }.filter { it.isNotEmpty() }.distinct().sorted()

    val syncEnabledNotes: List<NoteItem>
        get() = _notes.value.filter { it.syncToBand }

    fun sortedNotes(list: List<NoteItem> = _notes.value): List<NoteItem> =
        list.sortedWith(
            compareByDescending<NoteItem> { it.isPinned }
                .thenByDescending { it.updatedAtMillis }
                .thenBy { it.title.lowercase() }
        )

    fun upsert(note: NoteItem) {
        val updated = note.copy(updatedAtMillis = System.currentTimeMillis())
        val current = _notes.value.toMutableList()
        val idx = current.indexOfFirst { it.id == updated.id }
        if (idx >= 0) current[idx] = updated else current.add(0, updated)
        _notes.value = current
        saveNotes()
    }

    fun delete(id: String) {
        _notes.value = _notes.value.filterNot { it.id == id }
        saveNotes()
    }

    fun togglePin(id: String) {
        _notes.value = _notes.value.map {
            if (it.id == id) it.copy(isPinned = !it.isPinned, updatedAtMillis = System.currentTimeMillis()) else it
        }
        saveNotes()
    }

    fun toggleSync(id: String) {
        _notes.value = _notes.value.map {
            if (it.id == id) it.copy(syncToBand = !it.syncToBand, updatedAtMillis = System.currentTimeMillis()) else it
        }
        saveNotes()
    }

    fun importText(fileName: String, content: String): NoteItem {
        val cleanTitle = fileName.substringBeforeLast('.').ifBlank { "Ghi chú mới" }
        val isMarkdown = fileName.endsWith(".md", ignoreCase = true) ||
            fileName.endsWith(".markdown", ignoreCase = true)
        val item = NoteItem(
            title = cleanTitle,
            rawContent = content,
            stripMarkdown = isMarkdown,
            renderMode = if (isMarkdown) BandRenderMode.MARKDOWN else BandRenderMode.RAW_PLAIN
        )
        upsert(item)
        return item
    }

    fun updateProfile(transform: (BandProfile) -> BandProfile) {
        _profile.value = transform(_profile.value)
        saveProfile()
    }

    private fun load() {
        if (profileFile.exists()) {
            runCatching {
                val obj = JSONObject(profileFile.readText())
                _profile.value = BandProfile(
                    deviceAddress = obj.optString("deviceAddress", ""),
                    deviceName = obj.optString("deviceName", ""),
                    authKeyHex = obj.optString("authKeyHex", ""),
                    region = obj.optString("region", "CN"),
                    autoSyncEnabled = obj.optBoolean("autoSyncEnabled", true),
                    transportMode = BandTransportMode.fromRaw(obj.optString("transportMode", "auto"))
                )
            }
        }

        if (notesFile.exists()) {
            runCatching {
                val arr = JSONArray(notesFile.readText())
                val list = mutableListOf<NoteItem>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val stripMd = o.optBoolean("stripMarkdown", true)
                    val mode = BandRenderMode.fromRaw(o.optString("renderMode", ""))
                        ?: if (stripMd) BandRenderMode.MARKDOWN else BandRenderMode.RAW_PLAIN
                    list.add(
                        NoteItem(
                            id = o.optString("id"),
                            title = o.optString("title", ""),
                            rawContent = o.optString("rawContent", ""),
                            tag = o.optString("tag", ""),
                            isPinned = o.optBoolean("isPinned", false),
                            syncToBand = o.optBoolean("syncToBand", true),
                            stripMarkdown = stripMd,
                            renderMode = mode,
                            updatedAtMillis = o.optLong("updatedAtMillis", System.currentTimeMillis())
                        )
                    )
                }
                _notes.value = list
                return
            }
        }

        // Default welcome note showcasing Block Markdown + table
        _notes.value = listOf(
            NoteItem(
                title = "Hướng dẫn BandNotes",
                rawContent = """
                    # Chào mừng tới BandNotes

                    Soạn **Markdown** hoặc dán **văn bản thuần** ngay trên Android, sau đó đẩy trực tiếp lên Xiaomi Smart Band / Watch chạy Vela OS qua BLE.

                    ## Tính năng nổi bật
                    - [x] Tiêu đề màu, danh sách & checklist
                    - [x] Bảng Markdown cuộn ngang mượt mà
                    - [ ] Bấm **Xem trước Band 212×520** để xem trước!

                    > **Mẹo:** Công thức như ${'$'}\frac{1}{8} AaBB${'$'} hay ${'$'}F_1${'$'} sẽ tự chuẩn hóa gọn cho màn hình đồng hồ.

                    | Chế độ | Mô tả |
                    | --- | --- |
                    | Markdown đẹp | Giữ cấu trúc, màu & bảng |
                    | Văn bản sạch | Gọn nhẹ tối đa |
                """.trimIndent(),
                tag = "Hướng dẫn",
                isPinned = true,
                syncToBand = true,
                renderMode = BandRenderMode.MARKDOWN
            )
        )
        saveNotes()
    }

    private fun saveNotes() {
        val arr = JSONArray()
        for (n in _notes.value) {
            arr.put(
                JSONObject().apply {
                    put("id", n.id)
                    put("title", n.title)
                    put("rawContent", n.rawContent)
                    put("tag", n.tag)
                    put("isPinned", n.isPinned)
                    put("syncToBand", n.syncToBand)
                    put("stripMarkdown", n.stripMarkdown)
                    put("renderMode", n.renderMode.raw)
                    put("updatedAtMillis", n.updatedAtMillis)
                }
            )
        }
        runCatching { notesFile.writeText(arr.toString()) }
    }

    private fun saveProfile() {
        val p = _profile.value
        val obj = JSONObject().apply {
            put("deviceAddress", p.deviceAddress)
            put("deviceName", p.deviceName)
            put("authKeyHex", p.authKeyHex)
            put("region", p.region)
            put("autoSyncEnabled", p.autoSyncEnabled)
            put("transportMode", p.transportMode.raw)
        }
        runCatching { profileFile.writeText(obj.toString()) }
    }
}
