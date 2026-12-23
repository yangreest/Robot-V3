package com.skydroid.insulatordetect.report

import com.skydroid.insulatordetect.detect.BadRecord
import com.skydroid.insulatordetect.detect.DetectConfig
import com.skydroid.insulatordetect.detect.Piece
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 报告数据快照：导出前在主线程一次性取样，生成过程中不再受检测状态变化影响。
 */
data class ReportData(
    /** 报告编号，例 RPT-20261223-101530 */
    val reportNo: String,
    /** 报告生成时间 yyyy-MM-dd HH:mm:ss */
    val generatedAt: String,
    val config: DetectConfig,
    /** 全部片位（含未测），用于全量明细表 */
    val pieces: List<Piece>,
    /** 异常片明细 */
    val badList: List<BadRecord>,
    /** 主控固件版本（来自心跳），未连接时为 null */
    val firmware: String?
) {
    /** 应测片数 */
    val total: Int get() = pieces.size

    /** 已出结果片数（合格 + 异常） */
    val done: Int get() = pieces.count { it.state == Piece.STATE_OK || it.state == Piece.STATE_BAD }

    /** 合格片数 */
    val ok: Int get() = pieces.count { it.state == Piece.STATE_OK }

    /** 异常片数 */
    val bad: Int get() = pieces.count { it.state == Piece.STATE_BAD }

    /** 异常率（按应测片数为分母） */
    fun badRateText(): String =
        if (total > 0) String.format(Locale.CHINA, "%.2f%%", bad * 100.0 / total) else "0.00%"

    /** 检测完成率（按应测片数为分母） */
    fun doneRateText(): String =
        if (total > 0) String.format(Locale.CHINA, "%.2f%%", done * 100.0 / total) else "0.00%"

    companion object {
        /** 在主线程取样：配置与片列表均做拷贝，避免生成期间被修改 */
        fun snapshot(
            config: DetectConfig,
            pieces: List<Piece>,
            badList: List<BadRecord>,
            firmware: String?
        ): ReportData {
            val now = Date()
            return ReportData(
                reportNo = "RPT-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(now),
                generatedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(now),
                config = config.copy(),
                pieces = pieces.map { it.copy() },
                badList = badList.toList(),
                firmware = firmware
            )
        }
    }
}

/**
 * 报告内容块：Word 与 PDF 共用同一份结构，保证两种格式内容一致。
 */
sealed class ReportBlock {
    /** 居中大标题 */
    data class Title(val text: String) : ReportBlock()

    /** 小节标题 */
    data class Heading(val text: String) : ReportBlock()

    /** 正文段落（过长时自动换行） */
    data class Paragraph(val text: String) : ReportBlock()

    /** 两列键值表（标签列 + 内容列，无表头） */
    data class KeyValues(val rows: List<Pair<String, String>>) : ReportBlock()

    /** 带表头的数据表；weights 为各列宽度权重 */
    data class Table(
        val header: List<String>,
        val rows: List<List<String>>,
        val weights: List<Float>
    ) : ReportBlock()

    /** 空白间距（单位 pt） */
    data class Spacer(val height: Float) : ReportBlock()

    /** 左右并排的签字栏 */
    data class Signature(val left: String, val right: String) : ReportBlock()
}

/**
 * 报告编排：把数据快照组织成章节结构。
 *
 * 章节：标题 → 一、检测概况 → 二、检测参数 → 三、检测统计 →
 * 四、异常片明细 → 五、全部实测数据 → 六、检测结论 → 七、签字确认 → 备注。
 */
object ReportComposer {

    fun compose(data: ReportData): List<ReportBlock> {
        val cfg = data.config
        val blocks = mutableListOf<ReportBlock>()

        blocks += ReportBlock.Title("瓷绝缘子零值检测报告")
        blocks += ReportBlock.Paragraph("报告编号：${data.reportNo}　　生成时间：${data.generatedAt}")
        blocks += ReportBlock.Spacer(6f)

        // 一、检测概况
        blocks += ReportBlock.Heading("一、检测概况")
        blocks += ReportBlock.KeyValues(
            listOf(
                "线路名称" to cfg.lineName,
                "杆塔编号" to "#${cfg.towerNo}",
                "相别" to cfg.phase,
                "电压等级" to cfg.voltageLevel,
                "串型" to if (cfg.isDual) "双联" else "单联",
                "所在串 / 对侧串" to if (cfg.isDual) "${cfg.side} / ${cfg.oppSide}" else cfg.side,
                "安装位置" to cfg.position,
                "环境条件" to "${cfg.temp}℃ · ${cfg.humi}%RH · 风速 ${cfg.wind}m/s",
                "检测设备" to ("绝缘子零值检测机器人手持终端"
                        + (data.firmware?.let { "（主控固件 $it）" } ?: ""))
            )
        )

        // 二、检测参数
        blocks += ReportBlock.Heading("二、检测参数")
        blocks += ReportBlock.KeyValues(
            listOf(
                "检测方法" to "高压冲击法（冲击电压 ${cfg.kv}kV）",
                "劣化判定阈值" to "${cfg.th} MΩ",
                "判定规则" to "实测阻值 < 阈值 判为劣化（异常）",
                "检测模式" to if (cfg.isManual) "手动" else "自动",
                "行走速度档" to motorSpeedName(cfg.motor),
                "每联片数" to "${cfg.count} 片"
            )
        )

        // 三、检测统计
        blocks += ReportBlock.Heading("三、检测统计")
        blocks += ReportBlock.KeyValues(
            listOf(
                "应测片数" to "${data.total} 片",
                "已测片数" to "${data.done} 片（完成率 ${data.doneRateText()}）",
                "合格片数" to "${data.ok} 片",
                "异常片数" to "${data.bad} 片",
                "异常率" to data.badRateText()
            )
        )

        // 四、异常片明细
        blocks += ReportBlock.Heading("四、异常片明细")
        if (data.badList.isEmpty()) {
            blocks += ReportBlock.Paragraph("本次检测未发现劣化绝缘子。")
        } else {
            blocks += ReportBlock.Table(
                header = listOf("序号", "片位", "实测阻值(MΩ)", "阈值(MΩ)", "判定"),
                rows = data.badList.mapIndexed { i, record ->
                    listOf((i + 1).toString(), record.name, record.value.toString(),
                        cfg.th.toString(), "劣化")
                },
                weights = listOf(1f, 3f, 2f, 2f, 1.5f)
            )
        }

        // 五、全部实测数据
        blocks += ReportBlock.Heading("五、全部实测数据")
        blocks += ReportBlock.Table(
            header = listOf("序号", "片位", "实测阻值(MΩ)", "结论"),
            rows = data.pieces.mapIndexed { i, piece ->
                listOf(
                    (i + 1).toString(),
                    piecePosition(cfg, piece),
                    piece.value?.toString() ?: "—",
                    stateText(piece.state)
                )
            },
            weights = listOf(1f, 3f, 2f, 1.5f)
        )

        // 六、检测结论
        blocks += ReportBlock.Heading("六、检测结论")
        blocks += ReportBlock.Paragraph(conclusion(data))

        // 七、签字确认
        blocks += ReportBlock.Heading("七、签字确认")
        blocks += ReportBlock.Signature("检测人：____________", "审核人：____________")
        blocks += ReportBlock.Paragraph("日期：______ 年 ____ 月 ____ 日")
        blocks += ReportBlock.Spacer(8f)

        // 备注
        blocks += ReportBlock.Paragraph(
            "注：1. 本报告阻值由设备实测生成，单位 MΩ；" +
                    "2. 未测片位表示检测中断或尚未执行，不计入合格/异常统计；" +
                    "3. 异常片建议复测确认后按运维规程处理。"
        )
        return blocks
    }

    /** 结论：有异常 → 给出数量与建议；无异常 → 给出合格结论；未测 → 不下结论 */
    private fun conclusion(data: ReportData): String = when {
        data.done == 0 ->
            "本次检测尚未获得有效测量数据，无法给出结论。"
        data.bad > 0 ->
            "本次共检测 ${data.done} 片，发现劣化绝缘子 ${data.bad} 片（异常率 ${data.badRateText()}），" +
                    "明细见第四节。建议对异常片复测确认，并按运维规程安排更换。"
        else ->
            "本次共检测 ${data.done} 片，未发现阻值低于阈值 ${data.config.th} MΩ 的劣化绝缘子。"
    }

    /** 片位显示名（与 DetectionEngine.pieceName 一致，避免与异常明细表名称不一致） */
    private fun piecePosition(cfg: DetectConfig, piece: Piece): String =
        if (cfg.isDual) "第 ${piece.row} 片（${piece.label.firstOrNull() ?: ' '}列）"
        else "第 ${piece.row} 片"

    private fun stateText(state: Int): String = when (state) {
        Piece.STATE_OK -> "合格"
        Piece.STATE_BAD -> "劣化"
        Piece.STATE_MEASURING -> "检测中"
        else -> "未测"
    }

    /** 行走速度档名称（与 R.array.motor_speed_options 顺序一致：0低 1中 2高） */
    private fun motorSpeedName(level: Int): String = when (level.coerceIn(0, 2)) {
        0 -> "低速"
        1 -> "中速"
        else -> "高速"
    }
}
