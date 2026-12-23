package com.skydroid.insulatordetect

import android.Manifest
import android.animation.ObjectAnimator
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.provider.MediaStore
import android.util.Log
import android.view.TextureView
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.skydroid.rcsdk.KeyManager
import com.skydroid.rcsdk.RCSDKManager
import com.skydroid.rcsdk.SDKManagerCallBack
import com.skydroid.rcsdk.common.callback.KeyListener
import com.skydroid.rcsdk.common.error.SkyException
import com.skydroid.rcsdk.key.AirLinkKey
import com.skydroid.rcsdk.utils.RCSDKUtils
import com.skydroid.insulatordetect.detect.BadRecord
import com.skydroid.insulatordetect.detect.ConfigStore
import com.skydroid.insulatordetect.detect.DetectConfig
import com.skydroid.insulatordetect.detect.DetectionEngine
import com.skydroid.insulatordetect.detect.Piece
import com.skydroid.insulatordetect.detect.RobotDataSource
import com.skydroid.insulatordetect.detect.RobotLink
import com.skydroid.insulatordetect.protocol.DeviceHeartBeat
import com.skydroid.insulatordetect.protocol.OtaSession
import com.skydroid.insulatordetect.protocol.WHSDControlBoardProtocol
import com.skydroid.insulatordetect.rc.RCInputMonitor
import com.skydroid.insulatordetect.report.ReportData
import com.skydroid.insulatordetect.report.ReportExporter
import com.skydroid.insulatordetect.ui.BatteryView
import com.skydroid.insulatordetect.ui.CurveView
import com.skydroid.insulatordetect.ui.DrawerController
import com.skydroid.insulatordetect.ui.FlowPanel
import com.skydroid.insulatordetect.ui.PieceAdapter
import com.skydroid.insulatordetect.ui.ReportDialogFragment
import com.skydroid.insulatordetect.util.DpUtils
import org.easydarwin.video.EasyPlayerClient
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 瓷绝缘子零值检测机器人 手持终端主界面
 * 完整参照 Robot-V3/低值零值智能研判平台.html 的布局与交互逻辑
 */
class DetectMainActivity : AppCompatActivity(),
    DetectionEngine.Listener,
    RCInputMonitor.Listener,
    RobotLink.Listener,
    DrawerController.Callback,
    ReportDialogFragment.Provider {

    companion object {
        private const val TAG = "DetectMainActivity"

        private const val RC_PWM_CENTER = 1500
        private const val RC_PWM_DEAD_ZONE = 120
        private const val HORIZONTAL_MOTOR_ENABLE = 0x01
        private const val SERVO_MOTOR_ENABLE = 0x01

        // 拨轮按住期间连续调速的步进间隔 ms
        private const val SPEED_STEP_INTERVAL_MS = 500L

        // 自动行走参数（0x18）已入配置（walkContinue/walkTimeout），首次运动时下发
        // 上位机侧到位等待在固件超时退出之上留的余量；超时=0（不超时退出）时用固定兜底
        private const val AUTO_WALK_ARRIVE_MARGIN_MS = 2000L
        private const val AUTO_WALK_NO_TIMEOUT_FALLBACK_MS = 30000L
        // 心跳行走电机状态 7 = 自动行走到位
        private const val WALK_STATUS_ARRIVED = 7

        // 探针舵机到位等待超时（0x1A 正常到位/超时均上报，此处为上位机兜底）
        private const val PROBE_ARRIVE_TIMEOUT_MS = 8000L

        private const val MEDIA_DIRECTORY = "InsulatorRobot"
        private const val ACTION_CAPTURE = 1
        private const val ACTION_RECORD = 2
        private const val ACTION_REPORT = 3

        // 模拟测量：冲击触发到出结果的延迟 ms
        private const val SIM_RESULT_DELAY_MS = 600L
    }

    /* ==================== 配置与引擎 ==================== */
    private lateinit var configStore: ConfigStore
    private lateinit var config: DetectConfig
    private lateinit var engine: DetectionEngine
    private val robotLink = RobotLink()

    /* ==================== 固件升级（OTA） ==================== */
    /** 真实 OTA 会话：0x0A 进入 → 0x0B 逐包 → 0x0C 退出（协议 3.11~3.13） */
    private var otaSession: OtaSession? = null
    /** 待升级目标：true 检测模块（0x01 经主控板转发），false 主控板（0x00） */
    private var pendingOtaDet = false

    /** 在本地选择固件文件（SAF），选中后按协议执行真实 OTA */
    private val otaFilePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val det = pendingOtaDet
        if (uri == null) {
            drawerController.setOtaProgress(det, "", 0, false)
            return@registerForActivityResult
        }
        val bytes = runCatching {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            drawerController.setOtaProgress(det, "", 0, false)
            showToast("固件文件读取失败")
            return@registerForActivityResult
        }
        startOta(bytes, det)
    }

    /** 遥控器连接状态（由 SDK 回调维护） */
    private var rcConnected = false

    /** 进入 SDK 调试页前释放了机器人链路，返回后需重建 */
    private var linkReleasedForDebug = false

    /* ==================== SDK / RC 控制状态 ==================== */
    private val rcMonitor = RCInputMonitor()
    private var hasRcSample = false
    private var lastRcManualMode: Boolean? = null
    private var lastRcRelayOn: Boolean? = null
    private var horizontalAction: Int? = null
    /** 行走电机当前速度档（0低/1中/2高）：初始取配置序号，拨轮可在其上±1 微调 */
    private var motorSpeed = WHSDControlBoardProtocol.SPEED_MID

    /** 上一次运动的电机指令（组/使能/动作），拨轮调速时按新速度重发；-1 表示尚无运动 */
    private var lastMotorGroup = -1
    private var lastMotorEnable = 0
    private var lastMotorAction = 0

    /** 拨轮当前方向：+1 高位加速 / -1 低位减速 / 0 中位，按住期间连续步进 */
    private var wheelDirection = 0
    private val speedStepRunnable = object : Runnable {
        override fun run() {
            if (wheelDirection == 0) return
            adjustMotorSpeed(wheelDirection)
            handler.postDelayed(this, SPEED_STEP_INTERVAL_MS)
        }
    }

    /* ==================== 自动行走 / 心跳状态 ==================== */
    /** 自动行走配置是否已下发（仅存 RAM，断链后重置） */
    private var autoWalkConfigured = false

    /** 等待自动行走到位后的检测回调（null 表示当前不在行走门控中） */
    private var autoArrivalPending: (() -> Unit)? = null

    /** 上一次心跳行走电机状态，用于识别“跳变到 7”的到位边沿 */
    private var lastWalkingStatus = -1

    /** 自动行走超时保护：未收到到位反馈则停止检测 */
    private val autoWalkTimeout = Runnable {
        if (autoArrivalPending != null) {
            autoArrivalPending = null
            flowPanel.mark(FlowPanel.WALK_ARRIVE, FlowPanel.State.FAILED, "超时未到位")
            robotLink.send(WHSDControlBoardProtocol.motorRun(
                WHSDControlBoardProtocol.MOTOR_GROUP_WALKING,
                HORIZONTAL_MOTOR_ENABLE,
                WHSDControlBoardProtocol.MOTOR_ACTION_STOP,
                0
            ))
            horizontalAction = WHSDControlBoardProtocol.MOTOR_ACTION_STOP
            engine.stopRun(false)
            showToast("自动行走超时未到位，已停止检测")
        }
    }

    /** 引擎自动模式运动驱动：0x18 配置 + 0x05 动作4 启动行走，心跳到位后回调检测 */
    private val motionDriver = object : DetectionEngine.MotionDriver {
        override fun moveToPiece(index: Int, onArrived: () -> Unit) {
            if (!robotLink.isConnected) {
                engine.stopRun(false)
                showToast("数传未连接，无法自动行走")
                return
            }
            autoArrivalPending = onArrived
            if (!autoWalkConfigured) {
                robotLink.send(WHSDControlBoardProtocol.writeAutoWalkConfig(
                    config.walkContinue, config.walkTimeout
                ))
                autoWalkConfigured = true
                flowPanel.mark(FlowPanel.WALK_CFG, FlowPanel.State.DONE,
                    "${config.walkContinue}/${config.walkTimeout}ms")
            }
            flowPanel.mark(FlowPanel.WALK, FlowPanel.State.RUNNING, "动作4")
            val sent = robotLink.send(WHSDControlBoardProtocol.motorRun(
                WHSDControlBoardProtocol.MOTOR_GROUP_WALKING,
                HORIZONTAL_MOTOR_ENABLE,
                WHSDControlBoardProtocol.MOTOR_ACTION_AUTO_WALK,
                motorSpeed
            ))
            if (sent) horizontalAction = WHSDControlBoardProtocol.MOTOR_ACTION_AUTO_WALK
            handler.removeCallbacks(autoWalkTimeout)
            handler.postDelayed(autoWalkTimeout, autoWalkArriveWaitMs())
        }

        override fun cancel() {
            autoArrivalPending = null
            handler.removeCallbacks(autoWalkTimeout)
        }
    }

    /* ==================== 探针运动 / 到位状态 ==================== */
    /** 等待探针到位后的测量回调（null 表示当前不在探针门控中） */
    private var probeArrivalPending: ((Boolean) -> Unit)? = null

    /** 探针到位超时保护：未收到 0x1A 反馈则按失败处理 */
    private val probeArriveTimeout = Runnable {
        val cb = probeArrivalPending ?: return@Runnable
        probeArrivalPending = null
        flowPanel.mark(FlowPanel.PROBE_ARRIVE, FlowPanel.State.FAILED, "8s 超时")
        cb(false)
    }

    /**
     * 引擎探针驱动：0x05 舵机组扩展帧（角度 + 探针速度）前往内测/外侧角度，0x1A 到位后回调测量；
     * 复位时下发 servoReset 角度。伸出/复位共用配置中的单一探针速度，方向由引擎按单联/双联与安装位置判定。
     */
    private val probeDriver = object : DetectionEngine.ProbeDriver {
        override fun extend(inner: Boolean, onResult: (Boolean) -> Unit) {
            if (!robotLink.isConnected) {
                onResult(false)
                return
            }
            val angle = if (inner) config.servoInner else config.servoOuter
            probeArrivalPending = onResult
            flowPanel.mark(FlowPanel.PROBE_MOVE, FlowPanel.State.RUNNING,
                "${if (inner) "向内" else "向外"} $angle°·${config.probe}mm/s")
            val sent = robotLink.send(WHSDControlBoardProtocol.motorRunWithAngle(
                WHSDControlBoardProtocol.MOTOR_GROUP_SERVO,
                SERVO_MOTOR_ENABLE,
                WHSDControlBoardProtocol.MOTOR_ACTION_FORWARD,
                angle,
                config.probe
            ))
            if (!sent) {
                probeArrivalPending = null
                onResult(false)
                return
            }
            showToast("探针前往${if (inner) "内侧" else "外侧"}（$angle°·${config.probe}mm/s）")
            handler.removeCallbacks(probeArriveTimeout)
            handler.postDelayed(probeArriveTimeout, PROBE_ARRIVE_TIMEOUT_MS)
        }

        override fun reset() {
            probeArrivalPending = null
            handler.removeCallbacks(probeArriveTimeout)
            robotLink.send(WHSDControlBoardProtocol.motorRunWithAngle(
                WHSDControlBoardProtocol.MOTOR_GROUP_SERVO,
                SERVO_MOTOR_ENABLE,
                WHSDControlBoardProtocol.MOTOR_ACTION_FORWARD,
                config.servoReset,
                config.probe
            ))
        }

        override fun cancel() {
            probeArrivalPending = null
            handler.removeCallbacks(probeArriveTimeout)
        }
    }

    /* ==================== 视频 / 媒体保存 ==================== */
    private var rtspPlayer: EasyPlayerClient? = null
    private lateinit var rtspTexture: TextureView
    private var rtspFrameReady = false
    private var recordingFile: File? = null
    private val mediaExecutor = Executors.newSingleThreadExecutor()
    private var pendingStorageAction = 0

    /* ==================== 参数配置持久化 ==================== */
    /** 待重试保存的配置（Android 9 及以下写权限授权后重试） */
    private var pendingConfigSave: DetectConfig? = null
    /** 本次运行是否已保存过配置（保存后不再用外部文件覆盖用户修改） */
    private var configSavedInRun = false

    /**
     * 参数配置存储权限：授权后重试挂起的保存，或按外部公共目录重新加载配置
     * （卸载重装后参数仍保留在 Documents/InsulatorRobot/config.json）。
     */
    private val configPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingConfigSave
        pendingConfigSave = null
        if (!granted) {
            showToast("未授予存储权限，参数仅保存在应用内，卸载重装后将丢失")
            return@registerForActivityResult
        }
        if (pending != null) {
            if (!configStore.save(pending)) {
                showToast("参数未能写入外部存储，卸载重装后将丢失")
            }
        } else {
            reloadConfigFromExternal()
        }
    }

    /* ==================== 报告导出 ==================== */
    /** 最近一次心跳上报的主控固件版本，写入报告「检测设备」栏 */
    private var firmwareText: String? = null
    /** 等待存储权限授权后要执行的导出格式（Android 9 及以下需先授权） */
    private var pendingReportFormat: ReportExporter.Format? = null

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingStorageAction
        pendingStorageAction = 0
        if (granted) {
            when (action) {
                ACTION_CAPTURE -> captureRtspFrame()
                ACTION_RECORD -> startRtspRecording()
                ACTION_REPORT -> pendingReportFormat?.let { runReportExport(it) }
            }
        } else {
            showToast(
                if (action == ACTION_REPORT) "未授予存储权限，报告未保存"
                else "未授予存储权限，媒体文件未保存"
            )
        }
    }

    /**
     * 播放事件回调：录像开始/结束以 resultCode 为事件码（7 开始 / 8 结束，bundle 无 "code"）；
     * 播放事件 resultCode=0，事件码在 bundle 的 "code" 中
     * （1连接中 3已连接 4失败 6断流 7重连中 9超时 10退出；900分辨率 902首帧）。
     */
    private val playerReceiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
        override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
            // 录像结束必须按 resultCode 判别：bundle 无 "code" 时 getInt 缺省返回 0 会丢失事件；
            // 也不能按 bundle code==8 判别，播放事件 info=8（无数据）会误停新录像
            if (resultCode == EasyPlayerClient.RESULT_RECORD_END) {
                val endedPath = resultData?.getString("recordPath")
                if (endedPath.isNullOrEmpty() || endedPath == recordingFile?.absolutePath) {
                    finishRecording(true)
                }
                return
            }
            // 无 bundle 的事件（RESULT_EVENT、录像开始）仅记日志，不当作连接失败处理
            if (resultData == null) {
                Log.d(TAG, "播放事件 resultCode=$resultCode")
                return
            }
            val code = resultData.getInt("code")
            val msg = resultData.getString("msg") ?: ""
            when (code) {
                3 -> Log.i(TAG, "摄像头流已连接: $msg")
                4, 6, 9, 10 -> {
                    rtspFrameReady = false
                    Log.w(TAG, "摄像头流异常(code=$code): $msg")
                }
                902 -> {
                    rtspFrameReady = true
                    Log.i(TAG, "视频首帧: $msg")
                }
                else -> Log.d(TAG, "播放事件 code=$code: $msg")
            }
        }
    }

    /* ==================== UI ==================== */
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var adapter: PieceAdapter

    // 顶部状态栏
    private lateinit var statusBadge: LinearLayout
    private lateinit var statusDot: View
    private lateinit var tvStatus: TextView
    private lateinit var tvTopLine: TextView
    private lateinit var tvTopTower: TextView
    private lateinit var tvTopDone: TextView
    private lateinit var tvTopBad: TextView
    private lateinit var tvSigLine1: TextView
    private lateinit var tvSigLine2: TextView
    private lateinit var batRobot: BatteryView
    private lateinit var batAndroid: BatteryView
    private lateinit var tvBatRobot: TextView
    private lateinit var tvBatAndroid: TextView
    private lateinit var tvWatermark: TextView

    // 左侧面板
    private lateinit var tvPhase: TextView
    private lateinit var tvStrInfo: TextView
    private lateinit var tvOkBad: TextView
    private lateinit var rvPieces: RecyclerView

    // 右上信息卡
    private lateinit var tvEnv: TextView
    private lateinit var tvKvTh: TextView
    private lateinit var tvProbe: TextView

    // 曲线
    private lateinit var curveView: CurveView

    // 底部控制
    private lateinit var btnMode: View
    private lateinit var ivMode: ImageView
    private lateinit var tvMode: TextView
    private lateinit var btnStart: View
    private lateinit var ivStart: ImageView
    private lateinit var tvStart: TextView
    private lateinit var btnRec: View
    private lateinit var ivRec: ImageView
    private lateinit var tvRec: TextView
    private lateinit var btnEstop: View

    // 录制计时器
    private lateinit var recTimer: LinearLayout
    private lateinit var tvRecTime: TextView

    // 报警条 / Toast / 闪光
    private lateinit var alarmBar: LinearLayout
    private lateinit var tvAlarm: TextView
    private lateinit var customToast: TextView
    private lateinit var flashView: View

    // 手柄通道条
    private lateinit var rcStrip: LinearLayout
    private var channelChips = emptyArray<TextView>()

    // 抽屉
    private lateinit var drawerController: DrawerController

    // 临时检测流程浮窗
    private lateinit var flowPanel: FlowPanel
    /** 流程浮窗当前展示的片下标（自动模式逐片重建步骤列表） */
    private var flowPiece = -1

    /* ==================== 动画/状态 ==================== */
    private var dotAnimator: ObjectAnimator? = null
    private var toastHideRunnable: Runnable? = null
    private var alarmHideRunnable: Runnable? = null
    private var isRecording = false
    private var recordStartTime = 0L
    private var signalQuality = 0

    /* ==================== 定时器 ==================== */
    private val clockTicker = object : Runnable {
        override fun run() {
            val t = SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date())
            tvWatermark.text = "CAM1 · 1080P · $t"
            handler.postDelayed(this, 1000)
        }
    }
    private val recordTicker = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val s = (System.currentTimeMillis() - recordStartTime) / 1000
            tvRecTime.text = String.format(Locale.CHINA, "%02d:%02d", s / 60, s % 60)
            handler.postDelayed(this, 1000)
        }
    }

    /* ==================== 电量广播 ==================== */
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (level >= 0 && scale > 0) {
                val pct = level * 100 / scale
                batAndroid.percent = pct
                tvBatAndroid.text = "$pct%"
            }
        }
    }

    /* ==================== 信号监听 ==================== */
    private val signalListener = KeyListener<Int> { _, newValue ->
        signalQuality = newValue
        runOnUiThread { updateSignalDisplay() }
    }

    // =========================================================================
    //  onCreate
    // =========================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detect_main)

        configStore = ConfigStore(this)
        config = configStore.load()
        // 旧版本参数只在应用内：先迁移到外部公共目录，避免下次卸载时丢失
        configStore.migrateIfNeeded()
        // 行走速度按配置序号配速（下拉框序号即协议 0x05 Byte3 速度值）
        motorSpeed = config.motor
        engine = DetectionEngine(config)
        engine.listener = this
        // 真实数据源：测量帧经数传下发，0x0F X 值由 onZeroValue 回调回填
        (engine.dataSource as? RobotDataSource)?.sender = { frame -> robotLink.send(frame) }
        // 自动模式：先自动行走到位再检测
        engine.motionDriver = motionDriver
        // 探针门控：先运动到测量位（0x1A 到位）再测量，结束后复位
        engine.probeDriver = probeDriver
        // 流程步骤事件 → 临时流程浮窗
        engine.flowListener = object : DetectionEngine.FlowListener {
            override fun onFlowStep(step: String, state: Int, detail: String?) {
                flowPanel.mark(step, FlowPanel.State.values()[state], detail)
            }
        }

        bindViews()
        flowPanel = FlowPanel(findViewById(R.id.flowPanel))
        findViewById<View>(R.id.btnFlow).setOnClickListener { flowPanel.toggle() }
        findViewById<View>(R.id.btnFlowClose).setOnClickListener { flowPanel.hide() }
        initRecyclerView()
        initChannelChips()
        initDrawer()
        initRtsp()
        initSdk()
        bindControls()
        updateTopInfo()
        updateModeButton()
        updateProbeText(false)

        // 电量广播
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        // 时钟水印
        handler.post(clockTicker)
        applyImmersiveMode()
        // 参数存放在外部公共目录：读取卸载前留下的配置需要存储权限
        ensureConfigStoragePermission()
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveMode()
        // 从 SDK 调试页返回：等调试页释放通道后重建机器人数据链路
        if (linkReleasedForDebug) {
            linkReleasedForDebug = false
            handler.postDelayed({
                if (rcConnected) {
                    robotLink.listener = this
                    robotLink.connect()
                }
            }, 500)
        }
    }

    override fun onPause() {
        // 进入后台、调试页或系统权限弹窗时先停止检测和机器人动作
        hasRcSample = false
        wheelDirection = 0
        handler.removeCallbacks(speedStepRunnable)
        stopDetectionAndRobot()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 弹窗关闭 / 切回本界面时重新收起系统栏
        if (hasFocus) applyImmersiveMode()
    }

    /**
     * 沉浸式全屏：状态栏与导航栏默认隐藏，布局铺满 640×400dp；
     * 从屏幕边缘上滑可临时唤出 back/home/overview，松手后系统自动收回（IMMERSIVE_STICKY）。
     */
    private fun applyImmersiveMode() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
    }

    // =========================================================================
    //  初始化
    // =========================================================================

    private fun bindViews() {
        statusBadge = findViewById(R.id.statusBadge)
        statusDot = findViewById(R.id.statusDot)
        tvStatus = findViewById(R.id.tvStatus)
        tvTopLine = findViewById(R.id.tvTopLine)
        tvTopTower = findViewById(R.id.tvTopTower)
        tvTopDone = findViewById(R.id.tvTopDone)
        tvTopBad = findViewById(R.id.tvTopBad)
        tvSigLine1 = findViewById(R.id.tvSigLine1)
        tvSigLine2 = findViewById(R.id.tvSigLine2)
        batRobot = findViewById(R.id.batRobot)
        batAndroid = findViewById(R.id.batAndroid)
        tvBatRobot = findViewById(R.id.tvBatRobot)
        tvBatAndroid = findViewById(R.id.tvBatAndroid)
        tvWatermark = findViewById(R.id.tvWatermark)
        tvPhase = findViewById(R.id.tvPhase)
        tvStrInfo = findViewById(R.id.tvStrInfo)
        tvOkBad = findViewById(R.id.tvOkBad)
        rvPieces = findViewById(R.id.rvPieces)
        tvEnv = findViewById(R.id.tvEnv)
        tvKvTh = findViewById(R.id.tvKvTh)
        tvProbe = findViewById(R.id.tvProbe)
        curveView = findViewById(R.id.curveView)
        btnMode = findViewById(R.id.btnMode)
        ivMode = findViewById(R.id.ivMode)
        tvMode = findViewById(R.id.tvMode)
        btnStart = findViewById(R.id.btnStart)
        ivStart = findViewById(R.id.ivStart)
        tvStart = findViewById(R.id.tvStart)
        btnRec = findViewById(R.id.btnRec)
        ivRec = findViewById(R.id.ivRec)
        tvRec = findViewById(R.id.tvRec)
        btnEstop = findViewById(R.id.btnEstop)
        recTimer = findViewById(R.id.recTimer)
        tvRecTime = findViewById(R.id.tvRecTime)
        alarmBar = findViewById(R.id.alarmBar)
        tvAlarm = findViewById(R.id.tvAlarm)
        customToast = findViewById(R.id.customToast)
        flashView = findViewById(R.id.flashView)
        rcStrip = findViewById(R.id.rcStrip)

        // 机器人电量：尚未收到心跳时显示占位，收到后由 onHeartBeat 实时更新
        batRobot.percent = robotLink.robotBattery
        tvBatRobot.text = "--%"
    }

    private fun initRecyclerView() {
        adapter = PieceAdapter(engine.pieces, config.isDual) { index -> engine.jumpTo(index) }
        applyDualLayout()
        rvPieces.adapter = adapter
        engine.resetPieces()
    }

    /**
     * 双联网格布局：100 span 细分宽度（双联面板 210dp 下 rv 内容宽 190dp，1 span = 1.9dp）。
     * 行序号列 12 span ≈ 23dp（11sp 下刚好容纳 3 位数）；
     * 左/右串片格各 42 span ≈ 80dp，列间显式留 2 span ≈ 4dp 间隔
     * （span 排布：序号 0..12 | 隔 2 | 左 14..56 | 隔 2 | 右 58..100）。
     */
    private fun newDualLayoutManager(): GridLayoutManager {
        return GridLayoutManager(this, 100).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (position % 3 == 0) 12 else 42

                override fun getSpanIndex(position: Int, spanCount: Int): Int =
                    when (position % 3) {
                        0 -> 0
                        1 -> 14
                        else -> 58
                    }
            }
        }
    }

    /** 双联时面板收窄至 210dp（数据列约 80dp），单联保持 240dp */
    private fun applyDualLayout() {
        val dual = config.isDual
        rvPieces.layoutManager =
            if (dual) newDualLayoutManager() else LinearLayoutManager(this)
        val panel = findViewById<View>(R.id.stringPanel)
        panel.layoutParams = panel.layoutParams.apply { width = dp(if (dual) 200 else 150) }
    }

    /**
     * 动态生成手柄通道 chip（需求3：按了哪个按钮，界面有显示）。
     * 每个通道对应一个 TextView 胶囊，初始只显示通道名；
     * 通道值与高亮由 onChannels() 回调实时刷新（见 RCInputMonitor.Listener）。
     */
    private fun initChannelChips() {
        // 清空旧 chip，保证重复调用时不叠加
        rcStrip.removeAllViews()
        val names = RCInputMonitor.CHANNEL_NAMES
        // 按通道名数组批量创建 chip 并缓存，索引与通道号一一对应
        channelChips = Array(names.size) { i ->
            TextView(this).apply {
                text = names[i]
                textSize = 10f
                setTextColor(0xFF9FB3A8.toInt())
                // 胶囊背景（含 activated 高亮态，通道值变化时短暂点亮）
                setBackgroundResource(R.drawable.bg_ch_chip)
                // 水平 6dp / 垂直 3dp 内边距，chip 间留 4dp 间隔
                val pad = dp(6)
                setPadding(pad, dp(3), pad, dp(3))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = dp(4)
                layoutParams = lp
            }.also { rcStrip.addView(it) }
        }
    }

    private fun initDrawer() {
        val drawerView = findViewById<View>(R.id.drawer)
        drawerController = DrawerController(drawerView.parent as View, this)
        findViewById<View>(R.id.btnMenu).setOnClickListener { drawerController.open() }
    }

    /** 装配 EasyPlayerClient（对应 HTML #videoCanvas，TextureView 渲染，硬解失败自动降级软解） */
    private fun initRtsp() {
        rtspTexture = findViewById(R.id.rtspTexture)
        startRtsp(config.rtspUrl())
    }

    /** 启动播放；EasyPlayerClient 内部绑定 Activity 生命周期，自动 pause/resume/stop 与断流重连 */
    private fun startRtsp(url: String) {
        if (isRecording) finishRecording(true)
        rtspFrameReady = false
        rtspPlayer?.stop()
        rtspPlayer = EasyPlayerClient(this, rtspTexture, false, playerReceiver).apply {
            play(url)
        }
    }

    /** 重建视频链路（摄像头地址修改后调用） */
    private fun rebuildRtsp(url: String) {
        startRtsp(url)
    }

    /** SDK 初始化（参照 HomeActivity 模式） */
    private fun initSdk() {
        try {
            RCSDKManager.initSDK(this, object : SDKManagerCallBack {
                override fun onRcConnected() {
                    Log.i(TAG, "遥控器已连接")
                    rcConnected = true
                    robotLink.listener = this@DetectMainActivity
                    robotLink.connect()
                    rcMonitor.listener = this@DetectMainActivity
                    rcMonitor.start()
                    // 信号质量监听（H12 为 GET 方式，其余为 LISTEN）
                    try {
                        KeyManager.cancelListen(signalListener)
                        KeyManager.listen(AirLinkKey.KeySignalQuality, signalListener)
                    } catch (e: Exception) {
                        Log.w(TAG, "信号监听注册失败: $e")
                    }
                    runOnUiThread {
                        drawerController.setSysInfo("已连接", RCSDKUtils.getDeviceType()?.name)
                        showToast("遥控器已连接，数传链路就绪")
                    }
                }

                override fun onRcConnectFail(e: SkyException?) {
                    Log.w(TAG, "遥控器连接失败: $e")
                    runOnUiThread { showToast("遥控器连接失败，进入模拟演示模式") }
                }

                override fun onRcDisconnect() {
                    Log.i(TAG, "遥控器断开")
                    rcConnected = false
                    rcMonitor.stop()
                    rcMonitor.listener = this@DetectMainActivity
                    robotLink.disconnect()
                    hasRcSample = false
                    horizontalAction = null
                    lastRcRelayOn = null
                    wheelDirection = 0
                    handler.removeCallbacks(speedStepRunnable)
                    runOnUiThread {
                        drawerController.setSysInfo("已断开", null)
                        showToast("遥控器已断开")
                    }
                }
            })
            RCSDKManager.setMainThreadCallBack(true)
            RCSDKManager.connectToRC()

        } catch (e: Exception) {
            Log.e(TAG, "SDK 初始化异常: $e")
            showToast("SDK 初始化失败，进入模拟演示模式")
        }
    }

    private fun bindControls() {
        btnMode.setOnClickListener { toggleMode() }
        btnStart.setOnClickListener { triggerMeasurement() }
        btnRec.setOnClickListener { toggleRecord() }
        btnEstop.setOnClickListener { emergencyStopAll() }
        findViewById<View>(R.id.btnShot).setOnClickListener { takePicture() }
        findViewById<View>(R.id.btnCurveSim).setOnClickListener { simulateCurveResult() }
    }

    /**
     * 模拟一次测量结果：随机生成阻值（合格/零值各半）并绘制配套曲线。
     * 仅用于验证曲线显示，不写入检测数据、不影响检测流程。
     */
    private fun simulateCurveResult() {
        val th = config.th.coerceAtLeast(1)
        val qualified = (0..1).random() == 1
        val value = if (qualified) th + (0..th * 3).random() else (0 until th).random()
        curveView.firePulse(config.kv)
        handler.postDelayed({ curveView.showResult(value, th) }, SIM_RESULT_DELAY_MS)
    }

    // =========================================================================
    //  DetectionEngine.Listener
    // =========================================================================

    override fun onPiecesReset() {
        runOnUiThread {
            adapter.setDualMode(config.isDual)
            applyDualLayout()
            adapter.notifyDataSetChanged()
            // 新一串开始：曲线回到参考波形
            curveView.reset()
        }
    }

    override fun onPiecesChanged(indices: List<Int>) {
        runOnUiThread {
            indices.forEach { i ->
                val pos = if (config.isDual) (i / 2) * 3 + (i % 2) + 1 else i
                adapter.notifyItemChanged(pos)
            }
        }
    }

    override fun onCurrentChanged(index: Int) {
        runOnUiThread {
            if (index < 0 || index >= engine.pieces.size) return@runOnUiThread
            // 自动模式推进到新片：重建流程浮窗步骤列表
            if (!config.isManual && engine.running && index != flowPiece) {
                flowPiece = index
                flowPanel.begin(false, engine.pieceName(index))
            }
            val pos = if (config.isDual) (index / 2) * 3 + (index % 2) + 1 else index
            rvPieces.smoothScrollToPosition(pos)
        }
    }

    override fun onStats(total: Int, done: Int, ok: Int, bad: Int) {
        runOnUiThread {
            tvTopDone.text = "已测 $done/$total"
            tvTopBad.text = "劣化 $bad"
            // 劣化数已由 tvTopBad 展示，此处只报合格数，避免同一指标重复
            tvOkBad.text = "合格 $ok"
        }
    }

    override fun onStatusChanged(status: DetectionEngine.Status) {
        runOnUiThread {
            when (status) {
                DetectionEngine.Status.IDLE -> {
                    statusBadge.setBackgroundResource(R.drawable.bg_badge_idle)
                    tvStatus.text = "非检测"
                    tvStatus.setTextColor(0xFF9FB3A8.toInt())
                    stopDotBlink()
                }
                DetectionEngine.Status.RUN -> {
                    statusBadge.setBackgroundResource(R.drawable.bg_badge_run)
                    tvStatus.text = "检测中"
                    tvStatus.setTextColor(0xFF3DDC84.toInt())
                    startDotBlink(false)
                }
                DetectionEngine.Status.ALARM -> {
                    statusBadge.setBackgroundResource(R.drawable.bg_badge_alarm)
                    tvStatus.text = "异常报警"
                    tvStatus.setTextColor(0xFFFF3B30.toInt())
                    startDotBlink(true)
                }
            }
        }
    }

    override fun onAlarm(message: String) {
        runOnUiThread {
            tvAlarm.text = message
            alarmBar.translationY = -dp(90).toFloat()
            alarmBar.animate().translationY(0f).setDuration(350).start()
            alarmHideRunnable?.let { handler.removeCallbacks(it) }
            val hide = Runnable {
                alarmBar.animate().translationY(-dp(90).toFloat()).setDuration(350).start()
            }
            alarmHideRunnable = hide
            handler.postDelayed(hide, DetectionEngine.ALARM_DURATION_MS)
        }
    }

    override fun onToast(message: String) {
        runOnUiThread { showToast(message) }
    }

    override fun onPulse(kv: Int) {
        runOnUiThread { curveView.firePulse(kv) }
    }

    /** 测量结束：按实测阻值生成配套高压冲击曲线（合格实线 / 零值虚线） */
    override fun onCurveResult(valueMohm: Int?, thresholdMohm: Int) {
        runOnUiThread {
            if (valueMohm == null) {
                curveView.showNoData()
            } else {
                curveView.showResult(valueMohm, thresholdMohm)
            }
        }
    }

    override fun onProbeState(extending: Boolean) {
        runOnUiThread { updateProbeText(extending) }
    }

    override fun onRunStateChanged(running: Boolean) {
        runOnUiThread {
            if (running) {
                ivStart.setImageResource(R.drawable.ic_pause)
                tvStart.text = "停止检测"
                tvStart.setTextColor(0xFFFF3B30.toInt())
                btnStart.setBackgroundResource(R.drawable.bg_ctl_pill_stop)
            } else {
                ivStart.setImageResource(R.drawable.ic_play)
                tvStart.text = if (config.isManual) "检测当前片" else "开始检测"
                tvStart.setTextColor(0xFF3DDC84.toInt())
                btnStart.setBackgroundResource(R.drawable.bg_ctl_pill_main)
                // 流程浮窗收尾：全部测完置完成，否则进行中步骤标失败
                if (engine.pieces.isNotEmpty() &&
                    engine.pieces.all { it.state == Piece.STATE_OK || it.state == Piece.STATE_BAD }
                ) {
                    flowPanel.complete()
                } else {
                    flowPanel.stop("已停止")
                }
            }
        }
    }

    // =========================================================================
    //  RCInputMonitor.Listener（手柄显示与机器人动作映射）
    // =========================================================================

    /**
     * 通道值变化回调（仅在有通道变化时触发，H16 LISTEN / 其余机型 100ms 轮询）。
     * @param channels 全量通道值；@param changed 本次发生变化的通道下标集合
     */
    override fun onChannels(channels: IntArray, changed: Set<Int>) {
        // 回调可能来自 SDK 采集线程，统一切到主线程处理
        runOnUiThread {
            channels.forEachIndexed { idx, value ->
                if (idx >= channelChips.size) return@forEachIndexed
                val chip = channelChips[idx]
                chip.text = "${RCInputMonitor.channelName(idx)} $value"
                if (idx in changed) {
                    chip.isActivated = true
                    handler.postDelayed({ chip.isActivated = false }, 700)
                }
            }
            handleRcControls(channels, changed)
        }
    }

    /**
     * 将 RC 通道值转换为动作。
     * 左摇杆/G-S 拨杆/拨轮/定位键为模拟量，按电平解析（横移方向、手动自动模式、电机调速、继电器开关）；
     * 其余按键（L1/L2/R1/相机/测量/急停）为翻转量，每按一次在 1050↔1950 间切换，
     * 只要通道值发生变化（1050→1950 或 1950→1050 均算）即触发一次对应动作。
     */
    private fun handleRcControls(channels: IntArray, changed: Set<Int>) {
        val firstSample = !hasRcSample
        hasRcSample = true

        // 首次连接只采集状态并下发横移停止，避免连接瞬间误触发按键动作
        if (firstSample) {
            lastRcManualMode = parseRcManualMode(rcChannelValue(channels, RCInputMonitor.CH_MODE_SWITCH))
            lastRcRelayOn = parseRcRelayOn(rcChannelValue(channels, RCInputMonitor.CH_LOCATE))
            // 首帧只记录拨轮方向不调速，避免连接瞬间拨轮恰好偏置时误改速度
            wheelDirection = parseWheelDirection(rcChannelValue(channels, RCInputMonitor.CH_WHEEL))
            updateHorizontalMotor(WHSDControlBoardProtocol.MOTOR_ACTION_STOP)
            return
        }

        // G-S 拨杆：低档手动 / 高档自动（电平）
        val manualMode = parseRcManualMode(rcChannelValue(channels, RCInputMonitor.CH_MODE_SWITCH))
        if (manualMode != null && manualMode != lastRcManualMode) {
            lastRcManualMode = manualMode
            applyDetectionMode(manualMode, fromRc = true)
        }

        // 定位键：继电器开关（电平）高位开 / 低位关，中位保持
        val relayOn = parseRcRelayOn(rcChannelValue(channels, RCInputMonitor.CH_LOCATE))
        if (relayOn != null && relayOn != lastRcRelayOn) {
            // 发送成功才缓存状态，失败时后续通道变化还会重新尝试发送
            if (robotLink.send(WHSDControlBoardProtocol.setRelay(relayOn))) {
                lastRcRelayOn = relayOn
                showToast(if (relayOn) "继电器已打开" else "继电器已关闭")
            }
        }

        // 拨轮：上一次运动电机的速度增减（高位+1 低位-1，按住连续调节，回中停止）
        val wheelDir = parseWheelDirection(rcChannelValue(channels, RCInputMonitor.CH_WHEEL))
        if (wheelDir != wheelDirection) {
            wheelDirection = wheelDir
            handler.removeCallbacks(speedStepRunnable)
            if (wheelDir != 0) {
                adjustMotorSpeed(wheelDir)
                handler.postDelayed(speedStepRunnable, SPEED_STEP_INTERVAL_MS)
            }
        }

        // 左摇杆：横移电机左/右/回中停止（电平）
        val direction = parseHorizontalDirection(rcChannelValue(channels, RCInputMonitor.CH_LEFT_STICK_X))
        if (engine.running && !config.isManual) {
            // 自动检测运行中：摇杆介入则停止自动流程，回中则交由引擎控制行走
            if (direction != 0) {
                engine.stopRun(false)
                showToast("手动介入，已停止自动检测")
                updateHorizontalMotor(
                    if (direction > 0) WHSDControlBoardProtocol.MOTOR_ACTION_FORWARD
                    else WHSDControlBoardProtocol.MOTOR_ACTION_BACKWARD
                )
            }
        } else {
            // 摇杆回中仅停止横移：自动行走只由检测流程驱动，拨杆切自动不启动行走
            val action = when {
                direction > 0 -> WHSDControlBoardProtocol.MOTOR_ACTION_FORWARD
                direction < 0 -> WHSDControlBoardProtocol.MOTOR_ACTION_BACKWARD
                else -> WHSDControlBoardProtocol.MOTOR_ACTION_STOP
            }
            updateHorizontalMotor(action)
        }

        // 翻转按键：通道值变化即触发一次（急停优先全停）
        if (RCInputMonitor.CH_ESTOP in changed) emergencyStopAll()
        if (RCInputMonitor.CH_L1 in changed) moveServo(config.servoInner, "内测")
        if (RCInputMonitor.CH_L2 in changed) moveServo(config.servoOuter, "外侧")
        if (RCInputMonitor.CH_R1 in changed) moveServo(config.servoReset, "复位")
        if (RCInputMonitor.CH_CAMERA in changed) takePicture()
        if (RCInputMonitor.CH_MEASURE in changed) triggerMeasurement()
    }

    private fun rcChannelValue(channels: IntArray, channel: Int): Int =
        channels.getOrElse(channel) {
            if (channel == RCInputMonitor.CH_LEFT_STICK_X ||
                channel == RCInputMonitor.CH_MODE_SWITCH ||
                channel == RCInputMonitor.CH_LOCATE ||
                channel == RCInputMonitor.CH_WHEEL
            ) RC_PWM_CENTER else 0
        }

    /** 低档=手动，高档=自动，中位保持当前模式 */
    private fun parseRcManualMode(value: Int): Boolean? = when {
        value == 0 || value == 1 -> value == 0
        value < RC_PWM_CENTER - 200 -> true
        value > RC_PWM_CENTER + 200 -> false
        else -> null
    }

    /** 定位键继电器：高位=开，低位=关，中位保持当前状态 */
    private fun parseRcRelayOn(value: Int): Boolean? = when {
        value == 0 || value == 1 -> value == 1
        value > RC_PWM_CENTER + 200 -> true
        value < RC_PWM_CENTER - 200 -> false
        else -> null
    }

    /** 返回 -1 左移、0 回中、1 右移 */
    private fun parseHorizontalDirection(value: Int): Int = when {
        value == 0 || value == 1 -> value
        value > RC_PWM_CENTER + RC_PWM_DEAD_ZONE -> 1
        value < RC_PWM_CENTER - RC_PWM_DEAD_ZONE -> -1
        else -> 0
    }

    /** 拨轮方向：高位=+1 加速，低位=-1 减速，中位=0 保持（兼容 0/1 数字量） */
    private fun parseWheelDirection(value: Int): Int = when {
        value == 0 || value == 1 -> value * 2 - 1
        value > RC_PWM_CENTER + 200 -> 1
        value < RC_PWM_CENTER - 200 -> -1
        else -> 0
    }

    /** 拨轮调速：速度档±1（协议仅 0低/1中/2高）并按新速度重发上一次运动的电机 */
    private fun adjustMotorSpeed(delta: Int) {
        val newSpeed = (motorSpeed + delta)
            .coerceIn(WHSDControlBoardProtocol.SPEED_LOW, WHSDControlBoardProtocol.SPEED_HIGH)
        if (newSpeed == motorSpeed) return
        motorSpeed = newSpeed
        if (lastMotorGroup >= 0) {
            robotLink.send(WHSDControlBoardProtocol.motorRun(
                lastMotorGroup, lastMotorEnable, lastMotorAction, newSpeed
            ))
        }
        val name = when (newSpeed) {
            WHSDControlBoardProtocol.SPEED_LOW -> "低速"
            WHSDControlBoardProtocol.SPEED_HIGH -> "高速"
            else -> "中速"
        }
        showToast("电机速度：$name")
    }

    private fun updateHorizontalMotor(action: Int, force: Boolean = false) {
        if (horizontalAction == action && !force) return
        val speed = if (action == WHSDControlBoardProtocol.MOTOR_ACTION_STOP) 0 else motorSpeed
        val sent = robotLink.send(WHSDControlBoardProtocol.motorRun(
            WHSDControlBoardProtocol.MOTOR_GROUP_WALKING,
            HORIZONTAL_MOTOR_ENABLE,
            action,
            speed
        ))
        // 未连接或写入失败时不缓存动作，后续通道变化还会重新尝试发送
        if (sent) {
            horizontalAction = action
            // 记录上一次运动的电机（停止不算），供拨轮调速按新速度重发
            if (action != WHSDControlBoardProtocol.MOTOR_ACTION_STOP) {
                lastMotorGroup = WHSDControlBoardProtocol.MOTOR_GROUP_WALKING
                lastMotorEnable = HORIZONTAL_MOTOR_ENABLE
                lastMotorAction = action
            }
        }
    }

    /** 上位机侧到位等待超时：固件超时退出（配置）+ 余量；超时=0（不超时退出）时用固定兜底 */
    private fun autoWalkArriveWaitMs(): Long =
        if (config.walkTimeout > 0) config.walkTimeout + AUTO_WALK_ARRIVE_MARGIN_MS
        else AUTO_WALK_NO_TIMEOUT_FALLBACK_MS

    /** 舵机按角度定位（0x05 扩展帧：角度 + 探针速度），不参与拨轮调速 */
    private fun moveServo(angle: Int, position: String) {
        robotLink.send(WHSDControlBoardProtocol.motorRunWithAngle(
            WHSDControlBoardProtocol.MOTOR_GROUP_SERVO,
            SERVO_MOTOR_ENABLE,
            WHSDControlBoardProtocol.MOTOR_ACTION_FORWARD,
            angle,
            config.probe
        ))
        showToast("舵机前往$position 位置（$angle°）")
    }

    /** 测量按钮与屏幕开始按钮共用：手动单片测量，自动启停连续检测 */
    private fun triggerMeasurement() {
        if (engine.running) {
            if (!config.isManual) {
                engine.stopRun(false)
                robotLink.send(WHSDControlBoardProtocol.sensorStopDetect(0))
                showToast("已停止检测")
            }
            return
        }
        // 检测开启帧（0x11）由真实数据源在每片 measure 时下发，此处不重复发送
        flowPiece = engine.cur
        // 已测完时 cur 越界，引擎会先重建片列表，此处标签兜底
        val label = if (engine.cur < engine.pieces.size) engine.pieceName(engine.cur) else "第 1 片"
        flowPanel.begin(config.isManual, label)
        engine.onMainButton()
    }

    /** 数传重连、退出页面和急停共用：停止检测、传感器、射线机和全部电机 */
    private fun stopDetectionAndRobot() {
        robotLink.send(WHSDControlBoardProtocol.stopXRay())
        robotLink.send(WHSDControlBoardProtocol.sensorStopDetect(0))
        val stopped = robotLink.send(WHSDControlBoardProtocol.motorRun(
            WHSDControlBoardProtocol.MOTOR_GROUP_ALL,
            0xFF,
            WHSDControlBoardProtocol.MOTOR_ACTION_STOP,
            0
        ))
        robotLink.send(WHSDControlBoardProtocol.motorStopAll())
        // 与 C++ DeviceBreak / 固件参考编码保持一致
        robotLink.send(WHSDControlBoardProtocol.motorBrakeAll())
        if (stopped) horizontalAction = WHSDControlBoardProtocol.MOTOR_ACTION_STOP
        // 全停后清除“上一次运动电机”，防止拨轮调速意外重发运动指令
        lastMotorGroup = -1
        engine.stopRun(false)
    }

    /** 急停：停止检测、传感器、射线机和全部电机，并执行全刹车 */
    private fun emergencyStopAll() {
        stopDetectionAndRobot()
        showToast(if (robotLink.isConnected) "已急停：全部动作停止" else "已停止检测，但数传未连接，设备急停指令未送达")
    }

    // =========================================================================
    //  RobotLink.Listener
    // =========================================================================

    override fun onLinkStateChanged(connected: Boolean) {
        runOnUiThread {
            if (connected) {
                // 重连后先强制全停，不恢复断链前的电机动作，等待用户重新操作
                stopDetectionAndRobot()
            } else {
                horizontalAction = null
                autoWalkConfigured = false
                autoArrivalPending = null
                lastWalkingStatus = -1
                handler.removeCallbacks(autoWalkTimeout)
                engine.stopRun(false)
                // 升级中途断链：发 0x0C 退出 OTA 并结束会话
                otaSession?.abort("数传链路断开")
            }
            drawerController.setSysInfo(if (connected) "已连接" else "已断开", null)
        }
    }

    override fun onRobotData(text: String) {
        Log.d(TAG, "机器人数据: $text")
    }

    /** 0x00 心跳：电量/固件/电源/射线机状态显示，并识别自动行走到位 */
    override fun onHeartBeat(hb: DeviceHeartBeat) {
        runOnUiThread {
            // 机器人电量（Byte16）
            robotLink.updateRobotBattery(hb.battery)
            batRobot.percent = hb.battery
            tvBatRobot.text = "${hb.battery}%"
            // 固件版本缓存一份供报告导出使用
            firmwareText = hb.firmwareText()
            // 固件版本 + 链路详情（电源/射线机状态）回填系统信息页
            val power = if (hb.mainPower == 1) "开" else "关"
            val xray = when (hb.xRayStatus) {
                0 -> "空闲"; 1 -> "延时中"; 2 -> "完成"; 3 -> "故障"; else -> "未知"
            }
            drawerController.setRobotHeartbeat(
                hb.firmwareText(),
                "数传 心跳正常 · 电源$power · 射线机$xray"
            )
            // 总电源继电器状态同步（与定位键缓存一致）
            lastRcRelayOn = hb.mainPower == 1
            // 自动行走到位识别
            handleAutoWalkArrival(hb)
        }
    }

    /** 心跳行走电机状态跳变到 7（自动行走到位）时，停止行走并触发检测 */
    private fun handleAutoWalkArrival(hb: DeviceHeartBeat) {
        val status = hb.walkingMotors[0].status
        val prev = lastWalkingStatus
        lastWalkingStatus = status
        val pending = autoArrivalPending ?: return
        if (status == WALK_STATUS_ARRIVED && prev != WALK_STATUS_ARRIVED) {
            autoArrivalPending = null
            handler.removeCallbacks(autoWalkTimeout)
            flowPanel.mark(FlowPanel.WALK_ARRIVE, FlowPanel.State.DONE, "到位")
            flowPanel.mark(FlowPanel.WALK, FlowPanel.State.DONE, "已停止")
            robotLink.send(WHSDControlBoardProtocol.motorRun(
                WHSDControlBoardProtocol.MOTOR_GROUP_WALKING,
                HORIZONTAL_MOTOR_ENABLE,
                WHSDControlBoardProtocol.MOTOR_ACTION_STOP,
                0
            ))
            horizontalAction = WHSDControlBoardProtocol.MOTOR_ACTION_STOP
            pending.invoke()
        }
    }

    /** 0x0F 绝缘子 X 值：回填真实测量结果 */
    override fun onZeroValue(megaOhm: Float) {
        runOnUiThread { engine.onRobotXValue(megaOhm) }
    }

    /** 0x11 传感器反馈（状态/电量/结果），记录日志供调试 */
    override fun onSensorData(data: WHSDControlBoardProtocol.SensorData) {
        Log.d(TAG, "传感器反馈 index=${data.sensorIndex} cmd=${data.cmd} value=${data.value}")
    }

    /** 0x06 电机故障：告警并停止检测 */
    override fun onMotorFault(motorType: Int, motorIndex: Int, status: Int) {
        runOnUiThread {
            onAlarm("电机故障：类型$motorType 编号$motorIndex 状态$status")
            if (engine.running) engine.stopRun(false)
        }
    }

    /** 0x08 继电器状态反馈：同步定位键缓存 */
    override fun onRelayState(on: Boolean) {
        runOnUiThread { lastRcRelayOn = on }
    }

    /** 0x1A 舵机到位反馈：完成探针门控回调（result=1 正常到位，0 超时未到位） */
    override fun onServoArrival(fb: WHSDControlBoardProtocol.ServoArrivalFeedback) {
        Log.d(TAG, "舵机到位 result=${fb.result} target=${fb.targetPos} actual=${fb.actualPos} arrived=${fb.isArrived}")
        runOnUiThread {
            val cb = probeArrivalPending ?: return@runOnUiThread
            probeArrivalPending = null
            handler.removeCallbacks(probeArriveTimeout)
            flowPanel.mark(FlowPanel.PROBE_ARRIVE,
                if (fb.result == 1) FlowPanel.State.DONE else FlowPanel.State.FAILED,
                if (fb.result == 1) "到位" else "超时未到位")
            cb(fb.result == 1)
        }
    }

    /** 0x18 自动行走配置应答（调试日志） */
    override fun onAutoWalkAnswer(ans: WHSDControlBoardProtocol.AutoWalkAnswer) {
        Log.d(TAG, "自动行走配置应答 sub=${ans.subCmd} ok=${ans.isSuccess} continue=${ans.continueWalkMs} timeout=${ans.timeoutExitMs}")
    }

    /** 0x0A 进入 OTA 应答：0失败 1成功(继续心跳) 2成功(暂停心跳) */
    override fun onOtaEnterAck(result: Int) {
        otaSession?.onEnterAck(result)
    }

    /** 0x0B OTA 单包应答：仅当序号与当前包一致才推进下一包 */
    override fun onOtaPackAck(result: Int, packIndex: Long) {
        otaSession?.onPackAck(result, packIndex)
    }

    /** 0x0C 退出 OTA 应答：仅记录日志，不判定升级结果（固件传输完成即结束） */
    override fun onOtaExitAck(result: Int) {
        Log.d(TAG, "OTA 退出应答 result=$result（不判定升级结果，以设备重启后实际版本为准）")
    }

    // =========================================================================
    //  DrawerController.Callback
    // =========================================================================

    override fun currentConfig(): DetectConfig = config

    override fun onConfigSaved(cfg: DetectConfig, resetPieces: Boolean) {
        config = cfg
        persistConfig(cfg)
        // 下拉框改档后立即生效：后续行走指令按新序号配速，拨轮继续在其上微调
        motorSpeed = cfg.motor
        // 行走参数可能已改：重置下发标志，下次自动行走首次运动时重发 0x18
        autoWalkConfigured = false
        engine.updateConfig(cfg)
        updateTopInfo()
        updateModeButton()
        if (resetPieces) adapter.notifyDataSetChanged()
    }

    override fun onCamSourceChanged(url: String) {
        config.camUrl = url
        persistConfig(config)
        rebuildRtsp(url)
    }

    override fun onRobotIpChanged(ip: String) {
        config.rbtIp = ip
        persistConfig(config)
    }

    /**
     * 保存参数到外部公共目录（与安装目录解耦，卸载重装后仍保留）。
     * 外部写入失败时提示；Android 9 及以下缺写权限时先申请再重试。
     */
    private fun persistConfig(cfg: DetectConfig) {
        configSavedInRun = true
        if (configStore.save(cfg)) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingConfigSave = cfg
            configPermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        showToast("参数未能写入外部存储，卸载重装后将丢失")
    }

    /**
     * 启动时申请参数配置所需存储权限：
     * Android 9 及以下读写公共目录需写权限（隐含读权限），Android 10 及以上读取卸载前留下的配置需读权限。
     */
    private fun ensureConfigStoragePermission() {
        val permission = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            return
        }
        configPermissionLauncher.launch(permission)
    }

    /** 授权后按外部公共目录重新加载参数（卸载重装场景恢复配置）；用户已手动保存过则不覆盖 */
    private fun reloadConfigFromExternal() {
        if (configSavedInRun) return
        val loaded = configStore.load()
        if (loaded == config) return
        config = loaded
        motorSpeed = config.motor
        autoWalkConfigured = false
        // 重建片列表并刷新界面（onPiecesReset 会同步双联布局）
        engine.updateConfig(config)
        updateTopInfo()
        updateModeButton()
        showToast("已从外部存储恢复检测参数")
    }

    override fun showToast(msg: String) {
        toastHideRunnable?.let { handler.removeCallbacks(it) }
        customToast.text = msg
        customToast.animate().alpha(1f).setDuration(200).start()
        val hide = Runnable { customToast.animate().alpha(0f).setDuration(300).start() }
        toastHideRunnable = hide
        handler.postDelayed(hide, 2200)
    }

    override fun openReport() {
        ReportDialogFragment().show(supportFragmentManager, ReportDialogFragment.TAG)
    }

    override fun onOtaRequest(det: Boolean) {
        if (otaSession?.isActive == true) {
            showToast("已有固件升级进行中")
            return
        }
        if (!robotLink.isConnected) {
            showToast("数传未连接，无法升级固件")
            return
        }
        pendingOtaDet = det
        // 升级期间停掉检测与全部电机，避免与固件写入抢占链路
        stopDetectionAndRobot()
        drawerController.setOtaProgress(det, "请选择本地固件文件…", 0, true)
        otaFilePicker.launch("*/*")
    }

    /**
     * 按协议执行真实 OTA：检测模块走 0x01（经主控板转发升级检测模块），主控板走 0x00。
     * 固件按 128B 分包逐包下发，全部确认后发 0x0C 即结束，不等待也不判定升级结果。
     */
    private fun startOta(firmware: ByteArray, det: Boolean) {
        val name = if (det) "检测模块" else "主控模块"
        val target = if (det) WHSDControlBoardProtocol.OTA_TARGET_DETECT
        else WHSDControlBoardProtocol.OTA_TARGET_MAIN
        val session = OtaSession { frame -> robotLink.send(frame) }
        otaSession = session
        val started = session.start(firmware, target, object : OtaSession.Callback {
            override fun onProgress(state: Int, sentPacks: Int, totalPacks: Int, message: String) {
                val percent = if (totalPacks > 0) sentPacks * 100 / totalPacks else 0
                runOnUiThread { drawerController.setOtaProgress(det, "$name $message", percent, true) }
            }

            override fun onFinished(success: Boolean, message: String) {
                runOnUiThread {
                    // 模块应答 0x02 时协议层会暂停心跳应答，升级结束（含失败/中止）后必须恢复
                    robotLink.resumeHeartbeat()
                    if (success) {
                        // 固件已完整传输并发出 0x0C：不判定升级结果，界面直接恢复升级前状态
                        drawerController.setOtaProgress(det, "", 0, false)
                        Log.i(TAG, "$name 固件传输完成：$message")
                    } else {
                        drawerController.setOtaProgress(det, "$name 传输失败", 0, false)
                        showToast("$name 固件传输失败：$message")
                    }
                }
            }
        })
        if (!started) {
            otaSession = null
            drawerController.setOtaProgress(det, "", 0, false)
            showToast("升级任务启动失败")
        }
    }

    override fun onSdkDebugClick() {
        if (linkReleasedForDebug) return
        // 调试页会占用同一数传通道：先全停，留出短时间让 SDK 队列发出，再释放链路
        linkReleasedForDebug = true
        otaSession?.abort("进入调试页，升级已中止")
        stopDetectionAndRobot()
        handler.postDelayed({
            robotLink.disconnect()
            startActivity(Intent(this, HomeActivity::class.java))
        }, 200)
    }

    // =========================================================================
    //  ReportDialogFragment.Provider
    // =========================================================================

    override fun reportSubtitle(): String =
        "${config.lineName} #${config.towerNo} · ${config.phase} · " +
                (if (config.isDual) "双联 ${config.side}/${config.oppSide}" else config.side) +
                " · ${ReportDialogFragment.formatNow()}"

    override fun reportTotal(): Int = engine.pieces.size
    override fun reportOk(): Int = engine.pieces.count { it.state == Piece.STATE_OK }
    override fun reportBadCount(): Int = engine.badList.size
    override fun reportBadList(): List<BadRecord> = engine.badList.toList()
    override fun reportConfig(): DetectConfig = config

    override fun onExportReport(format: ReportExporter.Format) {
        pendingReportFormat = format
        ensureStoragePermission(ACTION_REPORT) { runReportExport(format) }
    }

    /**
     * 在主线程一次性取样报告数据，后台线程生成并保存文件。
     * 取样与生成分离，保证生成期间检测状态变化不影响报告内容。
     */
    private fun runReportExport(format: ReportExporter.Format) {
        pendingReportFormat = null
        val data = ReportData.snapshot(config, engine.pieces, engine.badList, firmwareText)
        setReportExporting(true, "正在生成 ${format.label} 报告…")
        mediaExecutor.execute {
            val result = ReportExporter.export(applicationContext, data, format)
            runOnUiThread {
                setReportExporting(false, null)
                showToast(result.message)
            }
        }
    }

    /** 回写报告弹窗的导出状态（弹窗已关闭时静默忽略） */
    private fun setReportExporting(busy: Boolean, message: String?) {
        (supportFragmentManager.findFragmentByTag(ReportDialogFragment.TAG) as? ReportDialogFragment)
            ?.setExporting(busy, message)
    }

    // =========================================================================
    //  控制按钮动作
    // =========================================================================

    /** 模式切换（对应 HTML modeBtn：自动 ↔ 手动） */
    private fun toggleMode() {
        if (engine.running) {
            showToast("检测运行中，请先停止再切换模式")
            return
        }
        applyDetectionMode(!config.isManual, fromRc = false)
    }

    /** 手动模式停止横移；自动模式行走由检测流程（引擎运动驱动）控制 */
    private fun applyDetectionMode(manual: Boolean, fromRc: Boolean) {
        if (engine.running) engine.stopRun(false)
        config.mode = if (manual) DetectConfig.MODE_MANUAL else DetectConfig.MODE_AUTO
        persistConfig(config)
        lastRcManualMode = manual
        updateModeButton()
        // 切换模式先停止横移；自动行走仅在点击“开始检测”后由引擎逐片驱动
        updateHorizontalMotor(WHSDControlBoardProtocol.MOTOR_ACTION_STOP)
        val source = if (fromRc) "G-S：" else ""
        showToast(if (manual) "${source}已切换至手动模式" else "${source}已切换至自动模式，点开始检测启动自动行走")
    }

    private fun updateModeButton() {
        if (config.isManual) {
            tvMode.text = "手动"
            tvMode.setTextColor(0xFFFFB340.toInt())
            btnMode.setBackgroundResource(R.drawable.bg_ctl_pill_manual)
        } else {
            tvMode.text = "自动"
            tvMode.setTextColor(0xFF9FB3A8.toInt())
            btnMode.setBackgroundResource(R.drawable.bg_ctl_pill)
        }
        // 同步开始按钮文案
        if (!engine.running) {
            tvStart.text = if (config.isManual) "检测当前片" else "开始检测"
        }
    }

    /** 录制当前 RTSP 拉流的 H264/H265 压缩帧，结束后发布到系统影片目录 */
    private fun toggleRecord() {
        if (isRecording) {
            finishRecording(true)
            return
        }
        ensureStoragePermission(ACTION_RECORD) { startRtspRecording() }
    }

    private fun startRtspRecording() {
        val player = rtspPlayer
        if (player == null || !rtspFrameReady) {
            showToast("RTSP 视频尚未就绪，无法录像")
            return
        }
        val file = createRecordingFile()
        if (file == null) {
            showToast("录像文件创建失败")
            return
        }
        val started = runCatching { player.startRecord(file.absolutePath) }.getOrDefault(false)
        if (!started) {
            file.delete()
            showToast("录像启动失败：视频编码信息尚未就绪或文件不可写")
            return
        }
        recordingFile = file
        updateRecordingUi(true)
        showToast("开始录像（RTSP 拉流数据）")
    }

    private fun createRecordingFile(): File? = runCatching {
        val directory = getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: File(filesDir, Environment.DIRECTORY_MOVIES)
        if (!directory.exists() && !directory.mkdirs()) return null
        val name = "VID_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.CHINA).format(Date())}.mp4"
        File(directory, name)
    }.getOrNull()

    private fun finishRecording(publish: Boolean) {
        val file = recordingFile ?: return
        recordingFile = null
        updateRecordingUi(false)
        rtspPlayer?.stopRecord()
        if (publish) {
            mediaExecutor.execute { publishRecording(file) }
        } else {
            file.delete()
        }
    }

    private fun updateRecordingUi(recording: Boolean) {
        isRecording = recording
        handler.removeCallbacks(recordTicker)
        if (recording) {
            recordStartTime = System.currentTimeMillis()
            btnRec.setBackgroundResource(R.drawable.bg_ctl_pill_rec_on)
            tvRec.text = "停止"
            tvRec.setTextColor(0xFFFF3B30.toInt())
            recTimer.visibility = View.VISIBLE
            handler.post(recordTicker)
        } else {
            btnRec.setBackgroundResource(R.drawable.bg_ctl_pill)
            tvRec.text = "录制"
            tvRec.setTextColor(0xFF9FB3A8.toInt())
            recTimer.visibility = View.GONE
        }
    }

    private fun publishRecording(file: File) {
        if (!file.exists() || file.length() <= 0L) {
            file.delete()
            runOnUiThread { showToast("录像文件为空，未保存") }
            return
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                publishRecordingToMediaStore(file)
            } else {
                publishRecordingToPublicDirectory(file)
            }
        }.onSuccess {
            file.delete()
            runOnUiThread { showToast("录像已保存：${file.name}") }
        }.onFailure { error ->
            Log.e(TAG, "录像发布失败: $error")
            runOnUiThread { showToast("录像发布失败，文件保留在应用目录") }
        }
    }

    private fun publishRecordingToMediaStore(file: File) {
        val resolver = contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$MEDIA_DIRECTORY")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore 插入失败")
        runCatching {
            val output = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("MediaStore 输出流打开失败")
            output.use { out -> file.inputStream().use { input -> input.copyTo(out) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) <= 0) {
                throw IllegalStateException("MediaStore 状态更新失败")
            }
        }.onFailure { error ->
            resolver.delete(uri, null, null)
            throw error
        }
    }

    private fun publishRecordingToPublicDirectory(file: File) {
        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            MEDIA_DIRECTORY
        )
        if (!directory.exists() && !directory.mkdirs()) throw IllegalStateException("影片目录创建失败")
        val target = File(directory, file.name)
        file.copyTo(target, overwrite = false)
        MediaScannerConnection.scanFile(
            applicationContext, arrayOf(target.absolutePath), arrayOf("video/mp4"), null
        )
    }

    /** 从当前 TextureView 渲染画面取图并保存，不再向 C10Pro 发送板载拍照指令 */
    private fun takePicture() {
        ensureStoragePermission(ACTION_CAPTURE) { captureRtspFrame() }
    }

    private fun captureRtspFrame() {
        if (!rtspFrameReady || !rtspTexture.isAvailable) {
            showToast("RTSP 画面尚未就绪，无法截图")
            return
        }
        val bitmap = runCatching { rtspTexture.bitmap }.getOrNull()
        if (bitmap == null || bitmap.isRecycled) {
            showToast("当前视频帧获取失败")
            return
        }
        flashView.animate().alpha(0.85f).setDuration(80).withEndAction {
            flashView.animate().alpha(0f).setDuration(150).start()
        }.start()
        val name = "IMG_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.CHINA).format(Date())}.jpg"
        mediaExecutor.execute {
            val saved = runCatching { saveBitmap(bitmap, name) }.getOrDefault(false)
            bitmap.recycle()
            runOnUiThread {
                showToast(if (saved) "截图已保存：$name" else "截图保存失败")
            }
        }
    }

    private fun saveBitmap(bitmap: Bitmap, name: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$MEDIA_DIRECTORY")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return false
            return runCatching {
                val output = resolver.openOutputStream(uri)
                    ?: throw IllegalStateException("MediaStore 输出流打开失败")
                output.use { if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) throw IllegalStateException("JPEG 编码失败") }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                if (resolver.update(uri, values, null, null) <= 0) {
                    throw IllegalStateException("MediaStore 状态更新失败")
                }
            }.onFailure {
                resolver.delete(uri, null, null)
            }.isSuccess
        }

        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            MEDIA_DIRECTORY
        )
        if (!directory.exists() && !directory.mkdirs()) return false
        val target = File(directory, name)
        target.outputStream().use { if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) return false }
        MediaScannerConnection.scanFile(
            applicationContext, arrayOf(target.absolutePath), arrayOf("image/jpeg"), null
        )
        return true
    }

    private fun ensureStoragePermission(actionCode: Int, action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        ) {
            action()
            return
        }
        if (pendingStorageAction != 0) return
        pendingStorageAction = actionCode
        storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    // =========================================================================
    //  UI 刷新辅助
    // =========================================================================

    private fun updateTopInfo() {
        tvTopLine.text = "线路 ${config.voltageLevel} ${config.lineName}"
        tvTopTower.text = "杆塔 #${config.towerNo}"
        tvPhase.text = config.phase
        // 相别已由 tvPhase 展示，此处只描述串布置，避免重复
        tvStrInfo.text = if (config.isDual) {
            "双联 ${config.side}/${config.oppSide}"
        } else {
            config.side
        }
        // 遥测条为单行三列（每列约 128dp），文案压缩至单行可容纳
        tvEnv.text = "环境 ${config.temp}℃ · ${config.humi}%RH · 风 ${config.wind}m/s"
        tvKvTh.text = "${config.kv}kV · 阈值 ${config.th}MΩ"
    }

    private fun updateProbeText(extending: Boolean) {
        if (extending) {
            tvProbe.text = "探针 伸出·接触"
            tvProbe.setTextColor(0xFFFFB340.toInt())
        } else {
            tvProbe.text = "探针 复位"
            tvProbe.setTextColor(0xFF9FB3A8.toInt())
        }
    }

    private fun updateSignalDisplay() {
        // 信号质量 0-100%，延迟与 dBm 为估算值（SDK 仅提供质量百分比）
        val delay = (120 - signalQuality).coerceIn(5, 200)
        val dbm = signalQuality / 2 - 100
        // 顶栏右侧空间有限，压缩为两行短文案
        tvSigLine1.text = "信号 $signalQuality% · ${delay}ms"
        tvSigLine2.text = "强度 ${dbm}dBm"
    }

    private fun startDotBlink(fast: Boolean) {
        dotAnimator?.cancel()
        dotAnimator = ObjectAnimator.ofFloat(statusDot, "alpha", 1f, 0.15f, 1f).apply {
            duration = if (fast) 600 else 1200
            repeatCount = ObjectAnimator.INFINITE
            start()
        }
    }

    private fun stopDotBlink() {
        dotAnimator?.cancel()
        dotAnimator = null
        statusDot.alpha = 1f
    }

    private fun dp(v: Int): Int = DpUtils.dp2px(this, v.toFloat())

    // =========================================================================
    //  返回键：先关抽屉
    // =========================================================================

    @Deprecated("Use OnBackPressedDispatcher")
    override fun onBackPressed() {
        if (drawerController.isOpen()) {
            drawerController.close()
        } else {
            super.onBackPressed()
        }
    }

    // =========================================================================
    //  生命周期
    // =========================================================================

    override fun onDestroy() {
        // 主动退出前先停止真实设备，再关闭 native muxer，最后释放播放器和数传链路
        stopDetectionAndRobot()
        finishRecording(true)
        super.onDestroy()
        // 取消无限动画（ObjectAnimator 走 Choreographer 通道，Handler.removeCallbacks 无法清除）
        dotAnimator?.cancel()
        dotAnimator = null
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}

        // 引擎与数据源
        engine.destroy()

        // 抽屉
        drawerController.destroy()

        // 固件升级会话
        otaSession?.release()

        // RC 按键采集
        rcMonitor.stop()

        // 信号监听
        try { KeyManager.cancelListen(signalListener) } catch (_: Exception) {}

        // 数传管道
        robotLink.disconnect()

        // 视频与媒体保存任务
        rtspPlayer?.stop()
        rtspPlayer = null
        mediaExecutor.shutdown()

        // 遥控器
        try { RCSDKManager.disconnectRC() } catch (_: Exception) {}
    }
}
