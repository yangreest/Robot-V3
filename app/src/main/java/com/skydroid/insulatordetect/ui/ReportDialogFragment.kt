package com.skydroid.insulatordetect.ui

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatDialogFragment
import com.skydroid.insulatordetect.R
import com.skydroid.insulatordetect.detect.BadRecord
import com.skydroid.insulatordetect.detect.DetectConfig
import com.skydroid.insulatordetect.report.ReportExporter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 检测报告弹窗（对应 HTML openReport/#rptMask）：
 * 统计格 + 异常片明细 + Word/PDF 导出
 */
class ReportDialogFragment : AppCompatDialogFragment() {

    /** 由宿主 Activity 注入的回调（提供打开弹窗时的实时统计） */
    interface Provider {
        fun reportSubtitle(): String
        fun reportTotal(): Int
        fun reportOk(): Int
        fun reportBadCount(): Int
        fun reportBadList(): List<BadRecord>
        fun reportConfig(): DetectConfig

        /** 导出报告：宿主负责取样、生成并保存，完成后调用 [setExporting] 复位 */
        fun onExportReport(format: ReportExporter.Format)
    }

    /** 导出进行中标志：防止重复点击触发并发生成 */
    private var exporting = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        return Dialog(requireContext(), R.style.Theme_DetectDialog)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.dialog_report, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.setCanceledOnTouchOutside(true)
        val provider = activity as? Provider ?: return

        val cfg = provider.reportConfig()
        val total = provider.reportTotal()
        val ok = provider.reportOk()
        val bad = provider.reportBadCount()
        view.findViewById<TextView>(R.id.rTotal).text = total.toString()
        view.findViewById<TextView>(R.id.rOk).text = ok.toString()
        view.findViewById<TextView>(R.id.rBad).text = bad.toString()
        view.findViewById<TextView>(R.id.rRate).text =
            if (total > 0) String.format(Locale.CHINA, "%.2f%%", bad * 100.0 / total) else "0.0%"
        view.findViewById<TextView>(R.id.rTh).text = "${cfg.th}MΩ"
        view.findViewById<TextView>(R.id.tvRptSub).text = provider.reportSubtitle()

        // 异常片明细（对应 .rpt-list）
        val list = view.findViewById<ViewGroup>(R.id.rptList)
        list.removeAllViews()
        val badList = provider.reportBadList()
        if (badList.isEmpty()) {
            val row = TextView(requireContext()).apply {
                text = "暂无异常记录"
                textSize = 13f
                setTextColor(0xFF9FB3A8.toInt())
                setPadding(0, 24, 0, 24)
                gravity = android.view.Gravity.CENTER
            }
            list.addView(row, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        } else {
            badList.forEach { record ->
                val row = LayoutInflater.from(requireContext())
                    .inflate(R.layout.item_report_bad, list, false)
                row.findViewById<TextView>(R.id.tvName).text = record.name
                row.findViewById<TextView>(R.id.tvValue).text = "异常 ${record.value} MΩ"
                list.addView(row)
            }
        }

        val btnWord = view.findViewById<View>(R.id.btnExpWord)
        val btnPdf = view.findViewById<View>(R.id.btnExpPdf)
        btnWord.setOnClickListener { requestExport(provider, ReportExporter.Format.DOCX) }
        btnPdf.setOnClickListener { requestExport(provider, ReportExporter.Format.PDF) }
        view.findViewById<View>(R.id.btnCloseRpt).setOnClickListener { dismiss() }
    }

    /** 触发导出：导出中直接忽略重复点击，结果由宿主通过 [setExporting] 回写 */
    private fun requestExport(provider: Provider, format: ReportExporter.Format) {
        if (exporting) return
        provider.onExportReport(format)
    }

    /**
     * 导出状态回写（宿主在开始/结束导出时调用）：
     * busy 时禁用两个导出按钮，message 非空时在按钮下方显示进度文案。
     */
    fun setExporting(busy: Boolean, message: String?) {
        exporting = busy
        val root = view ?: return
        root.findViewById<View>(R.id.btnExpWord)?.apply {
            isEnabled = !busy
            alpha = if (busy) 0.45f else 1f
        }
        root.findViewById<View>(R.id.btnExpPdf)?.apply {
            isEnabled = !busy
            alpha = if (busy) 0.45f else 1f
        }
        root.findViewById<TextView>(R.id.tvExpStatus)?.apply {
            text = message.orEmpty()
            visibility = if (message.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
    }

    override fun onStart() {
        super.onStart()
        // 400×640dp 横屏：宽度取屏宽 78%（上限 480dp），高度自适应且根布局可滚动，
        // 避免原先固定 560dp 宽 + 内容约 500dp 高在 400dp 屏高上被裁切
        val dm = resources.displayMetrics
        val maxWidth = (480 * dm.density).toInt()
        val width = (dm.widthPixels * 0.78f).toInt().coerceAtMost(maxWidth)
        dialog?.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    companion object {
        const val TAG = "ReportDialog"

        /** 报告时间戳（对应 HTML new Date().toLocaleString） */
        fun formatNow(): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date())
    }
}
