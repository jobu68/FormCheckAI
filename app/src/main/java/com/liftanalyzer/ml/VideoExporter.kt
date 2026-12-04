package com.liftanalyzer.ml

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.media.*
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.liftanalyzer.models.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.*

/** Which overlay layers get burned into an exported video. Mirrors the on-screen toggles. */
data class OverlayOptions(
    val skeleton: Boolean  = true,
    val angles: Boolean    = true,
    val barTrace: Boolean  = true,   // master switch: trail + current dot + bar-path HUD
    val idealLine: Boolean = true,   // only drawn when barTrace is on
    val deviation: Boolean = true    // only drawn when barTrace is on
)

class VideoExporter(private val context: Context) {

    companion object {
        private const val TAG       = "VideoExporter"
        private const val MIME_TYPE = "video/avc"
        private const val FRAME_RATE       = 15
        private const val I_FRAME_INTERVAL = 1
        private const val BIT_RATE         = 4_000_000
    }

    var onProgress: ((Float) -> Unit)? = null

    /** Copies the untouched source video into the gallery (Movies/LiftAnalyzer). */
    suspend fun saveOriginal(sourceUri: Uri): Uri? = withContext(Dispatchers.IO) {
        saveToGallery("LiftAnalyzer_original") { out ->
            val input = context.contentResolver.openInputStream(sourceUri)
                ?: throw IllegalStateException("Cannot open source video")
            input.use { it.copyTo(out) }
        }
    }

    /** Renders the analysed video with the chosen overlay layers burned in and saves it to the gallery. */
    suspend fun export(
        sourceUri: Uri,
        result: AnalysisResult,
        options: OverlayOptions = OverlayOptions()
    ): Uri? =
        withContext(Dispatchers.IO) {

            if (result.frames.isEmpty()) return@withContext null

            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, sourceUri)
            } catch (e: Exception) {
                Log.e(TAG, "Cannot open source video", e); return@withContext null
            }

            val metaW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()  ?: 720
            val metaH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1280
            // Width/height metadata are the *unrotated* size, but the frames we draw come back upright.
            // Portrait phone videos are stored as landscape + 90°/270° rotation, so swap to match the frames.
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val swap = rotation == 90 || rotation == 270
            val rawW = if (swap) metaH else metaW
            val rawH = if (swap) metaW else metaH
            val encW = (rawW / 2) * 2
            val encH = (rawH / 2) * 2

            val tempFile = File(context.cacheDir, "la_export_${System.currentTimeMillis()}.mp4")

            try {
                val format = MediaFormat.createVideoFormat(MIME_TYPE, encW, encH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)
                }

                val codec = MediaCodec.createEncoderByType(MIME_TYPE)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val inputSurface = codec.createInputSurface()
                codec.start()

                val muxer       = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val bufferInfo  = MediaCodec.BufferInfo()
                val frameDurUs  = 1_000_000L / FRAME_RATE
                var presentUs   = 0L
                var trackIndex  = -1
                var muxerStarted = false

                val allBarPositions = result.frames.mapNotNull { it.barPosition }
                val renderer = FrameRenderer(encW, encH)

                result.frames.forEachIndexed { idx, frame ->
                    onProgress?.invoke(idx.toFloat() / result.frames.size * 0.9f)

                    val src = retriever.getFrameAtTime(
                        frame.timestampMs * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST
                    ) ?: return@forEachIndexed

                    val composited = renderer.render(src, frame, allBarPositions, result.barPathStats, encW, encH, options)
                    src.recycle()

                    val canvas = inputSurface.lockHardwareCanvas()
                    canvas.drawBitmap(composited, null, Rect(0, 0, encW, encH), null)
                    inputSurface.unlockCanvasAndPost(canvas)
                    composited.recycle()

                    presentUs += frameDurUs

                    // Drain encoder
                    var draining = true
                    while (draining) {
                        val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                        when {
                            outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> draining = false
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                trackIndex = muxer.addTrack(codec.outputFormat)
                                muxer.start(); muxerStarted = true
                            }
                            outIdx >= 0 -> {
                                val buf = codec.getOutputBuffer(outIdx)
                                if (buf != null && bufferInfo.size > 0 && muxerStarted &&
                                    bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    bufferInfo.presentationTimeUs = presentUs
                                    muxer.writeSampleData(trackIndex, buf, bufferInfo)
                                }
                                codec.releaseOutputBuffer(outIdx, false)
                                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) draining = false
                            }
                        }
                    }
                }

                // Signal end of stream
                codec.signalEndOfInputStream()
                var eosDraining = true
                while (eosDraining) {
                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> { /* wait */ }
                        outIdx >= 0 -> {
                            val buf = codec.getOutputBuffer(outIdx)
                            if (buf != null && bufferInfo.size > 0 && muxerStarted &&
                                bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                muxer.writeSampleData(trackIndex, buf, bufferInfo)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eosDraining = false
                        }
                        else -> { /* format change already handled */ }
                    }
                }

                codec.stop(); codec.release(); inputSurface.release()
                if (muxerStarted) muxer.stop()
                muxer.release()

            } catch (e: Exception) {
                Log.e(TAG, "Encoding error", e)
                retriever.release(); tempFile.delete()
                return@withContext null
            }

            retriever.release()
            onProgress?.invoke(0.95f)

            val uri = saveToGallery("LiftAnalyzer") { out ->
                FileInputStream(tempFile).use { it.copyTo(out) }
            }
            tempFile.delete()
            onProgress?.invoke(1f)
            uri
        }

    /** Inserts a new video into MediaStore and lets [writeTo] fill it. Returns the gallery Uri, or null on failure. */
    private fun saveToGallery(prefix: String, writeTo: (java.io.OutputStream) -> Unit): Uri? {
        val name   = "${prefix}_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/LiftAnalyzer")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        var uri: Uri? = null
        return try {
            uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("Cannot open gallery output")
            out.use { writeTo(it) }
            values.clear(); values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            Log.i(TAG, "Saved: $uri"); uri
        } catch (e: Exception) {
            Log.e(TAG, "Gallery save failed", e)
            uri?.let { runCatching { resolver.delete(it, null, null) } }   // don't leave a broken pending entry
            null
        }
    }
}

// ─── FrameRenderer ────────────────────────────────────────────────────────────
// Composites skeleton + bar path overlay onto a source Bitmap off the main thread.

internal class FrameRenderer(private val w: Int, private val h: Int) {

    private val bonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E676"); style = Paint.Style.STROKE
        strokeWidth = 6f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val jointRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E676"); style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val jointFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val angleText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 28f; textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }
    private val angleTextBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#BB000000"); style = Paint.Style.FILL
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 5f; strokeCap = Paint.Cap.ROUND
    }
    private val currentDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFAB40") }
    private val deviationFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33FF5252"); style = Paint.Style.FILL
    }
    private val idealPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8000BCD4"); style = Paint.Style.STROKE; strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
    }
    private val hudBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC000000"); style = Paint.Style.FILL
    }
    private val hudTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 22f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    }

    private val bones = listOf(
        0 to 11, 11 to 12,
        11 to 23, 12 to 24, 23 to 24,
        11 to 13, 13 to 15,
        12 to 14, 14 to 16,
        23 to 25, 25 to 27, 27 to 31, 27 to 29,
        24 to 26, 26 to 28, 28 to 32, 28 to 30
    )

    fun render(
        src: Bitmap,
        frame: FrameData,
        barHistory: List<BarPosition>,
        barStats: BarPathStats?,
        outW: Int, outH: Int,
        options: OverlayOptions = OverlayOptions()
    ): Bitmap {
        val out    = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawBitmap(src, null, Rect(0, 0, outW, outH), null)

        val lmMap = frame.landmarks.associateBy { it.type }

        // Skeleton
        if (options.skeleton) {
            for ((a, b) in bones) {
                val la = lmMap[a] ?: continue
                val lb = lmMap[b] ?: continue
                if (la.likelihood < 0.4f || lb.likelihood < 0.4f) continue
                canvas.drawLine(la.x * outW, la.y * outH, lb.x * outW, lb.y * outH, bonePaint)
            }
            for ((_, lm) in lmMap) {
                if (lm.likelihood < 0.4f) continue
                canvas.drawCircle(lm.x * outW, lm.y * outH, 9f, jointRing)
                canvas.drawCircle(lm.x * outW, lm.y * outH, 4f, jointFill)
            }
        }

        // Angle labels
        fun angleLabel(type: Int, angle: Float) {
            val lm = lmMap[type] ?: return
            if (lm.likelihood < 0.5f || angle < 1f) return
            val tx = lm.x * outW + 44f; val ty = lm.y * outH
            val t  = "${angle.toInt()}°"; val tw = angleText.measureText(t)
            canvas.drawRoundRect(RectF(tx - tw / 2f - 8f, ty - 26f, tx + tw / 2f + 8f, ty + 8f), 6f, 6f, angleTextBg)
            canvas.drawText(t, tx, ty, angleText)
        }
        if (options.angles) {
            angleLabel(25, frame.angles.kneeLeft);  angleLabel(26, frame.angles.kneeRight)
            angleLabel(23, frame.angles.hipLeft);   angleLabel(24, frame.angles.hipRight)
            angleLabel(13, frame.angles.elbowLeft); angleLabel(14, frame.angles.elbowRight)
        }

        // Bar path trace (master switch also hides ideal line, deviation shading and the bar HUD)
        if (options.barTrace) {
            val history = barHistory.filter { it.frameIndex <= frame.frameIndex }
            val pts = history.map { PointF(it.x * outW, it.y * outH) }

            // Deviation shading between the trace and the ideal vertical line
            if (options.deviation && pts.size >= 2 && barStats != null) {
                val idealX = barStats.idealPathX * outW
                val shade = Path().apply {
                    moveTo(idealX, pts.first().y)
                    pts.forEach { lineTo(it.x, it.y) }
                    lineTo(idealX, pts.last().y)
                    close()
                }
                canvas.drawPath(shade, deviationFill)
            }

            if (options.idealLine && barStats != null) {
                canvas.drawLine(barStats.idealPathX * outW, 0f, barStats.idealPathX * outW, outH.toFloat(), idealPaint)
            }

            if (pts.size >= 2) {
                for (i in 1 until pts.size) {
                    val alpha = ((i.toFloat() / pts.size) * 220).toInt().coerceIn(30, 220)
                    barPaint.color = Color.argb(alpha, 255, 109, 0)
                    canvas.drawLine(pts[i-1].x, pts[i-1].y, pts[i].x, pts[i].y, barPaint)
                }
                canvas.drawCircle(pts.last().x, pts.last().y, 10f, currentDot)
            }
        }

        // HUD
        barStats?.takeIf { options.barTrace }?.let { bp ->
            canvas.drawRoundRect(RectF(12f, 12f, 210f, 108f), 10f, 10f, hudBg)
            hudTxt.color = Color.parseColor("#FF6D00"); canvas.drawText("BAR PATH", 22f, 36f, hudTxt)
            hudTxt.color = Color.WHITE; hudTxt.textSize = 19f
            canvas.drawText("Score: ${bp.pathScore}/100", 22f, 58f, hudTxt)
            canvas.drawText("Drift: ${bp.avgDeviationPx.toInt()}px", 22f, 80f, hudTxt)
            canvas.drawText("Peak: ${bp.peakVelocityPxPerSec.toInt()} px/s", 22f, 102f, hudTxt)
        }

        // Phase label
        hudTxt.color = Color.parseColor("#00E676"); hudTxt.textSize = 24f
        hudTxt.textAlign = Paint.Align.RIGHT
        canvas.drawText(frame.liftPhase.name.replace('_', ' '), outW - 16f, 38f, hudTxt)
        hudTxt.textAlign = Paint.Align.LEFT

        return out
    }
}
