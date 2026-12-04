package com.skydroid.insulatordetect.ui

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.skydroid.insulatordetect.R
import com.skydroid.insulatordetect.util.DpUtils

/**
 * 临时检测流程浮窗：按步骤列表实时显示当前检测执行进度。
 * 手动/自动两套步骤模板，步骤状态由引擎 FlowListener 与界面协议钩子驱动：
 * 等待（灰）→ 进行中（琥珀）→ 完成（绿）/ 失败（红）。
 * 浮窗默认隐藏，由顶栏"流程"按钮开关；隐藏时仍接收状态更新，打开即见当前进度。
 */
class FlowPanel(private val root: View) {

    enum class State { PENDING, RUNNING, DONE, FAILED }

    private val container: LinearLayout = root.findViewById(R.id.flowSteps)
    private val tvPiece: TextView = root.findViewById(R.id.tvFlowPiece)
    private val rows = LinkedHashMap<String, StepRow>()

    private class StepRow(
        val symbol: TextView,
        val name: TextView,
        val detail: TextView,
        var state: State
    )

    val isVisible: Boolean get() = root.visibility == View.VISIBLE

    fun toggle() {
        root.visibility = if (isVisible) View.GONE else View.VISIBLE
    }

    fun hide() {
        root.visibility = View.GONE
    }

    /** 重建步骤列表（开始检测 / 自动模式推进到新片时调用） */
    fun begin(manual: Boolean, pieceLabel: String) {
        tvPiece.text = (if (manual) "手动" else "自动") + " · " + pieceLabel
        rebuild(if (manual) MANUAL_STEPS else AUTO_STEPS)
    }

    /** 独立自动行走流程（手柄摇杆回中触发，非检测驱动） */
    fun beginWalk() {
        tvPiece.text = "自动行走"
        rebuild(WALK_STEPS)
    }

    private fun rebuild(steps: List<Pair<String, String>>) {
        container.removeAllViews()
        rows.clear()
        steps.forEach { (id, name) ->
            val row = buildRow(name)
            container.addView(row.first)
            rows[id] = StepRow(row.second, row.third, row.fourth, State.PENDING)
        }
        mark(START, State.RUNNING)
    }

    /** 更新步骤状态与明细；非 START 步骤激活时自动将 START 置为完成 */
    fun mark(id: String, state: State, detail: String? = null) {
        if (id != START) {
            rows[START]?.let {
                if (it.state == State.PENDING || it.state == State.RUNNING) {
                    apply(it, State.DONE, null)
                }
            }
        }
        val row = rows[id] ?: return
        apply(row, state, detail)
    }

    /** 停止：进行中的步骤置为失败并标注原因，其余保持 */
    fun stop(reason: String) {
        rows.values.forEach {
            if (it.state == State.RUNNING) apply(it, State.FAILED, reason)
        }
    }

    /** 整串完成：所有未完成步骤置为完成 */
    fun complete() {
        rows.values.forEach {
            if (it.state != State.DONE) apply(it, State.DONE, null)
        }
    }

    private fun apply(row: StepRow, state: State, detail: String?) {
        row.state = state
        val (symbol, color) = when (state) {
            State.PENDING -> "○" to 0xFF6B7A85.toInt()
            State.RUNNING -> "●" to 0xFFFFB340.toInt()
            State.DONE -> "✓" to 0xFF3DDC84.toInt()
            State.FAILED -> "✗" to 0xFFFF3B30.toInt()
        }
        row.symbol.text = symbol
        row.symbol.setTextColor(color)
        row.name.setTextColor(if (state == State.PENDING) 0xFF9FB3A8.toInt() else 0xFFE6EDF3.toInt())
        if (detail != null) {
            row.detail.text = detail
            row.detail.visibility = View.VISIBLE
        }
    }

    /** 步骤行：状态符号 + 步骤名 + 明细（动态生成，免 item 布局） */
    private fun buildRow(name: String): Quadruple<View, TextView, TextView, TextView> {
        val ctx = root.context
        val line = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, DpUtils.dp2px(ctx, 3f), 0, DpUtils.dp2px(ctx, 3f))
        }
        val symbol = TextView(ctx).apply {
            textSize = 11f
            text = "○"
            setTextColor(0xFF6B7A85.toInt())
        }
        val nameView = TextView(ctx).apply {
            textSize = 11f
            text = name
            setTextColor(0xFF9FB3A8.toInt())
            setPadding(DpUtils.dp2px(ctx, 6f), 0, 0, 0)
        }
        val detail = TextView(ctx).apply {
            textSize = 9.5f
            setTextColor(0xFF9FB3A8.toInt())
            gravity = Gravity.END
            visibility = View.GONE
            setPadding(DpUtils.dp2px(ctx, 4f), 0, 0, 0)
        }
        line.addView(symbol, LinearLayout.LayoutParams(
            DpUtils.dp2px(ctx, 14f), LinearLayout.LayoutParams.WRAP_CONTENT))
        line.addView(nameView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        line.addView(detail, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return Quadruple(line, symbol, nameView, detail)
    }

    /** 四元组（步骤行视图与三个文本控件） */
    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        // 步骤 ID（引擎 FlowListener 与界面钩子共用）
        const val START = "start"
        const val WALK_CFG = "walkCfg"
        const val WALK = "walk"
        const val WALK_ARRIVE = "walkArrive"
        const val PROBE_MOVE = "probeMove"
        const val PROBE_ARRIVE = "probeArrive"
        const val MEASURE = "measure"
        const val DATA = "data"
        const val JUDGE = "judge"
        const val PROBE_RESET = "probeReset"
        const val NEXT = "next"
        const val WALKING = "walking"
        const val WALK_STOP = "walkStop"

        private val MANUAL_STEPS = listOf(
            START to "触发测量",
            PROBE_MOVE to "探针运动",
            PROBE_ARRIVE to "探针到位（0x1A）",
            MEASURE to "测量（0x11）",
            DATA to "获取数据（0x0F）",
            JUDGE to "判定显示",
            PROBE_RESET to "探针复位"
        )

        private val AUTO_STEPS = listOf(
            START to "开始检测",
            WALK_CFG to "行走配置（0x18）",
            WALK to "自动行走（0x05）",
            WALK_ARRIVE to "行走到位（状态7）",
            PROBE_MOVE to "探针运动",
            PROBE_ARRIVE to "探针到位（0x1A）",
            MEASURE to "测量（0x11）",
            DATA to "获取数据（0x0F）",
            JUDGE to "判定显示",
            PROBE_RESET to "探针复位",
            NEXT to "推进下一片"
        )

        private val WALK_STEPS = listOf(
            START to "触发自动行走",
            WALK_CFG to "行走配置（0x18）",
            WALK to "启动行走（0x05 动作4）",
            WALKING to "行走中（心跳状态）",
            WALK_ARRIVE to "到位（状态7）",
            WALK_STOP to "停止行走"
        )
    }
}