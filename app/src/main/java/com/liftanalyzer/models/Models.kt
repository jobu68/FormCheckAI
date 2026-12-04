package com.liftanalyzer.models

// ─── Lift Types ───────────────────────────────────────────────────────────────

enum class LiftType(
    val displayName: String,
    val emoji: String,
    val description: String,
    val cameraHint: String
) {
    SQUAT(
        "Squat", "🏋️",
        "Full barbell back squat",
        "Place phone ~8ft away, side-on at hip height"
    ),
    DEADLIFT(
        "Deadlift", "💪",
        "Conventional or sumo deadlift",
        "Place phone ~8ft away, side-on at hip height"
    ),
    OVERHEAD_PRESS(
        "Overhead Press", "⬆️",
        "Standing barbell press",
        "Place phone ~6ft away, side-on at shoulder height"
    )
}

// ─── Joint Angles ─────────────────────────────────────────────────────────────

data class JointAngles(
    val kneeLeft: Float   = 0f,
    val kneeRight: Float  = 0f,
    val hipLeft: Float    = 0f,
    val hipRight: Float   = 0f,
    val ankleLeft: Float  = 0f,
    val ankleRight: Float = 0f,
    val elbowLeft: Float  = 0f,
    val elbowRight: Float = 0f,
    val shoulderLeft: Float  = 0f,
    val shoulderRight: Float = 0f,
    val spine: Float = 0f,
    val neck: Float  = 0f
)

// ─── Bar Path ─────────────────────────────────────────────────────────────────

data class BarPosition(
    val x: Float,
    val y: Float,
    val frameIndex: Int,
    val confidence: Float
)

data class BarPathStats(
    val totalPoints: Int,
    val maxDeviationPx: Float,
    val avgDeviationPx: Float,
    val totalVerticalTravelPx: Float,
    val totalHorizontalWobblePx: Float,
    val pathScore: Int,
    val peakVelocityPxPerSec: Float,
    val avgVelocityPxPerSec: Float,
    val idealPathX: Float
)

// ─── Per-Frame ────────────────────────────────────────────────────────────────

data class FrameData(
    val frameIndex: Int,
    val timestampMs: Long,
    val angles: JointAngles,
    val barPosition: BarPosition?,
    val landmarks: List<NormalizedLandmark>,
    val liftPhase: LiftPhase
)

data class NormalizedLandmark(
    val type: Int,
    val x: Float,
    val y: Float,
    val likelihood: Float
)

enum class LiftPhase {
    SETUP, DESCENT, BOTTOM, ASCENT, LOCKOUT, UNKNOWN
}

// ─── Form Issues ──────────────────────────────────────────────────────────────

enum class Severity { GOOD, WARNING, ERROR }

data class FormIssue(
    val title: String,
    val description: String,
    val severity: Severity,
    val frameRange: IntRange? = null
)

// ─── Full Result ──────────────────────────────────────────────────────────────

data class AnalysisResult(
    val liftType: LiftType,
    val totalFrames: Int,
    val durationMs: Long,
    val frames: List<FrameData>,
    val barPathStats: BarPathStats?,
    val issues: List<FormIssue>,
    val overallScore: Int,
    val repCount: Int,
    val minKneeAngle: Float,
    val minHipAngle: Float,
    val summary: String
)
