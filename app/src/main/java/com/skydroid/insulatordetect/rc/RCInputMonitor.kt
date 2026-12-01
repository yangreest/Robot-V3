package com.skydroid.insulatordetect.rc

import android.util.Log
import com.skydroid.rcsdk.RCSDKManager
import com.skydroid.insulatordetect.ReadRCButtonHelper

/**
 * 手柄按键/摇杆通道采集监视器：
 * 包装 [ReadRCButtonHelper]（H16 为 LISTEN 方式，其余机型 100ms 轮询 GET），
 * 将通道值转换为带名称的事件流，供界面高亮显示"按了哪个按钮"
 */
class RCInputMonitor {

    /**
     * 通道值变化事件
     * @param channels 全量通道值
     * @param changed 发生变化的通道下标集合
     */
    interface Listener {
        fun onChannels(channels: IntArray, changed: Set<Int>)
    }

    var listener: Listener? = null

    private var helper: ReadRCButtonHelper? = null
    private var lastValues: IntArray? = null

    fun start() {
        if (helper != null) return
        val h = ReadRCButtonHelper(RCSDKManager.getDeviceType())
        h.setListener { buttons -> dispatch(buttons) }
        h.start()
        helper = h
    }

    private fun dispatch(values: IntArray) {
        val last = lastValues
        val changed = if (last == null || last.size != values.size) {
            values.indices.toSet()
        } else {
            values.indices.filter { values[it] != last[it] }.toSet()
        }
        lastValues = values.copyOf()
        if (changed.isNotEmpty()) {
            // 诊断日志：打印本次变化通道的“旧值→新值”，用于核对真机通道映射与按键数值语义
            Log.d(TAG, "通道变化 " + changed.joinToString { i ->
                "CH${i + 1}(${channelName(i)}):${last?.getOrNull(i)}->${values[i]}"
            })
            listener?.onChannels(values, changed)
        }
    }

    fun stop() {
        helper?.stop()
        helper = null
        listener = null
        lastValues = null
    }

    companion object {
        private const val TAG = "RCInputMonitor"

        /** 遥控器通道名称映射（下标 = 通道号-1），与主界面动作映射共用 */
        val CHANNEL_NAMES = arrayOf(
            "右摇杆↔", "右摇杆↕", "左摇杆↔", "左摇杆↕",
            "G-S拨杆", "定位键", "L2键", "相机",
            "B1键", "B2键", "L1键", "测量",
            "急停", "拨轮", "R1键", "R2键"
        )

        // 与 CHANNEL_NAMES 下标一致（通道号 - 1）
        const val CH_LEFT_STICK_X = 2
        const val CH_MODE_SWITCH = 4
        const val CH_LOCATE = 5
        const val CH_L2 = 6
        const val CH_CAMERA = 7
        const val CH_L1 = 10
        const val CH_MEASURE = 11
        const val CH_ESTOP = 12
        const val CH_WHEEL = 13
        const val CH_R1 = 14

        fun channelName(index: Int): String =
            CHANNEL_NAMES.getOrElse(index) { "CH${index + 1}" }
    }
}
