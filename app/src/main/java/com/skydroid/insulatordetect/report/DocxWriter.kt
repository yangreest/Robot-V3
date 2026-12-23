package com.skydroid.insulatordetect.report

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 手写 OOXML 生成 .docx，不依赖 Apache POI 等第三方库（离线可编译、APK 体积零增长）。
 *
 * 产物结构：[Content_Types].xml + _rels/.rels + word/document.xml + word/styles.xml，
 * 页面为 A4 纵向、上下左右 2cm 边距，正文 10.5pt（宋体 / Times New Roman）。
 */
internal object DocxWriter {

    // A4 纵向：210×297mm ≈ 11906×16838 twips（1 twip = 1/20 pt）
    private const val PAGE_W = 11906
    private const val PAGE_H = 16838
    private const val MARGIN = 1134
    private const val CONTENT_W = PAGE_W - MARGIN * 2

    /** 字号以半磅为单位：21 = 10.5pt */
    private const val BODY_SZ = 21
    private const val TITLE_SZ = 40
    private const val HEADING_SZ = 28

    private const val HEADER_FILL = "D9E2F3"
    private const val LABEL_FILL = "F2F2F2"
    private const val BORDER_COLOR = "808080"

    fun write(blocks: List<ReportBlock>): ByteArray {
        val body = StringBuilder()
        blocks.forEach { body.append(render(it)) }
        val document = DOCUMENT_HEAD + body + sectionProperties() + "</w:body></w:document>"

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            // [Content_Types].xml 必须最先写入，部分解析器依赖该顺序
            putEntry(zip, "[Content_Types].xml", CONTENT_TYPES)
            putEntry(zip, "_rels/.rels", ROOT_RELS)
            putEntry(zip, "word/_rels/document.xml.rels", DOCUMENT_RELS)
            putEntry(zip, "word/styles.xml", STYLES)
            putEntry(zip, "word/document.xml", document)
        }
        return out.toByteArray()
    }

    private fun putEntry(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    // ==================== 内容块渲染 ====================

    private fun render(block: ReportBlock): String = when (block) {
        is ReportBlock.Title ->
            paragraph(block.text, TITLE_SZ, bold = true, align = "center", spaceAfter = 120)
        is ReportBlock.Heading ->
            paragraph(block.text, HEADING_SZ, bold = true, spaceBefore = 200, spaceAfter = 80)
        is ReportBlock.Paragraph ->
            paragraph(block.text, BODY_SZ, spaceAfter = 60)
        is ReportBlock.KeyValues -> keyValueTable(block.rows)
        is ReportBlock.Table -> dataTable(block)
        is ReportBlock.Spacer ->
            paragraph("", BODY_SZ, spaceAfter = (block.height * 20f).toInt())
        is ReportBlock.Signature -> signatureTable(block.left, block.right)
    }

    // ==================== 表格 ====================

    /** 两列键值表：标签列加粗并带底纹 */
    private fun keyValueTable(rows: List<Pair<String, String>>): String {
        if (rows.isEmpty()) return ""
        val labelW = (CONTENT_W * 0.28f).toInt()
        val valueW = CONTENT_W - labelW
        val sb = StringBuilder(tablePr(bordered = true))
        sb.append("<w:tblGrid><w:gridCol w:w=\"").append(labelW)
            .append("\"/><w:gridCol w:w=\"").append(valueW).append("\"/></w:tblGrid>")
        rows.forEach { (label, value) ->
            sb.append("<w:tr>")
            sb.append(cell(label, labelW, bold = true, fill = LABEL_FILL))
            sb.append(cell(value, valueW))
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl>")
        // 表格后补一个空段落，避免与下一个块贴死
        sb.append(paragraph("", BODY_SZ))
        return sb.toString()
    }

    /** 带表头的数据表：表头行跨页重复 */
    private fun dataTable(table: ReportBlock.Table): String {
        val cols = table.header.size
        if (cols == 0) return ""
        val widths = columnWidths(cols, table.weights)
        val sb = StringBuilder(tablePr(bordered = true))
        sb.append("<w:tblGrid>")
        widths.forEach { sb.append("<w:gridCol w:w=\"").append(it).append("\"/>") }
        sb.append("</w:tblGrid>")
        sb.append("<w:tr><w:trPr><w:tblHeader/></w:trPr>")
        table.header.forEachIndexed { i, title ->
            sb.append(cell(title, widths[i], bold = true, fill = HEADER_FILL, align = "center"))
        }
        sb.append("</w:tr>")
        table.rows.forEach { row ->
            sb.append("<w:tr>")
            for (i in 0 until cols) {
                sb.append(cell(row.getOrNull(i).orEmpty(), widths[i]))
            }
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl>")
        sb.append(paragraph("", BODY_SZ))
        return sb.toString()
    }

    /** 签字栏：无边框两列，左检测人右审核人 */
    private fun signatureTable(left: String, right: String): String {
        val half = CONTENT_W / 2
        val sb = StringBuilder(tablePr(bordered = false))
        sb.append("<w:tblGrid><w:gridCol w:w=\"").append(half)
            .append("\"/><w:gridCol w:w=\"").append(CONTENT_W - half).append("\"/></w:tblGrid>")
        sb.append("<w:tr>")
        sb.append(cell(left, half))
        sb.append(cell(right, CONTENT_W - half, align = "right"))
        sb.append("</w:tr></w:tbl>")
        return sb.toString()
    }

    /** 按权重分配列宽，并把取整误差补到最后一列，保证总宽等于正文宽度 */
    private fun columnWidths(cols: Int, weights: List<Float>): List<Int> {
        val normalized = if (weights.size == cols) weights else List(cols) { 1f }
        val total = normalized.sum().takeIf { it > 0f } ?: cols.toFloat()
        val widths = normalized.map { (CONTENT_W * it / total).toInt() }.toMutableList()
        widths[widths.lastIndex] += CONTENT_W - widths.sum()
        return widths
    }

    private fun tablePr(bordered: Boolean): String {
        val sb = StringBuilder("<w:tbl><w:tblPr>")
        sb.append("<w:tblW w:w=\"").append(CONTENT_W).append("\" w:type=\"dxa\"/>")
        sb.append("<w:tblBorders>")
        listOf("top", "left", "bottom", "right", "insideH", "insideV").forEach { edge ->
            if (bordered) {
                sb.append("<w:").append(edge)
                    .append(" w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"")
                    .append(BORDER_COLOR).append("\"/>")
            } else {
                sb.append("<w:").append(edge)
                    .append(" w:val=\"none\" w:sz=\"0\" w:space=\"0\" w:color=\"auto\"/>")
            }
        }
        sb.append("</w:tblBorders>")
        sb.append("<w:tblLayout w:type=\"fixed\"/>")
        sb.append("<w:tblCellMar>")
            .append("<w:top w:w=\"60\" w:type=\"dxa\"/><w:left w:w=\"108\" w:type=\"dxa\"/>")
            .append("<w:bottom w:w=\"60\" w:type=\"dxa\"/><w:right w:w=\"108\" w:type=\"dxa\"/>")
            .append("</w:tblCellMar>")
        sb.append("</w:tblPr>")
        return sb.toString()
    }

    private fun cell(
        text: String,
        width: Int,
        bold: Boolean = false,
        fill: String? = null,
        align: String? = null
    ): String {
        val tcPr = StringBuilder("<w:tcPr><w:tcW w:w=\"").append(width).append("\" w:type=\"dxa\"/>")
        if (fill != null) {
            tcPr.append("<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"").append(fill).append("\"/>")
        }
        tcPr.append("<w:vAlign w:val=\"center\"/></w:tcPr>")
        // w:tc 内必须至少包含一个段落
        return "<w:tc>" + tcPr + paragraph(text, BODY_SZ, bold, align) + "</w:tc>"
    }

    // ==================== 段落与文本 ====================

    private fun paragraph(
        text: String,
        sizeHalfPt: Int,
        bold: Boolean = false,
        align: String? = null,
        spaceBefore: Int = 0,
        spaceAfter: Int = 0
    ): String {
        val pPr = StringBuilder("<w:pPr>")
        pPr.append("<w:spacing w:before=\"").append(spaceBefore)
            .append("\" w:after=\"").append(spaceAfter)
            .append("\" w:line=\"276\" w:lineRule=\"auto\"/>")
        if (align != null) pPr.append("<w:jc w:val=\"").append(align).append("\"/>")
        pPr.append("</w:pPr>")
        return "<w:p>" + pPr + runs(text, sizeHalfPt, bold) + "</w:p>"
    }

    /** 文本按换行拆成多个 run，行间插入 <w:br/> */
    private fun runs(text: String, sizeHalfPt: Int, bold: Boolean): String {
        val rPr = runProps(sizeHalfPt, bold)
        val sb = StringBuilder()
        text.split('\n').forEachIndexed { index, part ->
            if (index > 0) sb.append("<w:r>").append(rPr).append("<w:br/></w:r>")
            if (part.isNotEmpty()) {
                sb.append("<w:r>").append(rPr)
                    .append("<w:t xml:space=\"preserve\">").append(escape(part)).append("</w:t></w:r>")
            }
        }
        return sb.toString()
    }

    private fun runProps(sizeHalfPt: Int, bold: Boolean): String {
        val sb = StringBuilder("<w:rPr>")
        sb.append("<w:rFonts w:ascii=\"Times New Roman\" w:hAnsi=\"Times New Roman\" w:eastAsia=\"宋体\"/>")
        if (bold) sb.append("<w:b/><w:bCs/>")
        sb.append("<w:sz w:val=\"").append(sizeHalfPt).append("\"/>")
        sb.append("<w:szCs w:val=\"").append(sizeHalfPt).append("\"/>")
        sb.append("</w:rPr>")
        return sb.toString()
    }

    private fun escape(text: String): String {
        val sb = StringBuilder(text.length)
        text.forEach { ch ->
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> if (ch.code >= 0x20 || ch == '\t') sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun sectionProperties(): String =
        "<w:sectPr><w:pgSz w:w=\"$PAGE_W\" w:h=\"$PAGE_H\"/>" +
                "<w:pgMar w:top=\"$MARGIN\" w:right=\"$MARGIN\" w:bottom=\"$MARGIN\" w:left=\"$MARGIN\" " +
                "w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/></w:sectPr>"

    // ==================== 固定部件 ====================

    private const val DOCUMENT_HEAD =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
                "<w:body>"

    private const val CONTENT_TYPES =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                "<Default Extension=\"rels\" " +
                "ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
                "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-" +
                "officedocument.wordprocessingml.document.main+xml\"/>" +
                "<Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-" +
                "officedocument.wordprocessingml.styles+xml\"/>" +
                "</Types>"

    private const val ROOT_RELS =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/" +
                "relationships/officeDocument\" Target=\"word/document.xml\"/>" +
                "</Relationships>"

    private const val DOCUMENT_RELS =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/" +
                "relationships/styles\" Target=\"styles.xml\"/>" +
                "</Relationships>"

    private val STYLES =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<w:styles xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
                "<w:docDefaults><w:rPrDefault><w:rPr>" +
                "<w:rFonts w:ascii=\"Times New Roman\" w:hAnsi=\"Times New Roman\" w:eastAsia=\"宋体\"/>" +
                "<w:sz w:val=\"$BODY_SZ\"/><w:szCs w:val=\"$BODY_SZ\"/>" +
                "<w:lang w:val=\"en-US\" w:eastAsia=\"zh-CN\"/>" +
                "</w:rPr></w:rPrDefault>" +
                "<w:pPrDefault><w:pPr>" +
                "<w:spacing w:after=\"0\" w:line=\"240\" w:lineRule=\"auto\"/>" +
                "</w:pPr></w:pPrDefault></w:docDefaults>" +
                "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\">" +
                "<w:name w:val=\"Normal\"/><w:qFormat/></w:style>" +
                "</w:styles>"
}
