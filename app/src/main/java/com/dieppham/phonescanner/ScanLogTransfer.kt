package com.dieppham.phonescanner

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Xuất/nhập nhật ký quét dạng file .txt (UTF-8). Mỗi dòng, các cột cách nhau bằng TAB:
 *
 *   SĐT <TAB> yyyy-MM-dd HH:mm:ss <TAB> số lần quét <TAB> nhà mạng <TAB> ghi chú      (v2)
 *
 * File v1 cũ (không có cột nhà mạng: SĐT, thời gian, số lần, ghi chú) vẫn nhập được; phiên bản
 * được nhận biết qua dòng tiêu đề "# ... v2". Khi nhập, nhà mạng được nhận lại theo đầu số.
 *
 * v3: file gồm 2 phần, mỗi phần mở đầu bằng một dòng đánh dấu:
 *   ## SCAN   — nhật ký quét (các dòng như trên)
 *   ## CALL   — lịch sử cuộc gọi: SĐT <TAB> yyyy-MM-dd HH:mm:ss <TAB> ghim (1/0) <TAB> giờ ghim (có thể trống)
 * File v1/v2 không có dòng đánh dấu được coi là toàn bộ nằm trong phần SCAN.
 *
 * - Dòng bắt đầu bằng '#' là chú thích, bỏ qua khi nhập.
 * - Ghi chú của số được lặp ở mọi dòng của số đó; xuống dòng trong ghi chú ghi là "\n".
 * - Số chỉ có ghi chú (đã xóa nhật ký) ghi với cột thời gian để trống.
 */
object ScanLogTransfer {

    data class Entry(val phone: String, val timestamp: Long?, val scanCount: Int, val note: String)
    data class CallEntry(val phone: String, val timestamp: Long, val pinned: Boolean, val pinnedAt: Long)
    data class Parsed(val entries: List<Entry>, val skippedLines: Int, val calls: List<CallEntry> = emptyList())

    private const val TIME_PATTERN = "yyyy-MM-dd HH:mm:ss"
    private val PHONE_REGEX = Regex("""^0\d{9,10}$""")

    private fun fmt() = SimpleDateFormat(TIME_PATTERN, Locale.US).apply { isLenient = false }

    private fun escapeNote(s: String): String =
        s.replace("\\", "\\\\").replace("\r\n", "\\n").replace("\n", "\\n").replace("\r", "\\n").replace("\t", " ")

    private fun unescapeNote(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2; continue }
                    '\\' -> { sb.append('\\'); i += 2; continue }
                }
            }
            sb.append(c); i++
        }
        return sb.toString()
    }

    fun buildExport(records: List<ScanRecord>, notes: List<PhoneNote>, calls: List<CallRecord> = emptyList()): String {
        val f = fmt()
        val noteMap = notes.associate { it.phoneNumber to it.note }
        val sb = StringBuilder()
        sb.append("# Nhat ky quet + lich su cuoc goi - PhoneScanner v3\n")
        sb.append("## SCAN\n")
        sb.append("# Cot (cach nhau bang TAB): SDT | Thoi gian quet (yyyy-MM-dd HH:mm:ss) | So lan quet | Nha mang | Ghi chu\n")
        records.sortedWith(compareBy<ScanRecord> { it.timestamp }.thenBy { it.id }).forEach { r ->
            sb.append(r.phoneNumber).append('\t')
                .append(f.format(Date(r.timestamp))).append('\t')
                .append(r.scanCount).append('\t')
                .append(r.carrier.replace('\t', ' ')).append('\t')
                .append(escapeNote(noteMap[r.phoneNumber] ?: "")).append('\n')
        }
        val withRecords = records.map { it.phoneNumber }.toSet()
        notes.filter { it.phoneNumber !in withRecords }.forEach { n ->
            sb.append(n.phoneNumber).append("\t\t\t")
                .append(CarrierDetector.detect(n.phoneNumber)).append('\t')
                .append(escapeNote(n.note)).append('\n')
        }
        sb.append("## CALL\n")
        sb.append("# Cot (cach nhau bang TAB): SDT | Thoi gian goi (yyyy-MM-dd HH:mm:ss) | Ghim (1/0) | Gio ghim\n")
        calls.sortedWith(compareBy<CallRecord> { it.timestamp }.thenBy { it.id }).forEach { c ->
            sb.append(c.phoneNumber).append('\t')
                .append(f.format(Date(c.timestamp))).append('\t')
                .append(if (c.isPinned) "1" else "0").append('\t')
                .append(if (c.isPinned && c.pinnedAt > 0) f.format(Date(c.pinnedAt)) else "").append('\n')
        }
        return sb.toString()
    }

    private fun normalizePhone(raw: String): String? {
        var d = raw.trim().filter { it.isDigit() }
        if (d.startsWith("84") && d.length in 11..12) d = "0" + d.drop(2)
        return if (PHONE_REGEX.matches(d)) d else null
    }

    fun parse(text: String): Parsed {
        val f = fmt()
        val entries = mutableListOf<Entry>()
        val calls = mutableListOf<CallEntry>()
        var skipped = 0
        val header = text.removePrefix("\uFEFF").lineSequence()
            .takeWhile { it.isBlank() || it.trimStart().startsWith("#") }.joinToString("\n")
        val version = Regex("""PhoneScanner v(\d+)""").find(header)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val noteIdx = if (version >= 2) 4 else 3
        var inCall = false
        text.removePrefix("\uFEFF").lineSequence().forEach { line0 ->
            val line = line0.trimEnd('\r')
            val t = line.trim()
            if (t == "## SCAN") { inCall = false; return@forEach }
            if (t == "## CALL") { inCall = true; return@forEach }
            if (line.isBlank() || line.trimStart().startsWith("#")) return@forEach

            if (inCall) {
                val cols = line.split('\t')
                val phone = normalizePhone(cols[0])
                val ts = cols.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { runCatching { f.parse(it)?.time }.getOrNull() }
                if (phone == null || ts == null) { skipped++; return@forEach }
                val pinned = cols.getOrNull(2)?.trim() == "1"
                val pinnedAt = if (!pinned) 0L else
                    cols.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() }
                        ?.let { runCatching { f.parse(it)?.time }.getOrNull() } ?: ts
                calls += CallEntry(phone, ts, pinned, pinnedAt)
                return@forEach
            }

            val cols = line.split('\t', limit = noteIdx + 1)
            val phone = normalizePhone(cols[0])
            if (phone == null) { skipped++; return@forEach }
            val timeStr = cols.getOrNull(1)?.trim().orEmpty()
            val ts = if (timeStr.isEmpty()) null else runCatching { f.parse(timeStr)?.time }.getOrNull()
            if (timeStr.isNotEmpty() && ts == null) { skipped++; return@forEach }
            val count = cols.getOrNull(2)?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            val note = unescapeNote(cols.getOrNull(noteIdx).orEmpty()).trim().take(200)
            entries += Entry(phone, ts, count, note)
        }
        return Parsed(entries, skipped, calls)
    }
}
