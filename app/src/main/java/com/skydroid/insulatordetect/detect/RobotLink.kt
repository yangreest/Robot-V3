package com.skydroid.insulatordetect.detect

import android.util.Log
import com.skydroid.insulatordetect.String2ByteArrayUtils
import com.skydroid.insulatordetect.protocol.DeviceHeartBeat
import com.skydroid.insulatordetect.protocol.WHSDControlBoardProtocol
import com.skydroid.rcsdk.PipelineManager
import com.skydroid.rcsdk.comm.CommListener
import com.skydroid.rcsdk.common.Uart
import com.skydroid.rcsdk.common.error.SkyException
import com.skydroid.rcsdk.common.pipeline.Pipeline

/**
 * 机器人数传链路封装：基于 RCSDK 数传管道（UART0）与机器人主控通信。
 *
 * 控制模块协议帧在 [parseFrame] 中接入统一解析器与心跳应答；
 * 解析出的心跳/测量值/传感器/到位等事件经 [Listener] 转发给界面。
 * 心跳发送（200ms ACK）由协议线程在连接成功后自动启动。
 */
class RobotLink {

    interface Listener {
        fun onLinkStateChanged(connected: Boolean)

        /** 机器人上报的原始数据（调试显示） */
        fun onRobotData(text: String)

        /** 0x00 模块心跳（200ms 一次），回调在数传接收线程 */
        fun onHeartBeat(hb: DeviceHeartBeat) {}

        /** 0x0F 绝缘子 X 值（MΩ），真实测量结果 */
        fun onZeroValue(megaOhm: Float) {}

        /** 0x11 传感器指令反馈（状态/电量/结果） */
        fun onSensorData(data: WHSDControlBoardProtocol.SensorData) {}

        /** 0x1A 舵机到位反馈 */
        fun onServoArrival(fb: WHSDControlBoardProtocol.ServoArrivalFeedback) {}

        /** 0x18 自动行走配置应答 */
        fun onAutoWalkAnswer(ans: WHSDControlBoardProtocol.AutoWalkAnswer) {}

        /** 单字节执行结果应答（0x05 电机等） */
        fun onCommandAck(cmd: Int, value: Int) {}

        /** 0x06 电机故障反馈 */
        fun onMotorFault(motorType: Int, motorIndex: Int, status: Int) {}

        /** 0x08 继电器状态反馈 */
        fun onRelayState(on: Boolean) {}

        /** 0x0A 进入 OTA 应答：0失败 1成功(继续心跳) 2成功(暂停心跳) */
        fun onOtaEnterAck(result: Int) {}

        /** 0x0B OTA 单包应答：result 0失败 1成功，packIndex 为模块确认的包序号(1-based) */
        fun onOtaPackAck(result: Int, packIndex: Long) {}

        /** 0x0C 退出 OTA 应答：0升级失败 1升级成功 */
        fun onOtaExitAck(result: Int) {}
    }

    var listener: Listener? = null

    private var pipeline: Pipeline? = null

    @Volatile
    private var linkConnected = false

    val isConnected: Boolean
        get() = linkConnected

    /** 控制模块协议：统一组帧、粘包/半包解析与心跳应答 */
    private val protocol = WHSDControlBoardProtocol().apply {
        // 必须显式限定 this@RobotLink：apply 块内 this 是协议对象，
        // 裸写 send 会解析到 protocol.send 自身，造成心跳线程无限递归 StackOverflowError
        setSender { data -> this@RobotLink.send(data); Unit }
        // 将协议解析事件转发给界面 Listener（回调在数传接收线程，界面需自行切主线程）
        setListener(object : WHSDControlBoardProtocol.Listener {
            override fun onHeartBeat(heartBeat: DeviceHeartBeat) {
                this@RobotLink.listener?.onHeartBeat(heartBeat)
            }

            override fun onZeroValue(megaOhm: Float) {
                this@RobotLink.listener?.onZeroValue(megaOhm)
            }

            override fun onSensorData(data: WHSDControlBoardProtocol.SensorData) {
                this@RobotLink.listener?.onSensorData(data)
            }

            override fun onServoArrival(feedback: WHSDControlBoardProtocol.ServoArrivalFeedback) {
                this@RobotLink.listener?.onServoArrival(feedback)
            }

            override fun onAutoWalkAnswer(answer: WHSDControlBoardProtocol.AutoWalkAnswer) {
                this@RobotLink.listener?.onAutoWalkAnswer(answer)
            }

            override fun onCommandAck(cmd: Int, value: Int) {
                this@RobotLink.listener?.onCommandAck(cmd, value)
            }

            override fun onMotorFault(motorType: Int, motorIndex: Int, status: Int) {
                this@RobotLink.listener?.onMotorFault(motorType, motorIndex, status)
            }

            override fun onRelayState(on: Boolean) {
                this@RobotLink.listener?.onRelayState(on)
            }

            override fun onOtaEnterAck(result: Int) {
                this@RobotLink.listener?.onOtaEnterAck(result)
            }

            override fun onOtaPackAck(result: Int, packIndex: Long) {
                this@RobotLink.listener?.onOtaPackAck(result, packIndex)
            }

            override fun onOtaExitAck(result: Int) {
                this@RobotLink.listener?.onOtaExitAck(result)
            }
        })
    }

    /** 机器人电量（由心跳 Byte16 实时更新，初始 0 表示尚未收到心跳） */
    var robotBattery = 0
        private set

    fun updateRobotBattery(percent: Int) {
        robotBattery = percent.coerceIn(0, 100)
    }

    /**
     * 创建并连接数传管道（需在 RCSDKManager onRcConnected 后调用；
     * 未连接接收机时管道连接失败，SDK 内部有断开重连机制）
     */
    fun connect() {
        pipeline?.let { old ->
            // 管道仍可用则复用；已死（SDK 层断开但字段未清）则先释放再重建，避免永远短路
            if (linkConnected || old.isConnected()) return
            Log.w(TAG, "数传管道已失效，释放后重建")
            runCatching { PipelineManager.disconnectPipeline(old) }
            pipeline = null
        }
        // createPipeline(UART0) 内部按机型分派：G12/G20/G30/G16 → G12G20 管道（UDP 承载），
        // H12 → 串口，H12Pro/H16/H20/H30 → UDP，因此无需在应用层区分机型
        val p = PipelineManager.createPipeline(Uart.UART0)
        if (p == null) {
            Log.e(TAG, "数传管道创建失败：请确认遥控器已连接")
            listener?.onLinkStateChanged(false)
            return
        }
        p.onCommListener = object : CommListener {
            override fun onConnectSuccess() {
                Log.i(TAG, "数传管道 连接成功")
                handleConnected()
            }

            override fun onConnectFail(e: SkyException) {
                Log.w(TAG, "数传管道 连接失败: $e")
                linkConnected = false
                protocol.stopHeartbeat()
                listener?.onLinkStateChanged(false)
            }

            override fun onDisconnect() {
                Log.i(TAG, "数传管道 断开连接")
                linkConnected = false
                protocol.stopHeartbeat()
                protocol.resetBuffer()
                listener?.onLinkStateChanged(false)
            }

            override fun onReadData(bytes: ByteArray) {
                parseFrame(bytes)
            }
        }
        // 先保存管道再连接，避免 SDK 同步回调连接成功时心跳帧因 pipeline 仍为空而丢失
        pipeline = p
        PipelineManager.connectPipeline(p)
        // SDK 按 key 复用内部连接：连接已存在时 connectPipeline 可能不回调 onConnectSuccess
        // （manager exist / 连接中注册等分支），必须用 isConnected 实时状态兜底，
        // 否则 linkConnected 永远为 false，send 会丢弃全部指令
        if (p.isConnected()) {
            Log.i(TAG, "数传管道 复用已有连接（无回调），按已连接处理")
            handleConnected()
        }
    }

    /** 连接成功统一入口：回调与 isConnected 兜底共用，重复调用幂等 */
    private fun handleConnected() {
        if (linkConnected) return
        linkConnected = true
        protocol.resetBuffer()
        protocol.startHeartbeat()
        listener?.onLinkStateChanged(true)
    }

    /** 向机器人发送指令；返回 false 表示链路不可用或 SDK 写入异常 */
    fun send(data: ByteArray): Boolean {
        val p = pipeline
        if (p == null) {
            Log.w(TAG, "数传管道未创建，指令未发送 HEX:${String2ByteArrayUtils.bytes2Hex(data)}")
            return false
        }
        if (!linkConnected) {
            // 回调可能缺失导致标志滞后：以 SDK 实时状态为准，避免误丢指令
            if (p.isConnected()) {
                Log.i(TAG, "linkConnected 滞后，按 isConnected 校正为已连接")
                handleConnected()
            } else {
                Log.w(TAG, "数传链路未连接，指令未发送 HEX:${String2ByteArrayUtils.bytes2Hex(data)}")
                return false
            }
        }
        return runCatching { p.writeData(data) }.onFailure {
            Log.e(TAG, "数传指令写入失败: $it")
        }.isSuccess
    }

    /** 协议帧解析入口：处理粘包/半包、校验、心跳及控制模块应答 */
    private fun parseFrame(bytes: ByteArray) {
        val text = runCatching { String(bytes) }.getOrDefault("")
        val hex = String2ByteArrayUtils.bytes2Hex(bytes)
        Log.d(TAG, "收到机器人数据 长度${bytes.size} HEX:$hex TEXT:$text")
        protocol.feed(bytes)
        listener?.onRobotData(text)
    }

    fun disconnect() {
        linkConnected = false
        protocol.stopHeartbeat()
        protocol.resetBuffer()
        pipeline?.let { PipelineManager.disconnectPipeline(it) }
        pipeline = null
        listener = null
    }

    /**
     * 恢复心跳应答：模块进入 OTA 应答 0x02 时协议层会自动暂停心跳，
     * 升级结束（含失败/中止）后必须调用本方法，否则模块收不到心跳应答。
     */
    fun resumeHeartbeat() {
        protocol.setPauseHeartBeat(false)
    }

    companion object {
        private const val TAG = "RobotLink"
    }
}
