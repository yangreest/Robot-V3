package com.skydroid.insulatordetect.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * 高压冲击检测波形自绘控件（复刻《图 A.2 典型的高压冲击检测波形示意图》）：
 * 纵轴为加压幅值 0~80kV，横轴为加压时间 0~100ms。
 *
 * - 合格绝缘子（高压冲击曲线）画绿色实线：峰值在 55~70kV 之间随机，阻值越大曲线顶部越平；
 * - 零值绝缘子画红色虚线：峰值不超过 30kV，阻值越小衰减越快、越早回到 0。
 *
 * 起始界面留白（只有坐标轴）；每次测量结果返回后按实测阻值重新生成曲线（[showResult]），
 * 并从左到右实时扫出。
 */
class CurveView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        /** 纵轴上限 kV（图 A.2 为 0~80） */
        private const val MAX_KV = 80f
        /** 横轴上限 ms（图 A.2 为 0~100） */
        private const val MAX_MS = 100f
        /** 采样点数：1ms 一个采样点 */
        private const val SAMPLES = 101
        /** 曲线实时生成（从左向右扫出）耗时 */
        private const val SWEEP_MS = 900L
        /** 零值曲线峰值上限 kV */
        private const val ZERO_PEAK_MAX = 30f
        /** 合格曲线峰值范围 kV */
        private const val OK_PEAK_MIN = 55f
        private const val OK_PEAK_MAX = 70f
        /** 上升沿时间常数 ms（约 4ms 内冲到峰值） */
        private const val TAU_RISE = 1.1f
        /** 合格曲线顶部跌落时间常数 ms */
        private const val TAU_DECAY = 70f
        /** 合格 / 零值曲线的峰值时刻 ms */
        private const val OK_PEAK_MS = 4.5f
        private const val ZERO_PEAK_MS = 3.5f
    }

    /** 一条波形：samples[i] 为第 i ms 时的加压幅值（kV） */
    private class Wave(
        val samples: FloatArray,
        /** 零值绝缘子为虚线，合格绝缘子为实线 */
        val dashed: Boolean,
        val peakKv: Float,
        val peakMs: Float
    )

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6040A08.toInt() }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33789687
        strokeWidth = 1f
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC9FB3A8.toInt()
        strokeWidth = 1f * density
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC9FB3A8.toInt()
        textSize = 7f * scaledDensity
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x999FB3A8.toInt()
        textSize = 7f * scaledDensity
    }
    private val markBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC0A100D.toInt()
        style = Paint.Style.FILL
    }
    /** 合格绝缘子：绿色实线 */
    private val okPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF3DDC84.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    /** 零值绝缘子：红色虚线 */
    private val zeroPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF3B30.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeJoin = Paint.Join.ROUND
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 3f * density), 0f)
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val markDotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 7f * scaledDensity
    }
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 8f * scaledDensity
    }

    private val path = Path()

    private var wave: Wave? = null
    /** 曲线扫出进度 0..1 */
    private var progress = 1f
    /** 顶部状态说明；未测量时为空（起始界面留白） */
    private var caption: String? = null
    private var captionColor = 0xCC9FB3A8.toInt()
    private var animator: ValueAnimator? = null

    // 绘图区（onDraw 内按控件尺寸刷新）
    private var plotL = 0f
    private var plotT = 0f
    private var plotR = 0f
    private var plotB = 0f

    /** 开始一次冲击测量：清空上一条曲线，等待阻值结果（对应 firePulse） */
    fun firePulse(kv: Int) {
        animator?.cancel()
        wave = null
        progress = 1f
        caption = "测量中 · 冲击 ${kv}kV"
        captionColor = 0xFFFFB340.toInt()
        invalidate()
    }

    /**
     * 按实测阻值生成配套曲线并实时扫出。
     * 阻值 ≥ 阈值按合格绝缘子画实线（峰值 55~70kV 随机，阻值越大越平）；
     * 阻值 < 阈值按零值绝缘子画虚线（峰值 ≤30kV，阻值越小越快回到 0）。
     */
    fun showResult(resistanceMohm: Int, thresholdMohm: Int) {
        val qualified = resistanceMohm >= thresholdMohm
        // 每次测量换随机种子：合格曲线峰值在 55~70kV 间随机
        val seed = (SystemClock.uptimeMillis() and 0x7FFFFFFF).toInt()
        wave = if (qualified) {
            buildOkWave(resistanceMohm, thresholdMohm, seed)
        } else {
            buildZeroWave(resistanceMohm, thresholdMohm, seed)
        }
        caption = "实测 $resistanceMohm MΩ · ${if (qualified) "合格" else "零值"}"
        captionColor = if (qualified) 0xFF3DDC84.toInt() else 0xFFFF3B30.toInt()
        startSweep()
    }

    /** 测量超时/失败：无阻值可画，曲线区留白 */
    fun showNoData() {
        animator?.cancel()
        wave = null
        progress = 1f
        caption = "未取到阻值"
        captionColor = 0xFFFFB340.toInt()
        invalidate()
    }

    /** 清空曲线回到起始留白状态（重建片列表时调用） */
    fun reset() {
        animator?.cancel()
        wave = null
        progress = 1f
        caption = null
        invalidate()
    }

    private fun startSweep() {
        animator?.cancel()
        progress = 0f
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SWEEP_MS
            interpolator = LinearInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    // =========================================================================
    //  波形生成
    // =========================================================================

    /**
     * 合格绝缘子波形：陡升到峰值后缓慢回落。
     * 峰值在 55~70kV 间随机；阻值从阈值到 4 倍阈值映射为 0..1，
     * 阻值越大 100ms 内的总跌落越小（11kV → 2.5kV），曲线顶部越平。
     */
    private fun buildOkWave(resMohm: Int, thMohm: Int, seed: Int): Wave {
        val rnd = Random(seed)
        val pk = (OK_PEAK_MIN + rnd.nextFloat() * (OK_PEAK_MAX - OK_PEAK_MIN))
            .coerceIn(OK_PEAK_MIN, OK_PEAK_MAX)
        val th = max(1, thMohm)
        val ratio = ((resMohm - th).toFloat() / (th * 3f)).coerceIn(0f, 1f)
        val totalDrop = 11f - 8.5f * ratio
        val riseNorm = 1f - exp(-OK_PEAK_MS / TAU_RISE)
        val decayNorm = 1f - exp(-(MAX_MS - OK_PEAK_MS) / TAU_DECAY)
        val p1 = rnd.nextFloat() * 6.283f
        val p2 = rnd.nextFloat() * 6.283f
        val samples = FloatArray(SAMPLES) { i ->
            val t = i.toFloat()
            val base = if (t < OK_PEAK_MS) {
                pk * (1f - exp(-t / TAU_RISE)) / riseNorm
            } else {
                pk - totalDrop * (1f - exp(-(t - OK_PEAK_MS) / TAU_DECAY)) / decayNorm
            }
            // 轻微纹波模拟真实采样抖动，起点处收敛到 0
            val ripple = (0.18f * sin(t * 0.9f + p1) + 0.1f * sin(t * 2.3f + p2)) * min(1f, t / 3f)
            (base + ripple).coerceIn(0f, MAX_KV)
        }
        return Wave(samples, dashed = false, peakKv = pk, peakMs = OK_PEAK_MS)
    }

    /**
     * 零值绝缘子波形：陡升到峰值后指数衰减回 0。
     * 峰值随阻值升高但始终 ≤30kV；衰减时间常数 6~45ms，阻值越小越快回到 0。
     */
    private fun buildZeroWave(resMohm: Int, thMohm: Int, seed: Int): Wave {
        val rnd = Random(seed)
        val th = max(1, thMohm)
        val ratio = (resMohm.toFloat() / th).coerceIn(0f, 1f)
        val pk = (6f + 24f * ratio + rnd.nextFloat() * 2f - 1f)
            .coerceIn(4f, ZERO_PEAK_MAX)
        val tc = 6f + 39f * ratio
        val riseNorm = 1f - exp(-ZERO_PEAK_MS / TAU_RISE)
        val p1 = rnd.nextFloat() * 6.283f
        val p2 = rnd.nextFloat() * 6.283f
        val samples = FloatArray(SAMPLES) { i ->
            val t = i.toFloat()
            val base = if (t < ZERO_PEAK_MS) {
                pk * (1f - exp(-t / TAU_RISE)) / riseNorm
            } else {
                // 减去尾部残余，使曲线能真正落到 0
                max(0f, pk * exp(-(t - ZERO_PEAK_MS) / tc) - 0.6f)
            }
            val ripple = (0.22f * sin(t * 1.1f + p1) + 0.12f * sin(t * 2.7f + p2)) * min(1f, t / 3f)
            (base + ripple).coerceIn(0f, ZERO_PEAK_MAX)
        }
        return Wave(samples, dashed = true, peakKv = pk, peakMs = ZERO_PEAK_MS)
    }

    // =========================================================================
    //  绘制
    // =========================================================================

    private fun xOf(ms: Float): Float = plotL + ms / MAX_MS * (plotR - plotL)

    private fun yOf(kv: Float): Float = plotB - kv / MAX_KV * (plotB - plotT)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // 左侧留给纵轴标题与刻度，底部留给横轴刻度与标题，顶部留给状态说明行
        plotL = 26f * density
        plotR = w - 6f * density
        plotT = 18f * density
        plotB = h - 24f * density
        if (plotR - plotL < 20f * density || plotB - plotT < 20f * density) return

        drawFrame(canvas)

        // 起始/无结果时不画曲线（留白）；零值红色虚线、合格绿色实线
        val cur = wave
        if (cur != null) {
            val paint = if (cur.dashed) zeroPaint else okPaint
            drawWave(canvas, cur, progress, paint, if (progress < 1f) headPaint else null)
            if (progress >= cur.peakMs / MAX_MS) drawPeakMark(canvas, cur)
        }

        drawCaption(canvas)
    }

    /** 网格、坐标轴、刻度与轴标题 */
    private fun drawFrame(canvas: Canvas) {
        var kv = 10f
        while (kv < MAX_KV) {
            val y = yOf(kv)
            canvas.drawLine(plotL, y, plotR, y, gridPaint)
            kv += 10f
        }
        var ms = 20f
        while (ms < MAX_MS) {
            val x = xOf(ms)
            canvas.drawLine(x, plotT, x, plotB, gridPaint)
            ms += 20f
        }
        canvas.drawLine(plotL, plotT, plotL, plotB, axisPaint)
        canvas.drawLine(plotL, plotB, plotR, plotB, axisPaint)

        val labelH = tickPaint.textSize * 0.8f
        // 纵轴刻度：空间够则每 10kV 标一个，否则每 20kV
        val stepKv = if ((plotB - plotT) / 8f >= labelH * 1.3f) 10f else 20f
        var v = 0f
        while (v <= MAX_KV) {
            val text = v.toInt().toString()
            val tw = tickPaint.measureText(text)
            canvas.drawText(text, plotL - 3f * density - tw, yOf(v) + labelH / 2f, tickPaint)
            v += stepKv
        }
        // 横轴刻度 0/20/40/60/80/100
        var t = 0f
        while (t <= MAX_MS) {
            val text = t.toInt().toString()
            val tw = tickPaint.measureText(text)
            canvas.drawText(text, xOf(t) - tw / 2f, plotB + 11f * density, tickPaint)
            t += 20f
        }
        // 轴标题：纵轴旋转 90°，横轴居中
        val yTitle = "加压幅值/kV"
        val ytw = titlePaint.measureText(yTitle)
        val cy = (plotT + plotB) / 2f
        canvas.save()
        canvas.rotate(-90f, 7f * density, cy)
        canvas.drawText(yTitle, 7f * density - ytw / 2f, cy + titlePaint.textSize * 0.36f, titlePaint)
        canvas.restore()
        val xTitle = "加压时间/ms"
        val xtw = titlePaint.measureText(xTitle)
        canvas.drawText(xTitle, (plotL + plotR) / 2f - xtw / 2f, plotB + 22f * density, titlePaint)
    }

    /** 绘制一条波形的前 progress 部分；headPaint 非空时在扫出端点画亮点 */
    private fun drawWave(canvas: Canvas, wave: Wave, progress: Float, paint: Paint, headPaint: Paint?) {
        val last = wave.samples.size - 1
        val upto = progress.coerceIn(0f, 1f) * last
        val full = upto.toInt()
        path.reset()
        for (i in 0..full) {
            val x = xOf(i.toFloat())
            val y = yOf(wave.samples[i])
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        var headX = xOf(full.toFloat())
        var headY = yOf(wave.samples[full])
        if (full < last) {
            val frac = upto - full
            val nx = xOf((full + 1).toFloat())
            val ny = yOf(wave.samples[full + 1])
            headX += (nx - headX) * frac
            headY += (ny - headY) * frac
            path.lineTo(headX, headY)
        }
        canvas.drawPath(path, paint)
        if (headPaint != null) canvas.drawCircle(headX, headY, 2.2f * density, headPaint)
    }

    /** 峰值标注（带深色衬底，避免压在曲线上看不清） */
    private fun drawPeakMark(canvas: Canvas, wave: Wave) {
        val x = xOf(wave.peakMs)
        val y = yOf(wave.peakKv)
        val color = if (wave.dashed) 0xFFFF3B30.toInt() else 0xFF3DDC84.toInt()
        canvas.drawCircle(x, y, 1.8f * density, markDotPaint.apply { this.color = color })
        val text = "峰值 %.1fkV".format(wave.peakKv)
        val tw = markPaint.measureText(text)
        val th = markPaint.textSize
        val tx = x + 4f * density
        val ty = y - 3f * density
        canvas.drawRect(tx - 2f * density, ty - th * 0.86f, tx + tw + 2f * density, ty + th * 0.2f, markBgPaint)
        markPaint.color = color
        canvas.drawText(text, tx, ty, markPaint)
    }

    /** 绘图区上方的状态说明行 */
    private fun drawCaption(canvas: Canvas) {
        val text = caption ?: return
        captionPaint.color = captionColor
        canvas.drawText(text, plotL, 12f * density, captionPaint)
    }
}
