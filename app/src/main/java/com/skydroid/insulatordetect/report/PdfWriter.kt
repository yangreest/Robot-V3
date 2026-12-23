package com.skydroid.insulatordetect.report

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import java.io.ByteArrayOutputStream

/**
 * 用系统 [PdfDocument] 逐页绘制 A4 报告，不依赖第三方库。
 *
 * 版面：A4 纵向（595×842pt），页边距 42pt，页脚固定「报告编号 + 页码」；
 * 表格按权重分列、行内自动换行，数据表跨页时自动重绘表头。
 */
internal object PdfWriter {

    // A4 纵向，72dpi 下的点值
    private const val PAGE_W = 595
    private const val PAGE_H = 842
    private const val MARGIN = 42f
    private const val CONTENT_W = PAGE_W - MARGIN * 2
    private const val FOOTER_RESERVE = 26f

    private const val BODY_SIZE = 10.5f
    private const val TITLE_SIZE = 19f
    private const val HEADING_SIZE = 13f
    private const val FOOTER_SIZE = 8.5f
    private const val LINE_FACTOR = 1.45f
    private const val CELL_PAD_H = 4f
    private const val CELL_PAD_V = 3f

    private const val COLOR_BORDER = "#7F7F7F"
    private const val COLOR_HEADER_FILL = "#D9E2F3"
    private const val COLOR_LABEL_FILL = "#F2F2F2"
    private const val COLOR_FOOTER = "#666666"

    /**
     * @param footer 页脚左侧文案（报告编号与生成时间）
     */
    fun write(blocks: List<ReportBlock>, footer: String): ByteArray {
        val pdf = PdfDocument()
        val painter = Painter(pdf, footer)
        painter.startPage()
        blocks.forEach { painter.draw(it) }
        painter.finishPage()
        val out = ByteArrayOutputStream()
        pdf.writeTo(out)
        pdf.close()
        return out.toByteArray()
    }

    /**
     * 逐页绘制器：持有当前页与纵坐标，绘制过程中按需换页。
     */
    private class Painter(private val pdf: PdfDocument, private val footer: String) {

        private var page: PdfDocument.Page? = null
        private var canvas: Canvas? = null
        private var pageNo = 0
        private var y = MARGIN

        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.6f
            color = Color.parseColor(COLOR_BORDER)
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        private val normalTypeface = Typeface.DEFAULT
        private val boldTypeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

        /** 正文可用区域下边界（其下为页脚保留区） */
        private val bottomLimit: Float get() = PAGE_H - MARGIN - FOOTER_RESERVE

        fun startPage() {
            pageNo++
            val info = PdfDocument.PageInfo.Builder(PAGE_W, PAGE_H, pageNo).create()
            val next = pdf.startPage(info)
            page = next
            canvas = next.canvas
            y = MARGIN
        }

        fun finishPage() {
            val current = page ?: return
            drawFooter(current.canvas)
            pdf.finishPage(current)
            page = null
            canvas = null
        }

        fun draw(block: ReportBlock) {
            when (block) {
                is ReportBlock.Title -> drawTitle(block.text)
                is ReportBlock.Heading -> drawHeading(block.text)
                is ReportBlock.Paragraph -> drawParagraph(block.text)
                is ReportBlock.KeyValues -> drawKeyValues(block.rows)
                is ReportBlock.Table -> drawTable(block)
                is ReportBlock.Spacer -> advance(block.height)
                is ReportBlock.Signature -> drawSignature(block.left, block.right)
            }
        }

        // ==================== 文本块 ====================

        private fun drawTitle(value: String) {
            val lineHeight = TITLE_SIZE * LINE_FACTOR
            wrap(value, TITLE_SIZE, bold = true, CONTENT_W).forEach { line ->
                ensure(lineHeight)
                val c = canvas ?: return
                val width = text.measureText(line)
                c.drawText(line, MARGIN + (CONTENT_W - width) / 2f, baseline(y), text)
                y += lineHeight
            }
            y += 4f
            ensure(10f)
            canvas?.drawLine(MARGIN, y, PAGE_W - MARGIN, y, stroke)
            y += 8f
        }

        private fun drawHeading(value: String) {
            y += 8f
            val lineHeight = HEADING_SIZE * LINE_FACTOR
            wrap(value, HEADING_SIZE, bold = true, CONTENT_W).forEach { line ->
                ensure(lineHeight)
                canvas?.drawText(line, MARGIN, baseline(y), text)
                y += lineHeight
            }
            y += 2f
        }

        private fun drawParagraph(value: String) {
            val lineHeight = BODY_SIZE * LINE_FACTOR
            wrap(value, BODY_SIZE, bold = false, CONTENT_W).forEach { line ->
                ensure(lineHeight)
                if (line.isNotEmpty()) canvas?.drawText(line, MARGIN, baseline(y), text)
                y += lineHeight
            }
            y += 3f
        }

        private fun drawSignature(left: String, right: String) {
            val height = BODY_SIZE * 2f
            ensure(height)
            val c = canvas ?: return
            configure(BODY_SIZE, bold = false)
            val base = baseline(y + 4f)
            c.drawText(left, MARGIN, base, text)
            val width = text.measureText(right)
            c.drawText(right, PAGE_W - MARGIN - width, base, text)
            y += height
        }

        private fun advance(height: Float) {
            ensure(height)
            y += height
        }

        // ==================== 表格 ====================

        private fun drawKeyValues(rows: List<Pair<String, String>>) {
            if (rows.isEmpty()) return
            val labelWidth = CONTENT_W * 0.28f
            val widths = listOf(labelWidth, CONTENT_W - labelWidth)
            rows.forEach { (label, value) ->
                drawRow(listOf(label, value), widths, isHeader = false, emphasizeFirst = true)
            }
            y += 4f
        }

        private fun drawTable(table: ReportBlock.Table) {
            val cols = table.header.size
            if (cols == 0) return
            val weights = if (table.weights.size == cols) table.weights else List(cols) { 1f }
            val total = weights.sum().takeIf { it > 0f } ?: cols.toFloat()
            val widths = weights.map { CONTENT_W * it / total }.toMutableList()
            widths[widths.lastIndex] += CONTENT_W - widths.sum()

            drawRow(table.header, widths, isHeader = true)
            table.rows.forEach { row ->
                val cells = List(cols) { index -> row.getOrNull(index).orEmpty() }
                // 换页后重绘表头，保证续表可读
                drawRow(cells, widths, isHeader = false) {
                    drawRow(table.header, widths, isHeader = true)
                }
            }
            y += 4f
        }

        /**
         * 绘制一行：先按列宽折行求行高，放不下则换页（可选重绘表头），再画底纹、边框与文字。
         */
        private fun drawRow(
            cells: List<String>,
            widths: List<Float>,
            isHeader: Boolean,
            emphasizeFirst: Boolean = false,
            onNewPage: (() -> Unit)? = null
        ) {
            val lineHeight = BODY_SIZE * LINE_FACTOR
            val wrapped = cells.mapIndexed { index, value ->
                val bold = isHeader || (emphasizeFirst && index == 0)
                configure(BODY_SIZE, bold)
                wrapLines(value, (widths[index] - CELL_PAD_H * 2f).coerceAtLeast(12f))
            }
            val rowHeight = wrapped.maxOf { it.size } * lineHeight + CELL_PAD_V * 2f

            if (y + rowHeight > bottomLimit) {
                startPage()
                onNewPage?.invoke()
            }
            val c = canvas ?: return
            val top = y

            if (isHeader) {
                fill.color = Color.parseColor(COLOR_HEADER_FILL)
                c.drawRect(MARGIN, top, MARGIN + widths.sum(), top + rowHeight, fill)
            }

            var x = MARGIN
            wrapped.forEachIndexed { index, lines ->
                val cellWidth = widths[index]
                val bold = isHeader || (emphasizeFirst && index == 0)
                if (emphasizeFirst && index == 0) {
                    fill.color = Color.parseColor(COLOR_LABEL_FILL)
                    c.drawRect(x, top, x + cellWidth, top + rowHeight, fill)
                }
                c.drawRect(x, top, x + cellWidth, top + rowHeight, stroke)
                configure(BODY_SIZE, bold)
                lines.forEachIndexed { lineIndex, line ->
                    if (line.isNotEmpty()) {
                        val lineTop = top + CELL_PAD_V + lineIndex * lineHeight
                        c.drawText(line, x + CELL_PAD_H, baseline(lineTop), text)
                    }
                }
                x += cellWidth
            }
            y = top + rowHeight
        }

        // ==================== 绘制辅助 ====================

        /** 剩余空间不足时换页 */
        private fun ensure(height: Float) {
            if (y + height > bottomLimit) startPage()
        }

        private fun configure(size: Float, bold: Boolean) {
            text.textSize = size
            text.typeface = if (bold) boldTypeface else normalTypeface
            text.color = Color.BLACK
        }

        /** 以当前画笔字号为基线，返回行框顶部对应的基线纵坐标 */
        private fun baseline(top: Float): Float = top - text.fontMetrics.ascent

        private fun wrap(value: String, size: Float, bold: Boolean, maxWidth: Float): List<String> {
            configure(size, bold)
            return wrapLines(value, maxWidth)
        }

        /** 按当前画笔逐字符折行（中文无空格，字符级折行即可） */
        private fun wrapLines(value: String, maxWidth: Float): List<String> {
            val lines = mutableListOf<String>()
            value.split('\n').forEach { raw ->
                if (raw.isEmpty()) {
                    lines += ""
                    return@forEach
                }
                val line = StringBuilder()
                raw.forEach { ch ->
                    if (line.isNotEmpty() && text.measureText(line.toString() + ch) > maxWidth) {
                        lines += line.toString()
                        line.setLength(0)
                    }
                    line.append(ch)
                }
                if (line.isNotEmpty()) lines += line.toString()
            }
            if (lines.isEmpty()) lines += ""
            return lines
        }

        private fun drawFooter(c: Canvas) {
            val lineY = PAGE_H - MARGIN - 6f
            c.drawLine(MARGIN, lineY, PAGE_W - MARGIN, lineY, stroke)
            configure(FOOTER_SIZE, bold = false)
            text.color = Color.parseColor(COLOR_FOOTER)
            val baseY = PAGE_H - MARGIN + 6f
            c.drawText(footer, MARGIN, baseY, text)
            val right = "第 $pageNo 页"
            c.drawText(right, PAGE_W - MARGIN - text.measureText(right), baseY, text)
        }
    }
}
