package com.skydroid.insulatordetect.detect

import android.os.Handler
import android.os.Looper
import com.skydroid.insulatordetect.protocol.WHSDControlBoardProtocol
import kotlin.math.roundToInt

/**
 * 检测数据源抽象：由 [RobotDataSource] 发送 0x11 触发检测并等待 0x0F 真实 X 值；
 * 回调 valueMv 为 null 表示测量超时/失败
 */
interface DetectDataSource {
    /**
     * 对指定片发起一次测量，异步回调阻值（MΩ），null 表示未取到有效值
     */
    fun measure(pieceIndex: Int, config: DetectConfig, onResult: (valueMv: Int?) -> Unit)

    /** 取消在途测量（停止检测/销毁时调用） */
    fun cancel()
}

/**
 * 真实数据源：measure 时经 [sender] 下发 0x11 检测开启，
 * 收到机器人 0x0F X 值后由界面调用 [onXValue] 完成回调；超时则回调 null。
 */
class RobotDataSource : DetectDataSource {

    /** 帧发送出口（绑定 RobotLink.send） */
    var sender: ((ByteArray) -> Boolean)? = null

    private val handler = Handler(Looper.getMainLooper())
    private var pending: ((Int?) -> Unit)? = null
    private val timeout = Runnable {
        val cb = pending ?: return@Runnable
        pending = null
        cb(null)
    }

    override fun measure(pieceIndex: Int, config: DetectConfig, onResult: (Int?) -> Unit) {
        pending = onResult
        val sent = sender?.invoke(WHSDControlBoardProtocol.sensorStartDetect(0)) ?: false
        if (!sent) {
            pending = null
            onResult(null)
            return
        }
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, MEASURE_TIMEOUT_MS)
    }

    /** 机器人 0x0F 上报的 X 值（MΩ），完成当前在途测量 */
    fun onXValue(megaOhm: Float) {
        val cb = pending ?: return
        pending = null
        handler.removeCallbacks(timeout)
        cb(megaOhm.roundToInt())
    }

    override fun cancel() {
        pending = null
        handler.removeCallbacks(timeout)
    }

    companion object {
        const val MEASURE_TIMEOUT_MS = 8000L
    }
}

/**
 * 检测状态机：auto 模式逐片推进（可由 [MotionDriver] 先自动行走到位再检测）；
 * manual 模式单片测量；劣化判定 value < th；双联串左右两列按行生成，逐行推进。
 * 每片检测前由 [ProbeDriver] 先把探针运动到测量位（单联固定向内；双联按安装位置与列别），
 * 到位后再发起真实测量，结果返回后探针复位。测量值来自机器人真实 0x0F X 值，不再使用模拟数据。
 */
class DetectionEngine(private var config: DetectConfig) {

    /** 状态徽章（对应 HTML setStatus：idle/run/alarm） */
    enum class Status { IDLE, RUN, ALARM }

    /**
     * 自动模式运动驱动：检测前先把机器人移动到指定片位置，到位后回调 onArrived。
     * 由界面基于自动行走协议（0x18 配置 + 0x05 动作4 + 心跳到位状态）实现。
     */
    interface MotionDriver {
        fun moveToPiece(index: Int, onArrived: () -> Unit)
        fun cancel()
    }

    /**
     * 探针运动驱动：测量前先把探针运动到测量位（inner=true 向内 / false 向外），
     * 收到 0x1A 到位反馈后回调 onResult(true)，超时/未到位回调 false；
     * 测量结束或停止时由 [reset] 下发复位角度指令。由界面基于 0x05 舵机组指令实现。
     */
    interface ProbeDriver {
        fun extend(inner: Boolean, onResult: (arrived: Boolean) -> Unit)
        fun reset()
        fun cancel()
    }

    interface Listener {
        /** 片列表重建（resetPieces/renderList） */
        fun onPiecesReset()

        /** 某些片状态变化，需要局部刷新（携带变化片下标） */
        fun onPiecesChanged(indices: List<Int>)

        /** 当前检测片变化，需要滚动定位 */
        fun onCurrentChanged(index: Int)

        /** 统计刷新：total 总片数, done 已测, ok 合格, bad 异常 */
        fun onStats(total: Int, done: Int, ok: Int, bad: Int)

        fun onStatusChanged(status: Status)

        /** 报警条（对应 HTML alarm()） */
        fun onAlarm(message: String)

        /** 提示（对应 HTML toast()） */
        fun onToast(message: String)

        /** 触发高压冲击曲线（对应 firePulse） */
        fun onPulse(kv: Int)

        /**
         * 测量结束，按实测阻值生成配套高压冲击曲线；
         * valueMohm 为 null 表示测量超时/失败，此时只显示参考波形
         */
        fun onCurveResult(valueMohm: Int?, thresholdMohm: Int)

        /** 探针状态文本与颜色（true 表示伸出·接触琥珀色，false 表示复位绿色） */
        fun onProbeState(extending: Boolean)

        /** 运行状态变化，用于切换开始/停止按钮文案与图标 */
        fun onRunStateChanged(running: Boolean)
    }

    /** 流程步骤事件：供临时流程浮窗按步骤实时显示（状态值见 FlowPanel.State 序号） */
    interface FlowListener {
        fun onFlowStep(step: String, state: Int, detail: String?)
    }

    var listener: Listener? = null

    /** 流程步骤监听（临时流程浮窗） */
    var flowListener: FlowListener? = null
    var dataSource: DetectDataSource = RobotDataSource()

    /** 自动模式运动驱动（null 时不做行走门控，直接检测） */
    var motionDriver: MotionDriver? = null

    /** 探针运动驱动（null 时不做探针门控，直接测量） */
    var probeDriver: ProbeDriver? = null

    /** 探针已伸出未复位标志，避免重复下发复位指令 */
    private var probeExtended = false

    val pieces = mutableListOf<Piece>()
    val badList = mutableListOf<BadRecord>()

    var cur = 0
        private set
    var running = false
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var autoNext: Runnable? = null
    private var alarmReset: Runnable? = null
    /** 测量代次令牌：每次 detectOnce/stopRun 递增，回调中校验以丢弃过期结果 */
    private var measureGen = 0

    /** 重建片列表（对应 HTML resetPieces） */
    fun resetPieces() {
        pieces.clear()
        if (config.isDual) {
            for (i in 1..config.count) {
                pieces.add(Piece(label = "左$i", row = i))
                pieces.add(Piece(label = "右$i", row = i))
            }
        } else {
            for (i in 1..config.count) {
                pieces.add(Piece(label = i.toString(), row = i))
            }
        }
        cur = 0
        badList.clear()
        listener?.onPiecesReset()
        publishStats()
    }

    /** 更新配置并重建（保存线路设置后调用） */
    fun updateConfig(newConfig: DetectConfig) {
        stopRun(false)
        config = newConfig
        resetPieces()
    }

    fun currentConfig(): DetectConfig = config

    /** 片显示名（对应 HTML pieceName） */
    fun pieceName(i: Int): String {
        val p = pieces[i]
        return if (config.isDual) "第 ${p.row} 片（${p.label[0]}列）" else "第 ${p.row} 片"
    }

    /** 开始检测按钮（对应 HTML startBtn.onclick） */
    fun onMainButton() {
        if (config.isManual) {
            manualOnce()
        } else {
            if (running) stopRun(false) else startRun()
        }
    }

    /** 自动/手动模式下的持续检测（对应 HTML startRun） */
    private fun startRun() {
        if (cur >= pieces.size) resetPieces()
        running = true
        listener?.onStatusChanged(Status.RUN)
        listener?.onRunStateChanged(true)
        if (config.isManual) {
            detectOnce()
        } else {
            autoStep()
        }
    }

    /** 自动模式单步：先运动到位（若有驱动）再检测当前片 */
    private fun autoStep() {
        if (!running) return
        if (cur >= pieces.size) {
            stopRun(true)
            return
        }
        val driver = motionDriver
        if (driver != null) {
            driver.moveToPiece(cur) {
                if (running) detectOnce()
            }
        } else {
            detectOnce()
        }
    }

    /** 手动模式单片测量（结果返回后自动复位） */
    private fun manualOnce() {
        if (running) return
        if (cur >= pieces.size) resetPieces()
        running = true
        listener?.onStatusChanged(Status.RUN)
        listener?.onRunStateChanged(true)
        detectOnce()
    }

    /** 停止检测（对应 HTML stopRun） */
    fun stopRun(done: Boolean) {
        running = false
        measureGen++ // 使所有在途测量回调失效
        autoNext?.let { handler.removeCallbacks(it) }
        autoNext = null
        motionDriver?.cancel()
        dataSource.cancel()
        probeDriver?.cancel()
        if (probeExtended) {
            probeExtended = false
            probeDriver?.reset()
        }
        val measuring = pieces.indices.filter { pieces[it].state == Piece.STATE_MEASURING }
        measuring.forEach { pieces[it].state = Piece.STATE_IDLE }
        if (measuring.isNotEmpty()) listener?.onPiecesChanged(measuring)
        listener?.onStatusChanged(Status.IDLE)
        listener?.onRunStateChanged(false)
        listener?.onProbeState(false)
        if (done) {
            listener?.onToast("本串检测完成，可打开 ⋯ → 线路设置 → 查看报告")
        }
    }

    /** 急停（对应 HTML estopBtn.onclick） */
    fun emergencyStop() {
        stopRun(false)
        listener?.onToast("已急停：所有动作停止，探针复位")
    }

    /** 点击片项跳转选中（对应 HTML piece onclick） */
    fun jumpTo(index: Int) {
        if (index !in pieces.indices) return
        if (running && !config.isManual) return
        val prev = pieces.indices.filter { pieces[it].state == Piece.STATE_MEASURING }
        prev.forEach { pieces[it].state = Piece.STATE_IDLE }
        cur = index
        pieces[index].state = Piece.STATE_MEASURING
        val changed = (prev + index).distinct()
        listener?.onPiecesChanged(changed)
        listener?.onCurrentChanged(index)
        publishStats()
        if (config.isManual) {
            listener?.onToast("已选中 ${pieceName(index)}，点“检测当前片”执行")
        }
    }

    /** 单片检测流程：探针先运动到位 → 发起真实测量 → 结果返回后判定/复位/推进 */
    private fun detectOnce() {
        if (cur >= pieces.size) {
            stopRun(true)
            return
        }
        val prev = pieces.indices.filter { pieces[it].state == Piece.STATE_MEASURING }
        prev.forEach { pieces[it].state = Piece.STATE_IDLE }
        val index = cur
        pieces[index].state = Piece.STATE_MEASURING
        listener?.onPiecesChanged((prev + index).distinct())
        listener?.onCurrentChanged(index)
        val gen = ++measureGen
        val driver = probeDriver
        if (driver != null) {
            // 探针运动门控：到位（0x1A）后才开始测量
            probeExtended = true
            fireFlow("probeMove", 1, if (probeInner(index)) "向内" else "向外")
            driver.extend(probeInner(index)) { arrived ->
                if (!running || gen != measureGen) return@extend
                if (!arrived) {
                    fireFlow("probeArrive", 3, "未到位")
                    pieces[index].state = Piece.STATE_IDLE
                    listener?.onPiecesChanged(listOf(index))
                    resetProbe()
                    alarm("探针到位超时：${pieceName(index)} 未到达测量位置")
                    stopRun(false)
                    return@extend
                }
                startMeasure(index, gen)
            }
        } else {
            startMeasure(index, gen)
        }
    }

    /** 探针方向：单联固定向内；双联大号侧左内/右外，小号侧左外/右内 */
    private fun probeInner(index: Int): Boolean {
        if (!config.isDual) return true
        val left = pieces[index].label.startsWith("左")
        return if (config.position == "小号侧") !left else left
    }

    /** 探针伸出·接触后发起真实测量（0x11 开启 → 等 0x0F X 值） */
    private fun startMeasure(index: Int, gen: Int) {
        fireFlow("probeArrive", 2, "到位")
        fireFlow("measure", 1, "已下发 0x11")
        listener?.onProbeState(true)
        listener?.onPulse(config.kv)
        dataSource.measure(index, config) { value ->
            if (!running || gen != measureGen) return@measure
            // 测量超时/失败：不判定劣化，复位该片并停止
            if (value == null) {
                fireFlow("measure", 3, "8s 未收到 X 值")
                listener?.onCurveResult(null, config.th)
                pieces[index].state = Piece.STATE_IDLE
                listener?.onPiecesChanged(listOf(index))
                resetProbe()
                alarm("测量超时：${pieceName(index)} 未收到检测数据")
                stopRun(false)
                return@measure
            }
            val fail = value < config.th
            fireFlow("data", 2, "$value MΩ")
            fireFlow("judge", 2, if (fail) "劣化" else "合格")
            listener?.onCurveResult(value, config.th)
            pieces[index].state = if (fail) Piece.STATE_BAD else Piece.STATE_OK
            pieces[index].value = value
            if (fail) {
                badList.add(BadRecord(pieceName(index), value))
                alarm("发现劣化绝缘子：${pieceName(index)}，阻值 $value MΩ（阈值 ${config.th} MΩ）")
            } else {
                listener?.onStatusChanged(Status.RUN)
            }
            resetProbe()
            listener?.onPiecesChanged(listOf(index))
            cur++
            listener?.onCurrentChanged(cur)
            publishStats()
            if (config.isManual) {
                // 手动单片：结果返回后复位
                running = false
                listener?.onStatusChanged(Status.IDLE)
                listener?.onRunStateChanged(false)
            } else if (running) {
                // 自动：间隔后推进下一片（先行走到位再检测）
                fireFlow("next", 1, "1.5s 后推进")
                autoNext?.let { handler.removeCallbacks(it) }
                val next = Runnable { autoStep() }
                autoNext = next
                handler.postDelayed(next, AUTO_INTERVAL_MS)
            }
        }
    }

    /** 探针复位：下发复位舵机指令并恢复显示 */
    private fun resetProbe() {
        fireFlow("probeReset", 1, null)
        if (probeExtended) {
            probeExtended = false
            probeDriver?.reset()
        }
        listener?.onProbeState(false)
        fireFlow("probeReset", 2, null)
    }

    /** 发射流程步骤事件（state：0等待 1进行中 2完成 3失败，与 FlowPanel.State 序号一致） */
    private fun fireFlow(step: String, state: Int, detail: String?) {
        flowListener?.onFlowStep(step, state, detail)
    }

    /** 机器人 0x0F X 值入口（由界面在收到真实测量值时调用） */
    fun onRobotXValue(megaOhm: Float) {
        (dataSource as? RobotDataSource)?.onXValue(megaOhm)
    }

    /** 报警条：显示 4s 后自动收起（对应 HTML alarm()） */
    private fun alarm(msg: String) {
        listener?.onAlarm(msg)
        listener?.onStatusChanged(Status.ALARM)
        alarmReset?.let { handler.removeCallbacks(it) }
        val reset = Runnable {
            if (running) listener?.onStatusChanged(Status.RUN) else listener?.onStatusChanged(Status.IDLE)
        }
        alarmReset = reset
        handler.postDelayed(reset, ALARM_DURATION_MS)
    }

    private fun publishStats() {
        val done = pieces.count { it.state == Piece.STATE_OK || it.state == Piece.STATE_BAD }
        val ok = pieces.count { it.state == Piece.STATE_OK }
        val bad = pieces.count { it.state == Piece.STATE_BAD }
        listener?.onStats(pieces.size, done, ok, bad)
    }

    /** 释放所有回调（onDestroy 调用） */
    fun destroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        dataSource.cancel()
        motionDriver?.cancel()
        probeDriver?.cancel()
        listener = null
    }

    companion object {
        const val AUTO_INTERVAL_MS = 1500L   // 自动模式两片之间的间隔
        const val ALARM_DURATION_MS = 4000L  // HTML: alarmT 4000ms
    }
}
