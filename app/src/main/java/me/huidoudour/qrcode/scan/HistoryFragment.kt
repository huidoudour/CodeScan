package me.huidoudour.qrcode.scan

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.huidoudour.qrcode.scan.databinding.FragmentHistoryBinding
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

class HistoryFragment : Fragment() {

    private var _binding: FragmentHistoryBinding? = null
    private val binding get() = _binding!!

    private lateinit var db: AppDatabase
    private lateinit var adapter: HistoryAdapter
    private lateinit var jsonFileManager: JsonFileManager

    private var isInSelectionMode = false
    private var normalListBottomPadding = 0
    private var selectionListBottomPadding = 0

    private val selectionBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            exitSelectionMode()
        }
    }
    
    // 文件选择器（导入用），优先使用 FileManager，未安装则回退系统 SAF
    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri -> importFromJson(uri) }
        }
    }

    // 暂存待导出的 JSON 数据，供 SAF 回退时使用
    private var pendingExportJson: String? = null

    // 导出到 FileManager（ACTION_SEND）
    private val exportToFileManagerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            Toast.makeText(requireContext(), getString(R.string.export_success), Toast.LENGTH_SHORT).show()
        }
    }

    // SAF 回退导出（FileManager 未安装时）
    private val safExportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        uri?.let { writeJsonToUri(it) }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHistoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        db = AppDatabase.getDatabase(requireContext())
        jsonFileManager = JsonFileManager(requireContext())

        adapter = HistoryAdapter(
            emptyList(),
            onActionSelected = { scanResult, action ->
                when (action) {
                    "edit" -> showEditDialog(scanResult)
                    "delete" -> deleteScanResult(scanResult)
                    "export" -> navigateToExport(scanResult)
                }
            },
            onSelectionChanged = { if (isInSelectionMode) updateSelectionUi() }
        )

        binding.historyRecyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.historyRecyclerView.adapter = adapter

        normalListBottomPadding = binding.historyRecyclerView.paddingBottom
        selectionListBottomPadding = normalListBottomPadding + (56 * resources.displayMetrics.density).toInt()

        binding.btnBatchDelete.setOnClickListener { confirmBatchDelete() }
        binding.btnBatchExport.setOnClickListener { exportSelectedRecords() }

        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, selectionBackCallback)
        
        setupToolbarMenu()
        loadHistory()
    }

    /**
     * 仅在用户再次点击已选中的“记录”导航项时调用。
     */
    fun reloadWithLoadingAnimation() {
        loadHistory(showLoading = true)
    }
    
    private fun setupToolbarMenu() {
        binding.toolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_import_json -> {
                    val intent = FileManagerHelper.buildOpenFileIntent(requireContext(), "application/json")
                    filePickerLauncher.launch(intent)
                    true
                }
                R.id.action_clear_all -> {
                    showClearAllDialog()
                    true
                }
                R.id.action_export_all -> {
                    exportAllRecords()
                    true
                }
                R.id.action_batch_manage -> {
                    enterSelectionMode()
                    true
                }
                R.id.action_select_all -> {
                    adapter.toggleSelectAll()
                    true
                }
                else -> false
            }
        }
    }

    private fun loadHistory(showLoading: Boolean = false) {
        // 仅在用户主动刷新时展示加载动画并隐藏列表。
        if (showLoading) {
            binding.loadingView.visibility = View.VISIBLE
            binding.historyRecyclerView.visibility = View.GONE
            binding.emptyState.visibility = View.GONE
        }
        lifecycleScope.launch {
            val startTime = System.currentTimeMillis()
            val scanResults = db.scanResultDao().getAll()

            // 同步保存到私有目录
            try {
                jsonFileManager.saveAllScanResultsToPrivateDir(scanResults)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // 强制最小加载时长，让过渡更平滑，避免加载过快造成闪烁
            if (showLoading) {
                val elapsed = System.currentTimeMillis() - startTime
                if (elapsed < MIN_LOADING_DURATION_MS) {
                    delay((MIN_LOADING_DURATION_MS - elapsed).milliseconds)
                }
            }

            val b = _binding ?: return@launch
            if (!isAdded) return@launch
            adapter.updateData(scanResults)
            if (isInSelectionMode) {
                if (scanResults.isEmpty()) {
                    exitSelectionMode()
                } else {
                    updateSelectionUi()
                }
            }

            if (showLoading) {
                b.loadingView.visibility = View.GONE
            }
            b.historyRecyclerView.visibility = View.VISIBLE
            b.emptyState.visibility = if (scanResults.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun enterSelectionMode() {
        if (adapter.itemCount == 0) {
            Toast.makeText(requireContext(), getString(R.string.history_batch_empty), Toast.LENGTH_SHORT).show()
            return
        }
        isInSelectionMode = true
        selectionBackCallback.isEnabled = true
        adapter.enterSelectionMode()
        binding.toolbar.menu.clear()
        binding.toolbar.inflateMenu(R.menu.history_selection_menu)
        binding.toolbar.setNavigationIcon(R.drawable.ic_close)
        binding.toolbar.setNavigationOnClickListener { exitSelectionMode() }
        binding.selectionActionBar.visibility = View.VISIBLE
        binding.historyRecyclerView.setPadding(
            binding.historyRecyclerView.paddingLeft,
            binding.historyRecyclerView.paddingTop,
            binding.historyRecyclerView.paddingRight,
            selectionListBottomPadding
        )
        updateSelectionUi()
    }

    private fun exitSelectionMode() {
        if (!isInSelectionMode) return
        isInSelectionMode = false
        selectionBackCallback.isEnabled = false
        adapter.exitSelectionMode()
        binding.toolbar.menu.clear()
        binding.toolbar.inflateMenu(R.menu.history_menu)
        binding.toolbar.title = getString(R.string.title_history)
        binding.toolbar.setNavigationIcon(R.drawable.ic_history)
        binding.toolbar.setNavigationOnClickListener(null)
        binding.selectionActionBar.visibility = View.GONE
        binding.historyRecyclerView.setPadding(
            binding.historyRecyclerView.paddingLeft,
            binding.historyRecyclerView.paddingTop,
            binding.historyRecyclerView.paddingRight,
            normalListBottomPadding
        )
    }

    private fun updateSelectionUi() {
        val count = adapter.getSelectedCount()
        binding.toolbar.title = getString(R.string.history_batch_selected_count, count)
        binding.toolbar.menu.findItem(R.id.action_select_all)?.title = getString(
            if (adapter.isAllSelected()) R.string.history_batch_deselect_all else R.string.history_batch_select_all
        )
        binding.btnBatchDelete.isEnabled = count > 0
        binding.btnBatchExport.isEnabled = count > 0
    }

    private fun confirmBatchDelete() {
        val selected = adapter.getSelectedResults()
        if (selected.isEmpty()) return
        MaterialAlertDialogBuilder(requireContext(), R.style.Theme_CodeScan_Dialog)
            .setTitle(getString(R.string.history_batch_delete_title))
            .setMessage(getString(R.string.history_batch_delete_message, selected.size))
            .setPositiveButton(getString(R.string.button_confirm)) { dialog, _ ->
                lifecycleScope.launch {
                    db.scanResultDao().deleteSelected(selected)
                    exitSelectionMode()
                    loadHistory()
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.history_batch_deleted, selected.size),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                dialog.dismiss()
            }
            .setNegativeButton(getString(R.string.button_cancel)) { dialog, _ ->
                dialog.dismiss()
            }
            .setBackgroundInsetStart(32)
            .setBackgroundInsetEnd(32)
            .show()
    }

    private fun exportSelectedRecords() {
        val selected = adapter.getSelectedResults()
        if (selected.isEmpty()) return
        exportRecords(selected)
    }

    private fun showEditDialog(scanResult: ScanResult) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_edit_result, null)
        val contentEditText = dialogView.findViewById<TextInputEditText>(R.id.contentEditText)
        val remarkInputLayout = dialogView.findViewById<TextInputLayout>(R.id.remarkInputLayout)
        val remarkEditText = dialogView.findViewById<TextInputEditText>(R.id.remarkEditText)
        
        contentEditText.setText(scanResult.content)
        remarkEditText.setText(scanResult.remark)
        remarkInputLayout.hint = getString(R.string.hint_remark)

        MaterialAlertDialogBuilder(requireContext(), R.style.Theme_CodeScan_Dialog)
            .setTitle(getString(R.string.dialog_title_edit_result))
            .setView(dialogView)
            .setPositiveButton(getString(R.string.button_save)) { dialog, _ ->
                val newContent = contentEditText.text.toString()
                val newRemark = remarkEditText.text.toString()
                lifecycleScope.launch {
                    val updatedScanResult = scanResult.copy(content = newContent, remark = newRemark)
                    db.scanResultDao().update(updatedScanResult)
                    
                    // 同时保存到私有目录
                    try {
                        jsonFileManager.saveScanResultToPrivateDir(updatedScanResult)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                    
                    loadHistory()
                }
                dialog.dismiss()
            }
            .setNegativeButton(getString(R.string.button_cancel)) { dialog, _ ->
                dialog.dismiss()
            }
            .setBackgroundInsetStart(32)
            .setBackgroundInsetEnd(32)
            .show()
    }

    private fun deleteScanResult(scanResult: ScanResult) {
        // 添加确认对话框
        MaterialAlertDialogBuilder(requireContext(), R.style.Theme_CodeScan_Dialog)
            .setTitle(getString(R.string.confirm_delete_title))
            .setMessage(getString(R.string.confirm_delete_message))
            .setPositiveButton(getString(R.string.button_confirm)) { dialog, _ ->
                lifecycleScope.launch {
                    db.scanResultDao().delete(scanResult)
                    
                    // 同步更新私有目录
                    loadHistory()
                }
                dialog.dismiss()
            }
            .setNegativeButton(getString(R.string.button_cancel)) { dialog, _ ->
                dialog.dismiss()
            }
            .setBackgroundInsetStart(32)
            .setBackgroundInsetEnd(32)
            .show()
    }

    private fun navigateToExport(scanResult: ScanResult) {
        val exportFragment = ExportFragment().apply {
            arguments = Bundle().apply {
                putString("content_to_export", scanResult.content)
            }
        }

        (activity as? MainActivity)?.navigateToTab(R.id.navigation_export)

        parentFragmentManager.beginTransaction()
            .replace(R.id.fragment_container, exportFragment)
            .commit()
    }
    
    private fun showClearAllDialog() {
        // 第一级确认
        MaterialAlertDialogBuilder(requireContext(), R.style.Theme_CodeScan_Dialog)
            .setTitle(getString(R.string.history_clear_all_title))
            .setMessage(getString(R.string.history_clear_all_message))
            .setPositiveButton(getString(R.string.button_confirm)) { dialog, _ ->
                dialog.dismiss()
                // 显示第二级确认
                showSecondConfirmDialog()
            }
            .setNegativeButton(getString(R.string.button_cancel)) { dialog, _ ->
                dialog.dismiss()
            }
            .setBackgroundInsetStart(32)
            .setBackgroundInsetEnd(32)
            .show()
    }
    
    private fun showSecondConfirmDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_edit_result, null)
        val remarkInputLayout = dialogView.findViewById<TextInputLayout>(R.id.remarkInputLayout)
        val remarkEditText = dialogView.findViewById<TextInputEditText>(R.id.remarkEditText)
        
        // 隐藏内容输入框
        dialogView.findViewById<TextInputLayout>(R.id.contentInputLayout).visibility = View.GONE
        
        // 设置提示
        remarkInputLayout.hint = getString(R.string.history_clear_confirmation_hint)
        remarkEditText.setText("")
        
        MaterialAlertDialogBuilder(requireContext(), R.style.Theme_CodeScan_Dialog)
            .setTitle(getString(R.string.history_final_confirmation_title))
            .setMessage(getString(R.string.history_final_confirmation_message))
            .setView(dialogView)
            .setPositiveButton(getString(R.string.button_confirm)) { dialog, _ ->
                val input = remarkEditText.text.toString().trim()
                if (input == "clear") {
                    lifecycleScope.launch {
                        db.scanResultDao().deleteAll()
                        
                        // 同步更新私有目录
                        loadHistory()
                        Toast.makeText(requireContext(), getString(R.string.history_cleared_success), Toast.LENGTH_SHORT).show()
                    }
                    dialog.dismiss()
                } else {
                    Toast.makeText(requireContext(), getString(R.string.history_clear_cancelled), Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }
            }
            .setNegativeButton(getString(R.string.button_cancel)) { dialog, _ ->
                dialog.dismiss()
            }
            .setBackgroundInsetStart(32)
            .setBackgroundInsetEnd(32)
            .show()
    }
    
    private fun exportAllRecords() {
        lifecycleScope.launch(Dispatchers.IO) {
            val scanResults = db.scanResultDao().getAll()
            withContext(Dispatchers.Main) {
                exportRecords(scanResults)
            }
        }
    }

    private fun exportRecords(scanResults: List<ScanResult>) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (scanResults.isEmpty()) {
                    launch(Dispatchers.Main) {
                        Toast.makeText(requireContext(), getString(R.string.history_no_records_to_export), Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                
                val json = convertToJson(scanResults)
                
                if (FileManagerHelper.isFileManagerInstalled(requireContext())) {
                    // FileManager 已安装：写缓存文件 → ACTION_SEND 发送
                    val dir = File(requireContext().cacheDir, "shared")
                    if (!dir.exists()) dir.mkdirs()
                    val exportFile = File(dir, jsonFileManager.getExportFileName())
                    exportFile.writeText(json, Charsets.UTF_8)
                    
                    launch(Dispatchers.Main) {
                        val intent = FileManagerHelper.buildShareExportIntent(
                            requireContext(), exportFile, "application/json"
                        )
                        exportToFileManagerLauncher.launch(intent)
                    }
                } else {
                    // FileManager 未安装：SAF 回退
                    pendingExportJson = json
                    launch(Dispatchers.Main) {
                        safExportLauncher.launch(jsonFileManager.getExportFileName())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                launch(Dispatchers.Main) {
                    Toast.makeText(requireContext(), getString(R.string.history_export_failed, e.message), Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    
    private fun convertToJson(scanResults: List<ScanResult>): String {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val jsonArray = JSONArray()
        
        // 获取当前语言的 JSON 键名
        val keyData = getString(R.string.json_key_data)
        val keyType = getString(R.string.json_key_type)
        val keyRemark = getString(R.string.json_key_remark)
        val keyTime = getString(R.string.json_key_time)
        
        scanResults.forEach { scanResult ->
            val jsonObject = JSONObject().apply {
                put(keyData, scanResult.content)
                put(keyType, scanResult.codeType)
                put(keyRemark, scanResult.remark ?: "")
                put(keyTime, dateFormat.format(Date(scanResult.timestamp)))
            }
            jsonArray.put(jsonObject)
        }
        
        return jsonArray.toString(2)
    }
    
    /**
     * 将暂存的 JSON 数据写入 SAF 用户选择的文件 URI
     */
    private fun writeJsonToUri(uri: Uri) {
        val json = pendingExportJson
        pendingExportJson = null
        
        if (json == null) {
            Toast.makeText(requireContext(), getString(R.string.history_export_failed, getString(R.string.export_data_empty)), Toast.LENGTH_SHORT).show()
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                requireContext().contentResolver.openOutputStream(uri)?.use { outputStream ->
                    outputStream.write(json.toByteArray(Charsets.UTF_8))
                }
                
                launch(Dispatchers.Main) {
                    Toast.makeText(requireContext(), getString(R.string.export_success), Toast.LENGTH_SHORT).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                launch(Dispatchers.Main) {
                    Toast.makeText(requireContext(), getString(R.string.history_export_failed, e.message), Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    
    private fun importFromJson(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val inputStream = requireContext().contentResolver.openInputStream(uri)
                val reader = BufferedReader(InputStreamReader(inputStream))
                val jsonContent = reader.use { it.readText() }
                
                val jsonArray = JSONArray(jsonContent)
                val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                var successCount = 0
                
                // 获取所有语言的键名映射
                val dataKeys = listOf("数据", "數據", "データ", "Данные", "Data")
                val typeKeys = listOf("类型", "類型", "タイプ", "Тип", "Type")
                val remarkKeys = listOf("备注", "備註", "備考", "Примечание", "Remark")
                val timeKeys = listOf("时间", "時間", "時間", "Время", "Time")
                
                for (i in 0 until jsonArray.length()) {
                    val jsonObject = jsonArray.getJSONObject(i)
                    
                    // 支持多语言格式（中文key）和旧格式（英文key）
                    val content = findJsonValue(jsonObject, dataKeys) ?: 
                                  jsonObject.optString("content", "")
                    
                    val codeType = findJsonValue(jsonObject, typeKeys) ?: 
                                   jsonObject.optString("codeType", "UNKNOWN")
                    
                    val remark = findJsonValue(jsonObject, remarkKeys) ?: 
                                 jsonObject.optString("remark", "")
                    
                    val timeStr = findJsonValue(jsonObject, timeKeys) ?: 
                                  jsonObject.optString("timestamp", "")
                    
                    val timestamp = try {
                        dateFormat.parse(timeStr)?.time ?: System.currentTimeMillis()
                    } catch (_: Exception) {
                        System.currentTimeMillis()
                    }
                    
                    if (content.isNotEmpty()) {
                        val scanResult = ScanResult(
                            content = content,
                            remark = remark.ifEmpty { null },
                            codeType = codeType,
                            timestamp = timestamp
                        )
                        db.scanResultDao().insert(scanResult)
                        
                        // 同步保存到私有目录
                        try {
                            jsonFileManager.saveScanResultToPrivateDir(scanResult)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                        successCount++
                    }
                }
                
                launch(Dispatchers.Main) {
                    Toast.makeText(requireContext(), getString(R.string.history_import_success, successCount), Toast.LENGTH_SHORT).show()
                    loadHistory()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                launch(Dispatchers.Main) {
                    Toast.makeText(requireContext(), getString(R.string.history_import_failed, e.message), Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    
    /**
     * 从 JSONObject 中查找第一个存在的键的值
     */
    private fun findJsonValue(jsonObject: JSONObject, keys: List<String>): String? {
        for (key in keys) {
            if (jsonObject.has(key)) {
                return jsonObject.getString(key)
            }
        }
        return null
    }

    override fun onDestroyView() {
        super.onDestroyView()
        selectionBackCallback.isEnabled = false
        isInSelectionMode = false
        _binding = null
    }

    companion object {
        // 主动刷新时加载动画的最小展示时长，避免快速闪烁
        private const val MIN_LOADING_DURATION_MS = 500L
    }
}
