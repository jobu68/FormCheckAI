package com.liftanalyzer.ml

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.accurate.AccuratePoseDetectorOptions
import com.liftanalyzer.models.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.*

class VideoAnalyzer(private val context: Context) {

    companion object {
        private const val TAG = "VideoAnalyzer"
        private const val FRAME_STEP_MS = 66L          // ~15 fps analysis rate
        private const val MIN_LANDMARK_CONFIDENCE = 0.5f
    }

    private val poseDetector = PoseDetection.getClient(
        AccuratePoseDetectorOptions.Builder()
            .setDetectorMode(AccuratePoseDetectorOptions.SINGLE_IMAGE_MODE)
            .build()
    )

    var onProgress: ((Float) -> Unit)? = null

    // ─── Main entry point ─────────────────────────────────────────────────────

    suspend fun analyzeVideo(uri: Uri, liftType: LiftType): AnalysisResult =
        withContext(Dispatchers.Default) {

            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(context, uri)

            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLong() ?: 0L

            val frames = mutableListOf<FrameData>()
            var currentMs = 0L
            var frameIndex = 0

            while (currentMs <= durationMs) {
                onProgress?.invoke(currentMs.toFloat() / durationMs.toFloat())

                // OPTION_CLOSEST returns the frame at (or nearest to) this exact time. The earlier
                // OPTION_CLOSEST_SYNC only returns keyframes (often 1 per second), which gave many
                // duplicate frames and a skeleton that didn't match the frame shown on playback.
                val bitmap = retriever.getFrameAtTime(
                    currentMs * 1000L,
                    MediaMetadataRetriever.OPTION_CLOSEST
                )

                if (bitmap != null) {
                    val frameData = analyzeFrame(bitmap, frameIndex, currentMs, liftType)
                    if (frameData != null) frames.add(frameData)
                    bitmap.recycle()
                }

                currentMs += FRAME_STEP_MS
                frameIndex++
            }

            retriever.release()
            onProgress?.invoke(1f)
            buildResult(frames, liftType, durationMs)
        }

    // ─── Single frame ─────────────────────────────────────────────────────────

    private suspend fun analyzeFrame(
        bitmap: Bitmap,
        frameIndex: Int,
        timestampMs: Long,
        liftType: LiftType
    ): FrameData? {
        val inputImage = InputImage.fromBitmap(bitmap, 0)

        // Explicit <Pose?> type avoids "type mismatch / unresolved reference" errors
        val pose = suspendCancellableCoroutine<Pose?> { cont ->
            poseDetector.process(inputImage)
                .addOnSuccessListener { result -> cont.resume(result) }
                .addOnFailureListener { cont.resume(null) }
        } ?: return null

        val landmarks = pose.allPoseLandmarks
        if (landmarks.isEmpty()) return null

        val goodCount = landmarks.count { it.inFrameLikelihood > MIN_LANDMARK_CONFIDENCE }
        if (goodCount < 10) return null

        val lmMap  = landmarks.associateBy { it.landmarkType }
        val angles = extractAngles(lmMap)
        val normalizedLandmarks = landmarks.map {
            NormalizedLandmark(
                type       = it.landmarkType,
                x          = it.position.x / bitmap.width,
                y          = it.position.y / bitmap.height,
                likelihood = it.inFrameLikelihood
            )
        }

        val barPos = extractBarPosition(lmMap, bitmap.width.toFloat(), bitmap.height.toFloat(), frameIndex)
        val phase  = detectPhase(angles, liftType)

        return FrameData(
            frameIndex  = frameIndex,
            timestampMs = timestampMs,
            angles      = angles,
            barPosition = barPos,
            landmarks   = normalizedLandmarks,
            liftPhase   = phase
        )
    }

    // ─── Angle helpers ────────────────────────────────────────────────────────

    private fun extractAngles(lm: Map<Int, PoseLandmark>): JointAngles = JointAngles(
        kneeLeft      = angle3(lm[PoseLandmark.LEFT_HIP],       lm[PoseLandmark.LEFT_KNEE],      lm[PoseLandmark.LEFT_ANKLE]),
        kneeRight     = angle3(lm[PoseLandmark.RIGHT_HIP],      lm[PoseLandmark.RIGHT_KNEE],     lm[PoseLandmark.RIGHT_ANKLE]),
        hipLeft       = angle3(lm[PoseLandmark.LEFT_SHOULDER],  lm[PoseLandmark.LEFT_HIP],       lm[PoseLandmark.LEFT_KNEE]),
        hipRight      = angle3(lm[PoseLandmark.RIGHT_SHOULDER], lm[PoseLandmark.RIGHT_HIP],      lm[PoseLandmark.RIGHT_KNEE]),
        ankleLeft     = angle3(lm[PoseLandmark.LEFT_KNEE],      lm[PoseLandmark.LEFT_ANKLE],     lm[PoseLandmark.LEFT_FOOT_INDEX]),
        ankleRight    = angle3(lm[PoseLandmark.RIGHT_KNEE],     lm[PoseLandmark.RIGHT_ANKLE],    lm[PoseLandmark.RIGHT_FOOT_INDEX]),
        elbowLeft     = angle3(lm[PoseLandmark.LEFT_SHOULDER],  lm[PoseLandmark.LEFT_ELBOW],     lm[PoseLandmark.LEFT_WRIST]),
        elbowRight    = angle3(lm[PoseLandmark.RIGHT_SHOULDER], lm[PoseLandmark.RIGHT_ELBOW],    lm[PoseLandmark.RIGHT_WRIST]),
        shoulderLeft  = angle3(lm[PoseLandmark.LEFT_ELBOW],     lm[PoseLandmark.LEFT_SHOULDER],  lm[PoseLandmark.LEFT_HIP]),
        shoulderRight = angle3(lm[PoseLandmark.RIGHT_ELBOW],    lm[PoseLandmark.RIGHT_SHOULDER], lm[PoseLandmark.RIGHT_HIP]),
        spine         = spineAngle(lm),
        neck          = neckAngle(lm)
    )

    private fun angle3(a: PoseLandmark?, b: PoseLandmark?, c: PoseLandmark?): Float {
        if (a == null || b == null || c == null) return 0f
        val ba  = floatArrayOf(a.position.x - b.position.x, a.position.y - b.position.y)
        val bc  = floatArrayOf(c.position.x - b.position.x, c.position.y - b.position.y)
        val dot = ba[0] * bc[0] + ba[1] * bc[1]
        val mag = sqrt(ba[0].pow(2) + ba[1].pow(2)) * sqrt(bc[0].pow(2) + bc[1].pow(2))
        if (mag == 0f) return 0f
        return Math.toDegrees(acos((dot / mag).toDouble().coerceIn(-1.0, 1.0))).toFloat()
    }

    private fun spineAngle(lm: Map<Int, PoseLandmark>): Float {
        val ls = lm[PoseLandmark.LEFT_SHOULDER]  ?: return 0f
        val rs = lm[PoseLandmark.RIGHT_SHOULDER] ?: return 0f
        val lh = lm[PoseLandmark.LEFT_HIP]       ?: return 0f
        val rh = lm[PoseLandmark.RIGHT_HIP]      ?: return 0f
        val mx = (ls.position.x + rs.position.x) / 2f
        val my = (ls.position.y + rs.position.y) / 2f
        val hx = (lh.position.x + rh.position.x) / 2f
        val hy = (lh.position.y + rh.position.y) / 2f
        return Math.toDegrees(atan2(abs((mx - hx).toDouble()), abs((my - hy).toDouble()))).toFloat()
    }

    private fun neckAngle(lm: Map<Int, PoseLandmark>): Float {
        val nose = lm[PoseLandmark.NOSE]            ?: return 0f
        val ls   = lm[PoseLandmark.LEFT_SHOULDER]  ?: return 0f
        val rs   = lm[PoseLandmark.RIGHT_SHOULDER] ?: return 0f
        val mx   = (ls.position.x + rs.position.x) / 2f
        val my   = (ls.position.y + rs.position.y) / 2f
        return Math.toDegrees(atan2(
            abs((nose.position.x - mx).toDouble()),
            abs((nose.position.y - my).toDouble())
        )).toFloat()
    }

    // ─── Bar position (wrist midpoint) ────────────────────────────────────────

    private fun extractBarPosition(
        lm: Map<Int, PoseLandmark>,
        w: Float, h: Float,
        frameIndex: Int
    ): BarPosition? {
        val lw = lm[PoseLandmark.LEFT_WRIST]
        val rw = lm[PoseLandmark.RIGHT_WRIST]
        return when {
            lw != null && rw != null -> {
                val conf = (lw.inFrameLikelihood + rw.inFrameLikelihood) / 2f
                if (conf < MIN_LANDMARK_CONFIDENCE) null
                else BarPosition(
                    x = ((lw.position.x + rw.position.x) / 2f) / w,
                    y = ((lw.position.y + rw.position.y) / 2f) / h,
                    frameIndex = frameIndex, confidence = conf
                )
            }
            lw != null && lw.inFrameLikelihood > MIN_LANDMARK_CONFIDENCE ->
                BarPosition(lw.position.x / w, lw.position.y / h, frameIndex, lw.inFrameLikelihood)
            rw != null && rw.inFrameLikelihood > MIN_LANDMARK_CONFIDENCE ->
                BarPosition(rw.position.x / w, rw.position.y / h, frameIndex, rw.inFrameLikelihood)
            else -> null
        }
    }

    // ─── Phase detection ──────────────────────────────────────────────────────

    private var lastTrackedAngle = 180f

    private fun detectPhase(angles: JointAngles, liftType: LiftType): LiftPhase {
        val knee = (angles.kneeLeft + angles.kneeRight) / 2f
        val hip  = (angles.hipLeft  + angles.hipRight)  / 2f
        return when (liftType) {
            LiftType.SQUAT -> when {
                knee > 160f -> LiftPhase.LOCKOUT
                knee > 130f && knee < lastTrackedAngle -> LiftPhase.DESCENT
                knee < 100f -> LiftPhase.BOTTOM
                knee > 130f -> LiftPhase.ASCENT
                else -> LiftPhase.DESCENT
            }.also { lastTrackedAngle = knee }

            LiftType.DEADLIFT -> when {
                hip > 160f -> LiftPhase.LOCKOUT
                hip < 90f  -> LiftPhase.BOTTOM
                hip < lastTrackedAngle -> LiftPhase.DESCENT
                else -> LiftPhase.ASCENT
            }.also { lastTrackedAngle = hip }

            LiftType.OVERHEAD_PRESS -> {
                val elbow = (angles.elbowLeft + angles.elbowRight) / 2f
                when {
                    elbow > 160f -> LiftPhase.LOCKOUT
                    elbow < 80f  -> LiftPhase.BOTTOM
                    elbow < lastTrackedAngle -> LiftPhase.DESCENT
                    else -> LiftPhase.ASCENT
                }.also { lastTrackedAngle = elbow }
            }
        }
    }

    // ─── Build result ─────────────────────────────────────────────────────────

    private fun buildResult(
        frames: List<FrameData>,
        liftType: LiftType,
        durationMs: Long
    ): AnalysisResult {
        if (frames.isEmpty()) return AnalysisResult(
            liftType, 0, durationMs, emptyList(), null,
            listOf(FormIssue("No pose detected", "Ensure full body is visible in frame", Severity.ERROR)),
            0, 0, 0f, 0f, "No pose could be detected in the video."
        )

        val barPoints = frames.mapNotNull { it.barPosition }
        val barStats  = computeBarPathStats(barPoints)
        val issues    = analyzeForm(frames, liftType, barStats)
        val score     = computeScore(issues, barStats)
        val repCount  = countReps(frames)
        val minKnee   = frames.minOf { (it.angles.kneeLeft + it.angles.kneeRight) / 2f }
        val minHip    = frames.minOf { (it.angles.hipLeft  + it.angles.hipRight)  / 2f }

        return AnalysisResult(
            liftType     = liftType,
            totalFrames  = frames.size,
            durationMs   = durationMs,
            frames       = frames,
            barPathStats = barStats,
            issues       = issues,
            overallScore = score,
            repCount     = repCount,
            minKneeAngle = minKnee,
            minHipAngle  = minHip,
            summary      = buildSummary(liftType, repCount, score, minKnee, minHip, barStats)
        )
    }

    // ─── Bar path stats ───────────────────────────────────────────────────────

    private fun computeBarPathStats(points: List<BarPosition>): BarPathStats? {
        if (points.size < 3) return null
        val meanX      = points.map { it.x }.average().toFloat()
        val deviations = points.map { abs(it.x - meanX) }
        val maxDev     = (deviations.maxOrNull() ?: 0f) * 1000f
        val avgDev     = deviations.average().toFloat() * 1000f
        val vertTravel = (points.maxOf { it.y } - points.minOf { it.y }) * 1000f
        val horizWobble = points.zipWithNext().sumOf { (a, b) -> abs(a.x - b.x).toDouble() }.toFloat() * 1000f
        val velocities  = points.zipWithNext().map { (a, b) ->
            val dx = (b.x - a.x) * 1000f; val dy = (b.y - a.y) * 1000f
            sqrt(dx * dx + dy * dy) / (FRAME_STEP_MS / 1000f)
        }
        return BarPathStats(
            totalPoints             = points.size,
            maxDeviationPx          = maxDev,
            avgDeviationPx          = avgDev,
            totalVerticalTravelPx   = vertTravel,
            totalHorizontalWobblePx = horizWobble,
            pathScore               = (100f - (avgDev * 2f).coerceAtMost(100f)).toInt(),
            peakVelocityPxPerSec    = velocities.maxOrNull() ?: 0f,
            avgVelocityPxPerSec     = if (velocities.isEmpty()) 0f else velocities.average().toFloat(),
            idealPathX              = meanX
        )
    }

    // ─── Form analysis ────────────────────────────────────────────────────────

    private fun analyzeForm(
        frames: List<FrameData>,
        liftType: LiftType,
        barStats: BarPathStats?
    ): List<FormIssue> {
        val issues = mutableListOf<FormIssue>()
        when (liftType) {
            LiftType.SQUAT          -> issues.addAll(analyzeSquat(frames))
            LiftType.DEADLIFT       -> issues.addAll(analyzeDeadlift(frames))
            LiftType.OVERHEAD_PRESS -> issues.addAll(analyzeOHP(frames))
        }
        if (barStats != null) {
            issues.add(when {
                barStats.avgDeviationPx > 30f ->
                    FormIssue("Bar Path Deviation", "Bar drifted significantly (avg ${barStats.avgDeviationPx.toInt()}px). Keep bar over mid-foot.", Severity.ERROR)
                barStats.avgDeviationPx > 15f ->
                    FormIssue("Slight Bar Drift", "Minor bar path deviation. Focus on keeping bar close.", Severity.WARNING)
                else ->
                    FormIssue("Bar Path ✓", "Bar path is tight and vertical", Severity.GOOD)
            })
        }
        return issues
    }

    private fun analyzeSquat(frames: List<FrameData>): List<FormIssue> {
        val issues      = mutableListOf<FormIssue>()
        val minKnee     = frames.minOf { (it.angles.kneeLeft + it.angles.kneeRight) / 2f }
        val maxSpine    = frames.maxOf { it.angles.spine }
        val maxKneeDiff = frames.maxOf { abs(it.angles.kneeLeft - it.angles.kneeRight) }

        issues.add(when {
            minKnee > 110f     -> FormIssue("Shallow Depth", "Hip crease above parallel (${minKnee.toInt()}°). Aim for <90°.", Severity.ERROR)
            minKnee in 90f..110f -> FormIssue("Borderline Depth", "Just at parallel (${minKnee.toInt()}°). Go slightly deeper.", Severity.WARNING)
            else               -> FormIssue("Good Depth ✓", "Below parallel achieved (${minKnee.toInt()}°)", Severity.GOOD)
        })
        issues.add(when {
            maxSpine > 50f -> FormIssue("Excessive Forward Lean", "Torso reached ${maxSpine.toInt()}°. Chest up, elbows back.", Severity.ERROR)
            maxSpine > 35f -> FormIssue("Slight Forward Lean", "Torso at ${maxSpine.toInt()}°. Brace tighter.", Severity.WARNING)
            else           -> FormIssue("Torso Angle ✓", "Upright torso maintained", Severity.GOOD)
        })
        if (maxKneeDiff > 20f)
            issues.add(FormIssue("Knee Asymmetry", "Left/right difference of ${maxKneeDiff.toInt()}° — possible valgus. Push knees out.", Severity.ERROR))
        else if (maxKneeDiff > 10f)
            issues.add(FormIssue("Minor Knee Asymmetry", "Slight left/right difference (${maxKneeDiff.toInt()}°).", Severity.WARNING))
        return issues
    }

    private fun analyzeDeadlift(frames: List<FrameData>): List<FormIssue> {
        val issues       = mutableListOf<FormIssue>()
        val maxSpine     = frames.maxOf { it.angles.spine }
        val lockoutFrames = frames.filter { it.liftPhase == LiftPhase.LOCKOUT }
        val minHip       = frames.minOf { (it.angles.hipLeft + it.angles.hipRight) / 2f }

        issues.add(when {
            maxSpine > 40f -> FormIssue("Rounded Back", "Spine rounded to ${maxSpine.toInt()}° — injury risk. Brace hard, chest up.", Severity.ERROR)
            maxSpine > 25f -> FormIssue("Slight Rounding", "Some rounding (${maxSpine.toInt()}°). Tighten lats.", Severity.WARNING)
            else           -> FormIssue("Back Position ✓", "Neutral spine maintained", Severity.GOOD)
        })
        if (lockoutFrames.isNotEmpty()) {
            val avgSpine = lockoutFrames.map { it.angles.spine }.average().toFloat()
            issues.add(if (avgSpine > 15f)
                FormIssue("Incomplete Lockout", "Not fully upright at top (${avgSpine.toInt()}°). Drive hips through.", Severity.WARNING)
            else FormIssue("Lockout ✓", "Full hip extension achieved", Severity.GOOD))
        }
        if (minHip > 100f)
            issues.add(FormIssue("Hip Hinge Depth", "Hip hinge shallow (${minHip.toInt()}°) — may be squatting. Hinge more.", Severity.WARNING))
        return issues
    }

    private fun analyzeOHP(frames: List<FrameData>): List<FormIssue> {
        val issues        = mutableListOf<FormIssue>()
        val maxSpine      = frames.maxOf { it.angles.spine }
        val lockoutFrames = frames.filter { it.liftPhase == LiftPhase.LOCKOUT }
        val maxElbowDiff  = frames.maxOf { abs(it.angles.elbowLeft - it.angles.elbowRight) }

        issues.add(when {
            maxSpine > 25f -> FormIssue("Lumbar Arch", "Back arching ${maxSpine.toInt()}°. Squeeze glutes, brace core.", Severity.ERROR)
            maxSpine > 12f -> FormIssue("Slight Arch", "Minor lumbar extension (${maxSpine.toInt()}°). Tighten core.", Severity.WARNING)
            else           -> FormIssue("Core Position ✓", "Neutral spine throughout", Severity.GOOD)
        })
        if (lockoutFrames.isNotEmpty()) {
            val avgElbow = lockoutFrames.map { (it.angles.elbowLeft + it.angles.elbowRight) / 2f }.average().toFloat()
            issues.add(if (avgElbow < 155f)
                FormIssue("Incomplete Lockout", "Arms at ${avgElbow.toInt()}° at top. Press to full extension.", Severity.ERROR)
            else FormIssue("Lockout ✓", "Full overhead lockout (${avgElbow.toInt()}°)", Severity.GOOD))
        }
        if (maxElbowDiff > 20f)
            issues.add(FormIssue("Uneven Press", "Elbow difference of ${maxElbowDiff.toInt()}°. Balance pressing force.", Severity.WARNING))
        return issues
    }

    // ─── Rep counting ─────────────────────────────────────────────────────────

    private fun countReps(frames: List<FrameData>): Int {
        var reps = 0; var inRep = false; var prevPhase = LiftPhase.UNKNOWN
        for (frame in frames) {
            if (frame.liftPhase == LiftPhase.DESCENT && !inRep) inRep = true
            if (frame.liftPhase == LiftPhase.LOCKOUT && inRep && prevPhase != LiftPhase.LOCKOUT) { reps++; inRep = false }
            prevPhase = frame.liftPhase
        }
        return reps.coerceAtLeast(if (frames.isNotEmpty()) 1 else 0)
    }

    private fun computeScore(issues: List<FormIssue>, barStats: BarPathStats?): Int {
        var score = 100
        for (issue in issues) score -= when (issue.severity) { Severity.ERROR -> 18; Severity.WARNING -> 7; Severity.GOOD -> 0 }
        barStats?.let { score = (score + it.pathScore) / 2 }
        return score.coerceIn(0, 100)
    }

    private fun buildSummary(liftType: LiftType, reps: Int, score: Int, minKnee: Float, minHip: Float, barStats: BarPathStats?) =
        buildString {
            appendLine("${liftType.displayName} — $reps rep(s) — Score: $score/100")
            if (liftType == LiftType.SQUAT)    appendLine("Deepest knee: ${minKnee.toInt()}°")
            if (liftType == LiftType.DEADLIFT) appendLine("Lowest hip: ${minHip.toInt()}°")
            barStats?.let { appendLine("Bar path score: ${it.pathScore}/100 · Drift: ${it.avgDeviationPx.toInt()}px avg") }
        }

    fun release() = poseDetector.close()
}
