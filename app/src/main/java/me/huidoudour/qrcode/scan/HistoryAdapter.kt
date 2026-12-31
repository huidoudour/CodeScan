package me.huidoudour.qrcode.scan

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.*

class HistoryAdapter(
    private var scanResults: List<ScanResult>,
    private val onActionSelected: (ScanResult, String) -> Unit,
    private val onSelectionChanged: () -> Unit
) : RecyclerView.Adapter<HistoryAdapter.ViewHolder>() {

    private val selectedIds = mutableSetOf<Int>()

    var isSelectionMode: Boolean = false
        private set

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val cardView: MaterialCardView = view as MaterialCardView
        val contentTextView: TextView = view.findViewById(R.id.contentTextView)
        val remarkTextView: TextView = view.findViewById(R.id.remarkTextView)
        val codeTypeTextView: TextView = view.findViewById(R.id.codeTypeTextView)
        val timestampTextView: TextView = view.findViewById(R.id.timestampTextView)
        val selectionCheckBox: MaterialCheckBox = view.findViewById(R.id.selectionCheckBox)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_history, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val scanResult = scanResults[position]
        val context = holder.itemView.context
        holder.contentTextView.text = scanResult.content

        // 设置备注（如果有）
        if (!scanResult.remark.isNullOrEmpty()) {
            holder.remarkTextView.text = scanResult.remark
            holder.remarkTextView.visibility = View.VISIBLE
        } else {
            holder.remarkTextView.visibility = View.GONE
        }

        // 设置码类型
        val codeTypeDisplay = when (scanResult.codeType) {
            "QR_CODE" -> context.getString(R.string.code_type_qr)
            "CODE_128", "CODE_39", "CODE_93", "EAN_13", "EAN_8", "UPC_A", "UPC_E", "CODABAR", "ITF" ->
                context.getString(R.string.code_type_barcode, scanResult.codeType)
            "DATA_MATRIX", "AZTEC", "PDF417" ->
                context.getString(R.string.code_type_special, scanResult.codeType)
            else -> scanResult.codeType
        }
        holder.codeTypeTextView.text = codeTypeDisplay

        // 格式化时间戳
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val dateString = dateFormat.format(Date(scanResult.timestamp))
        holder.timestampTextView.text = dateString

        // 批量选择状态
        val isSelected = selectedIds.contains(scanResult.id)
        holder.selectionCheckBox.visibility = if (isSelectionMode) View.VISIBLE else View.GONE
        holder.selectionCheckBox.isChecked = isSelected
        if (isSelectionMode) {
            val strokeColor = if (isSelected) {
                MaterialColors.getColor(holder.cardView, androidx.appcompat.R.attr.colorPrimary)
            } else {
                MaterialColors.getColor(holder.cardView, com.google.android.material.R.attr.colorOutline)
            }
            holder.cardView.strokeColor = strokeColor
            holder.cardView.strokeWidth = if (isSelected) 2 else 1
        } else {
            holder.cardView.strokeColor =
                MaterialColors.getColor(holder.cardView, com.google.android.material.R.attr.colorOutline)
            holder.cardView.strokeWidth = 1
        }

        holder.itemView.setOnClickListener {
            if (isSelectionMode) {
                toggleSelection(scanResult)
            }
        }

        holder.itemView.setOnLongClickListener {
            if (isSelectionMode) {
                toggleSelection(scanResult)
                return@setOnLongClickListener true
            }
            MaterialAlertDialogBuilder(context, R.style.Theme_CodeScan_Dialog)
                .setTitle(context.getString(R.string.dialog_title_select_action))
                .setItems(arrayOf(
                    context.getString(R.string.action_edit),
                    context.getString(R.string.action_delete),
                    context.getString(R.string.action_export)
                )) { dialog, which ->
                    when (which) {
                        0 -> onActionSelected(scanResult, "edit")
                        1 -> onActionSelected(scanResult, "delete")
                        2 -> onActionSelected(scanResult, "export")
                    }
                    dialog.dismiss()
                }
                .setBackgroundInsetStart(32)
                .setBackgroundInsetEnd(32)
                .show()
            true
        }
    }

    override fun getItemCount() = scanResults.size

    fun updateData(newScanResults: List<ScanResult>) {
        this.scanResults = newScanResults
        if (selectedIds.isNotEmpty()) {
            val validIds = newScanResults.map { it.id }.toSet()
            selectedIds.retainAll(validIds)
        }
        notifyDataSetChanged()
    }

    fun enterSelectionMode() {
        isSelectionMode = true
        selectedIds.clear()
        notifyDataSetChanged()
        onSelectionChanged()
    }

    fun exitSelectionMode() {
        isSelectionMode = false
        selectedIds.clear()
        notifyDataSetChanged()
        onSelectionChanged()
    }

    fun toggleSelection(scanResult: ScanResult) {
        if (!selectedIds.remove(scanResult.id)) {
            selectedIds.add(scanResult.id)
        }
        notifyDataSetChanged()
        onSelectionChanged()
    }

    fun toggleSelectAll() {
        if (isAllSelected()) {
            selectedIds.clear()
        } else {
            selectedIds.addAll(scanResults.map { it.id })
        }
        notifyDataSetChanged()
        onSelectionChanged()
    }

    fun isAllSelected(): Boolean =
        scanResults.isNotEmpty() && scanResults.all { selectedIds.contains(it.id) }

    fun getSelectedCount(): Int = selectedIds.size

    fun getSelectedResults(): List<ScanResult> =
        scanResults.filter { selectedIds.contains(it.id) }
}
