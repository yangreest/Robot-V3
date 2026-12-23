package com.skydroid.insulatordetect.report

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File

/**
 * 报告导出统一入口：数据快照 → 内容块 → Word/PDF 字节 → 落地到用户可见目录。
 *
 * Android 10 及以上写入系统「下载/InsulatorRobot」（无需存储权限）；
 * Android 9 及以下写入公共「文档/InsulatorRobot」并触发媒体扫描（需写存储权限，由宿主申请）。
 */
object ReportExporter {

    enum class Format(val ext: String, val mime: String, val label: String) {
        DOCX(
            "docx",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "Word"
        ),
        PDF("pdf", "application/pdf", "PDF")
    }

    /** 导出结果：success 为 false 时 message 直接用于提示 */
    data class Result(val success: Boolean, val message: String)

    private const val DIRECTORY = "InsulatorRobot"

    /** 导出文件名，例：绝缘子零值检测报告_RPT-20261223-101530.docx */
    fun fileName(data: ReportData, format: Format): String =
        "绝缘子零值检测报告_${data.reportNo}.${format.ext}"

    /**
     * 生成并保存报告（需在后台线程调用）。
     * @return 成功时 message 为保存位置，失败时为失败原因
     */
    fun export(context: Context, data: ReportData, format: Format): Result {
        val bytes = try {
            val blocks = ReportComposer.compose(data)
            when (format) {
                Format.DOCX -> DocxWriter.write(blocks)
                Format.PDF -> PdfWriter.write(
                    blocks,
                    "报告编号：${data.reportNo} · 生成时间：${data.generatedAt}"
                )
            }
        } catch (error: Exception) {
            return Result(false, "${format.label} 报告生成失败：${error.message}")
        }

        val name = fileName(data, format)
        return try {
            val location = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveToMediaStore(context, name, format, bytes)
            } else {
                saveToPublicDirectory(context, name, format, bytes)
            }
            Result(true, "${format.label} 报告已保存：$location")
        } catch (error: Exception) {
            Result(false, "${format.label} 报告保存失败：${error.message}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveToMediaStore(
        context: Context,
        name: String,
        format: Format,
        bytes: ByteArray
    ): String {
        val resolver = context.contentResolver
        val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$DIRECTORY"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, format.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("系统下载目录不可写")
        try {
            val output = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("输出流打开失败")
            output.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) <= 0) {
                throw IllegalStateException("保存状态更新失败")
            }
        } catch (error: Exception) {
            resolver.delete(uri, null, null)
            throw error
        }
        return "$relativePath/$name"
    }

    private fun saveToPublicDirectory(
        context: Context,
        name: String,
        format: Format,
        bytes: ByteArray
    ): String {
        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            DIRECTORY
        )
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("文档目录创建失败")
        }
        val target = File(directory, name)
        target.outputStream().use { it.write(bytes) }
        MediaScannerConnection.scanFile(
            context.applicationContext,
            arrayOf(target.absolutePath),
            arrayOf(format.mime),
            null
        )
        return target.absolutePath
    }
}
