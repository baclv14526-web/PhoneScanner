package com.dieppham.phonescanner

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dieppham.phonescanner.databinding.ItemScanDayHeaderBinding
import com.dieppham.phonescanner.databinding.ItemScanRecordBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Phần tử hiển thị trong nhật ký quét: tiêu đề ngày hoặc một lượt quét. */
sealed class ScanLogItem {
    /** collapsible=false: nhóm HÔM NAY luôn mở. expanded: trạng thái mở của nhóm thu gọn được. */
    data class DayHeader(
        val dayKey: String,
        val label: String,
        val count: Int,
        val collapsible: Boolean,
        val expanded: Boolean
    ) : ScanLogItem()
    /** note: nội dung ghi chú (null nếu không có hoặc đang ẩn). locked: ghi chú đang bị ẩn toàn bộ. */
    data class Row(val record: ScanRecord, val note: String?, val locked: Boolean = false) : ScanLogItem()
}

class ScanLogAdapter(
    private val onRowClick: (ScanRecord) -> Unit,
    private val onHeaderClick: (dayKey: String) -> Unit,
    private val onNoteClick: (phone: String, currentNote: String?) -> Unit
) : ListAdapter<ScanLogItem, RecyclerView.ViewHolder>(DIFF) {

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_ROW = 1

        private val DIFF = object : DiffUtil.ItemCallback<ScanLogItem>() {
            override fun areItemsTheSame(a: ScanLogItem, b: ScanLogItem): Boolean = when {
                a is ScanLogItem.DayHeader && b is ScanLogItem.DayHeader -> a.dayKey == b.dayKey
                a is ScanLogItem.Row && b is ScanLogItem.Row -> a.record.id == b.record.id
                else -> false
            }

            override fun areContentsTheSame(a: ScanLogItem, b: ScanLogItem): Boolean = a == b
        }
    }

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is ScanLogItem.DayHeader -> TYPE_HEADER
        is ScanLogItem.Row -> TYPE_ROW
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderVH(ItemScanDayHeaderBinding.inflate(inflater, parent, false))
        } else {
            RowVH(ItemScanRecordBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is ScanLogItem.DayHeader -> (holder as HeaderVH).bind(item)
            is ScanLogItem.Row -> (holder as RowVH).bind(item)
        }
    }

    private inner class HeaderVH(private val b: ItemScanDayHeaderBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: ScanLogItem.DayHeader) {
            b.tvDayLabel.text = item.label
            b.tvCount.text = "${item.count} lượt quét"
            if (item.collapsible) {
                // Thẻ bấm được: nền thẻ + mũi tên
                b.root.setBackgroundResource(R.drawable.bg_day_card)
                b.tvChevron.visibility = View.VISIBLE
                b.tvChevron.text = if (item.expanded) "▾" else "▸"
                b.root.isClickable = true
                b.root.contentDescription =
                    "${item.label}, ${item.count} lượt quét, " + if (item.expanded) "đang mở" else "đang thu gọn"
                b.root.setOnClickListener { onHeaderClick(item.dayKey) }
            } else {
                // HÔM NAY: tiêu đề phẳng như cũ, luôn hiện đủ danh sách
                b.root.background = null
                b.tvChevron.visibility = View.GONE
                b.root.isClickable = false
                b.root.setOnClickListener(null)
            }
        }
    }

    private inner class RowVH(private val b: ItemScanRecordBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: ScanLogItem.Row) {
            val r = item.record
            b.tvNumber.text = PhoneNumberExtractor.formatForDisplay(r.phoneNumber)
            b.tvCarrier.text = r.carrier
            b.tvCarrier.setTextColor(CarrierDetector.colorFor(r.carrier))
            b.tvTime.text = timeFmt.format(Date(r.timestamp))
            b.tvIcon.setImageResource(
                if (r.carrier == CarrierDetector.LANDLINE) R.drawable.ic_landline else R.drawable.ic_smartphone
            )
            if (r.scanCount > 1) {
                b.tvScanCount.visibility = View.VISIBLE
                b.tvScanCount.text = "×${r.scanCount}"
            } else {
                b.tvScanCount.visibility = View.GONE
            }
            val note = item.note
            if (item.locked) {
                // Ghi chú đang ẩn: không lộ nội dung, cũng không lộ số nào có ghi chú
                b.tvNote.visibility = View.GONE
                b.btnNote.text = "🔒"
            } else if (note.isNullOrBlank()) {
                b.tvNote.visibility = View.GONE
                b.btnNote.text = "📝"
            } else {
                b.tvNote.visibility = View.VISIBLE
                b.tvNote.text = "📝 $note"
                b.btnNote.text = "✏️"
            }
            b.btnNote.setOnClickListener { onNoteClick(r.phoneNumber, note) }
            b.root.setOnClickListener { onRowClick(r) }
        }
    }
}
