package com.liftanalyzer.overlay

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import com.liftanalyzer.models.*
import kotlin.math.abs

class SkeletonOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var frameData: FrameData? = null
    private var barHistory: List<BarPosition> = emptyList()
    private var barStats: BarPathStats? = null

    private var showIdealPath        = true
    private var showAngleLabels      = true
    private var showBarPath          = true
    private var showDeviationShading = true

    // ─── Paints ───────────────────────────────────────────────────────────────

    private val bonePaintGood  = strokePaint("#00E676", 8f)
    private val bonePaintWarn  = strokePaint("#FFC107", 8f)
    private val bonePaintError = strokePaint("#FF5252", 8f)

    private val jointRingGood  = strokePaint("#00E676", 3f)
    private val jointRingError = strokePaint("#FF5252", 3f)
    private val jointFill      = fillPaint("#FFFFFF")

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CCFFFFFF"); style = Paint.Style.STROKE; strokeWidth = 2.5f
    }
    private val angleTextBg = fillPaint("#BB000000")
    private val angleTextP  = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 30f; textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }

    private val barTrailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val barDotCurrent = fillPaint("#FFAB40")
    private val idealPaint    = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8000BCD4"); style = Paint.Style.STROKE; strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
    }
    private val deviationFill = fillPaint("#33FF5252").also { it.style = Paint.Style.FILL }

    private val hudBg = fillPaint("#CC000000")
    private val hudText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 22f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    }
    private val phaseText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E676"); textSize = 26f
        textAlign = Paint.Align.RIGHT; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }
    private val spinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 22f; textAlign = Paint.Align.RIGHT
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }

    // ─── Skeleton bone connections (ML Kit landmark indices) ──────────────────

    private val bones = listOf(
        // Torso
        0 to 11, 11 to 12, 11 to 23, 12 to 24, 23 to 24,
        // Left arm
        11 to 13, 13 to 15,
        // Right arm
        12 to 14, 14 to 16,
        // Left leg
        23 to 25, 25 to 27, 27 to 31, 27 to 29,
        // Right leg
        24 to 26, 26 to 28, 28 to 32, 28 to 30,
        // Head
        0 to 11, 0 to 12
    )

    private val keyJoints = setOf(0, 11, 12, 13, 14, 23, 24, 25, 26, 27, 28)

    // ─── Public API ───────────────────────────────────────────────────────────

    fun setFrame(frame: FrameData, allBarPositions: List<BarPosition>, stats: BarPathStats?) {
        frameData  = frame
        barHistory = allBarPositions.filter { it.frameIndex <= frame.frameIndex }
        barStats   = stats
        invalidate()
    }

    fun setOptions(idealPath: Boolean, angles: Boolean, barPath: Boolean, deviation: Boolean) {
        showIdealPath = idealPath; showAngleLabels = angles
        showBarPath   = barPath;   showDeviationShading = deviation
        invalidate()
    }

    fun clear() { frameData = null; barHistory = emptyList(); invalidate() }

    /**
     * Tell the overlay the pixel size of the video frame being shown underneath it.
     * The video is letterboxed (fit-center) inside this view, so landmark coordinates
     * (normalised 0..1 of the *video frame*) must be mapped into that inner rectangle,
     * not stretched across the whole view.
     */
    fun setVideoSize(videoW: Int, videoH: Int) {
        if (videoW <= 0 || videoH <= 0) return
        if (videoW == this.videoW && videoH == this.videoH) return
        this.videoW = videoW; this.videoH = videoH
        invalidate()
    }

    private var videoW = 0
    private var videoH = 0

    /** The area of this view actually covered by the video (same maths as ImageView.ScaleType.FIT_CENTER). */
    private fun videoRect(): RectF {
        if (videoW <= 0 || videoH <= 0 || width == 0 || height == 0)
            return RectF(0f, 0f, width.toFloat(), height.toFloat())
        val scale = minOf(width.toFloat() / videoW, height.toFloat() / videoH)
        val dw = videoW * scale
        val dh = videoH * scale
        val left = (width - dw) / 2f
        val top  = (height - dh) / 2f
        return RectF(left, top, left + dw, top + dh)
    }

    private fun mapX(nx: Float, r: RectF = videoRect()) = r.left + nx * r.width()
    private fun mapY(ny: Float, r: RectF = videoRect()) = r.top  + ny * r.height()

    // ─── Drawing ──────────────────────────────────────────────────────────────

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val frame = frameData ?: return
        val lmMap = frame.landmarks.associateBy { it.type }
        val good  = frame.angles.spine < 25f

        drawSkeleton(canvas, lmMap, good)
        if (showAngleLabels)      drawAngleLabels(canvas, lmMap, frame)
        if (showBarPath) {
            if (showDeviationShading) drawDeviation(canvas)
            if (showIdealPath)        drawIdealPath(canvas)
            drawBarTrail(canvas)
        }
        drawHUD(canvas, frame)
    }

    private fun drawSkeleton(canvas: Canvas, lmMap: Map<Int, NormalizedLandmark>, good: Boolean) {
        val bp = if (good) bonePaintGood else bonePaintWarn
        val jp = if (good) jointRingGood else jointRingError
        val vr = videoRect()

        for ((a, b) in bones) {
            val la = lmMap[a] ?: continue; val lb = lmMap[b] ?: continue
            if (la.likelihood < 0.4f || lb.likelihood < 0.4f) continue
            canvas.drawLine(mapX(la.x, vr), mapY(la.y, vr), mapX(lb.x, vr), mapY(lb.y, vr), bp)
        }
        for ((type, lm) in lmMap) {
            if (lm.likelihood < 0.4f) continue
            val px = mapX(lm.x, vr); val py = mapY(lm.y, vr)
            val r  = if (type in keyJoints) 11f else 6f
            canvas.drawCircle(px, py, r, jp)
            canvas.drawCircle(px, py, r * 0.45f, jointFill)
        }
    }

    private fun drawAngleLabels(canvas: Canvas, lmMap: Map<Int, NormalizedLandmark>, frame: FrameData) {
        fun label(type: Int, angle: Float, offX: Float = 50f) {
            val lm = lmMap[type] ?: return
            if (lm.likelihood < 0.5f || angle < 1f) return
            val px = mapX(lm.x); val py = mapY(lm.y)

            // Arc
            val r = 30f
            canvas.drawArc(RectF(px - r, py - r, px + r, py + r), -120f, -(angle - 60f), false, arcPaint)

            // Label
            val tx = px + offX; val text = "${angle.toInt()}°"
            val tw = angleTextP.measureText(text)
            canvas.drawRoundRect(RectF(tx - tw / 2f - 8f, py - 26f, tx + tw / 2f + 8f, py + 8f), 6f, 6f, angleTextBg)
            canvas.drawText(text, tx, py, angleTextP)
        }

        label(25, frame.angles.kneeLeft,  -55f)
        label(26, frame.angles.kneeRight,  55f)
        label(23, frame.angles.hipLeft,   -55f)
        label(24, frame.angles.hipRight,   55f)
        label(13, frame.angles.elbowLeft, -55f)
        label(14, frame.angles.elbowRight, 55f)
    }

    private fun drawIdealPath(canvas: Canvas) {
        val vr = videoRect()
        val ix = mapX(barStats?.idealPathX ?: return, vr)
        canvas.drawLine(ix, vr.top, ix, vr.bottom, idealPaint)
    }

    private fun drawDeviation(canvas: Canvas) {
        if (barHistory.size < 2) return
        val vr     = videoRect()
        val idealX = mapX(barStats?.idealPathX ?: return, vr)
        val path   = Path()
        val pts    = barHistory.map { PointF(mapX(it.x, vr), mapY(it.y, vr)) }
        path.moveTo(idealX, pts.first().y)
        pts.forEach { path.lineTo(it.x, it.y) }
        path.lineTo(idealX, pts.last().y)
        path.close()
        canvas.drawPath(path, deviationFill)
    }

    private fun drawBarTrail(canvas: Canvas) {
        if (barHistory.size < 2) return
        val vr  = videoRect()
        val pts = barHistory.map { PointF(mapX(it.x, vr), mapY(it.y, vr)) }
        for (i in 1 until pts.size) {
            val alpha = ((i.toFloat() / pts.size) * 220).toInt().coerceIn(30, 220)
            barTrailPaint.color = Color.argb(alpha, 255, 109, 0)
            canvas.drawLine(pts[i-1].x, pts[i-1].y, pts[i].x, pts[i].y, barTrailPaint)
        }
        val last = pts.last()
        canvas.drawCircle(last.x, last.y, 10f, barDotCurrent)
        canvas.drawCircle(last.x, last.y,  4f, jointFill)
    }

    private fun drawHUD(canvas: Canvas, frame: FrameData) {
        // Phase label — top right
        canvas.drawText(frame.liftPhase.name.replace('_', ' '), width - 16f, 44f, phaseText)

        // Bar path panel — top left
        barStats?.let { bp ->
            canvas.drawRoundRect(RectF(12f, 12f, 212f, 116f), 10f, 10f, hudBg)
            hudText.color = Color.parseColor("#FF6D00")
            canvas.drawText("BAR PATH", 22f, 36f, hudText)
            hudText.color = Color.WHITE; hudText.textSize = 19f
            canvas.drawText("Score: ${bp.pathScore}/100",         22f, 58f,  hudText)
            canvas.drawText("Drift: ${bp.avgDeviationPx.toInt()}px avg", 22f, 80f,  hudText)
            canvas.drawText("Peak: ${bp.peakVelocityPxPerSec.toInt()} px/s", 22f, 102f, hudText)
        }

        // Spine angle — bottom right
        spinePaint.color = when {
            frame.angles.spine < 20f -> Color.parseColor("#00E676")
            frame.angles.spine < 35f -> Color.parseColor("#FFC107")
            else                     -> Color.parseColor("#FF5252")
        }
        canvas.drawText("Spine: ${frame.angles.spine.toInt()}°", width - 16f, height - 16f, spinePaint)
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    private fun strokePaint(hex: String, w: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor(hex); style = Paint.Style.STROKE
        strokeWidth = w; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private fun fillPaint(hex: String) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor(hex); style = Paint.Style.FILL
    }
}
