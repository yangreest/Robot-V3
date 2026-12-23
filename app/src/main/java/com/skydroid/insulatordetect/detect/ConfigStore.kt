package com.skydroid.insulatordetect.detect

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.BaseColumns
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import com.google.gson.Gson
import java.io.File

/**
 * 配置持久化：DetectConfig 以 JSON 存到**应用外部的公共目录**，与安装目录解耦，
 * 卸载重装后参数仍然保留。
 *
 * 存储位置：`Documents/InsulatorRobot/config.json`
 * - Android 10 及以上：经 MediaStore.Files 读写（写入自己创建的文件无需权限；
 *   读取卸载前旧安装留下的文件需 READ_EXTERNAL_STORAGE）。
 * - Android 9 及以下：公共 Documents 目录直接文件读写（需 READ/WRITE_EXTERNAL_STORAGE）。
 *
 * 应用内 SharedPreferences 只作为**备份与旧版本迁移来源**（升级安装时参数仍在）：
 * 读取顺序为「外部文件 → 应用内备份 → 默认值」，写入时两边同时落盘。
 * 外部写入失败不影响应用运行，但卸载重装后会丢失参数，[save] 会返回 false 供上层提示。
 */
class ConfigStore(context: Context) {

    private val appContext = context.applicationContext
    private val sp = appContext.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()

    /** 读取配置：外部公共目录优先，缺失时回退应用内备份 */
    fun load(): DetectConfig {
        readExternalRaw()?.let { json ->
            parse(json)?.let { return it }
        }
        return parse(sp.getString(KEY_CONFIG, null)) ?: DetectConfig()
    }

    /**
     * 保存配置：同时写应用内备份与外部公共目录。
     * @return 外部公共目录是否写入成功；false 表示参数仅在应用内，卸载重装后会丢失
     */
    fun save(config: DetectConfig): Boolean {
        val json = gson.toJson(config)
        sp.edit().putString(KEY_CONFIG, json).apply()
        return writeExternal(json)
    }

    /**
     * 旧版本参数只存在应用内：启动时迁移一份到外部公共目录，避免下次卸载时丢失。
     * 外部已有配置或应用内无备份时直接返回。
     */
    fun migrateIfNeeded() {
        if (readExternalRaw() != null) return
        val json = sp.getString(KEY_CONFIG, null) ?: return
        writeExternal(json)
    }

    // ==================== 外部公共目录读写 ====================

    private fun readExternalRaw(): String? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            readFromMediaStore()
        } else {
            readFromFile()
        }
    }.getOrElse { error ->
        Log.w(TAG, "外部配置读取失败: $error")
        null
    }

    private fun writeExternal(json: String): Boolean {
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) {
            Log.w(TAG, "外部存储不可用，配置仅保存在应用内")
            return false
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                writeToMediaStore(json)
            } else {
                writeToFile(json)
            }
            true
        }.getOrElse { error ->
            Log.w(TAG, "外部配置写入失败: $error")
            false
        }
    }

    // ---- Android 10+：MediaStore ----

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun filesUri(): Uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /** 定位外部配置文件；未授权读取时只能看到本安装创建的文件，重装前留下的需 READ 权限 */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun findExternalUri(): Uri? {
        val projection = arrayOf(BaseColumns._ID)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=? " +
                "AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        val args = arrayOf(RELATIVE_DIR, FILE_NAME)
        appContext.contentResolver
            .query(filesUri(), projection, selection, args, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    return ContentUris.withAppendedId(filesUri(), cursor.getLong(0))
                }
            }
        return null
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun readFromMediaStore(): String? {
        val uri = findExternalUri() ?: return null
        return appContext.contentResolver.openInputStream(uri)
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeToMediaStore(json: String) {
        val resolver = appContext.contentResolver
        val bytes = json.toByteArray(Charsets.UTF_8)
        val existing = findExternalUri()
        // "wt" 截断写入，避免覆盖时残留旧内容尾部
        if (existing != null && runCatching { writeTo(resolver, existing, bytes) }.isSuccess) {
            return
        }
        // 旧安装留下的文件不可覆盖时：删除后重建，保证参数仍能落到外部目录
        if (existing != null) {
            runCatching { resolver.delete(existing, null, null) }
                .onFailure { Log.w(TAG, "旧配置文件删除失败: $it") }
        }
        val uri = resolver.insert(
            filesUri(),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, FILE_NAME)
                put(MediaStore.MediaColumns.MIME_TYPE, MIME_TYPE)
                put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DIR)
            }
        ) ?: throw IllegalStateException("外部配置文件创建失败")
        writeTo(resolver, uri, bytes)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeTo(resolver: ContentResolver, uri: Uri, bytes: ByteArray) {
        resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
            ?: throw IllegalStateException("外部配置文件不可写")
    }

    // ---- Android 9 及以下：公共目录文件 ----

    private fun externalFile(): File = File(
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), DIR_NAME),
        FILE_NAME
    )

    private fun readFromFile(): String? {
        val file = externalFile()
        if (!file.exists()) return null
        return file.readText(Charsets.UTF_8)
    }

    private fun writeToFile(json: String) {
        val file = externalFile()
        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("外部配置目录创建失败")
        }
        file.writeText(json, Charsets.UTF_8)
        MediaScannerConnection.scanFile(
            appContext, arrayOf(file.absolutePath), arrayOf(MIME_TYPE), null
        )
    }

    // ==================== 解析 ====================

    private fun parse(json: String?): DetectConfig? {
        if (json.isNullOrBlank()) return null
        return try {
            gson.fromJson(json, DetectConfig::class.java)
        } catch (error: Exception) {
            Log.w(TAG, "配置解析失败: $error")
            null
        }
    }

    companion object {
        private const val TAG = "ConfigStore"
        private const val SP_NAME = "detect_config"
        private const val KEY_CONFIG = "config_json"

        /** 公共目录下的独立参数目录，与报告/媒体同属 InsulatorRobot */
        private const val DIR_NAME = "InsulatorRobot"
        private const val FILE_NAME = "config.json"
        private const val MIME_TYPE = "application/json"

        /** MediaStore 相对路径，必须以 "/" 结尾 */
        private const val RELATIVE_DIR = "Documents/InsulatorRobot/"
    }
}
