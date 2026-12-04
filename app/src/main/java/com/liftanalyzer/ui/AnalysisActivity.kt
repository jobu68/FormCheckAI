package com.liftanalyzer.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.liftanalyzer.coaching.ClaudeCoach
import com.liftanalyzer.databinding.ActivityAnalysisBinding
import com.liftanalyzer.ml.VideoAnalyzer
import com.liftanalyzer.ml.OverlayOptions
import com.liftanalyzer.ml.VideoExporter
import com.liftanalyzer.models.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AnalysisActivity : AppCompatActivity() {

    private lateinit var binding:   ActivityAnalysisBinding
    private lateinit var liftType:  LiftType
    private lateinit var videoUri:  Uri
    private lateinit var analyzer:  VideoAnalyzer
    private lateinit var exporter:  VideoExporter
    private lateinit var coach:     ClaudeCoach

    private var analysisResult: AnalysisResult? = null
    private var currentFrameIndex = 0
    private var playbackJob: Job? = null
    private var isPlaying  = false

    // ── Slow-mo ───────────────────────────────────────────────────────────────
    private var isSlowMo      = false
    private var playbackSpeed = 1.0f
    private val baseDelayMs   = 66L
    private val frameDelayMs  get() = (baseDelayMs / playbackSpeed.coerceAtLeast(0.05f)).toLong()

    // MediaMetadataRetriever is not thread-safe, and decoding a frame takes tens of ms, so every
    // use goes through this lock and runs on Dispatchers.IO — never on the main thread.
    private val retriever = MediaMetadataRetriever()
    private val retrieverLock = Mutex()
    private var frameJob: Job? = null            // latest scrub / step request (older ones get cancelled)
    private var barPositions: List<BarPosition> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding  = ActivityAnalysisBinding.inflate(layoutInflater)
        setContentView(binding.root)

        liftType = LiftType.valueOf(intent.getStringExtra("LIFT_TYPE") ?: LiftType.SQUAT.name)
        videoUri = Uri.parse(intent.getStringExtra("VIDEO_URI"))
        analyzer = VideoAnalyzer(this)
        exporter = VideoExporter(this)
        coach    = ClaudeCoach()

        binding.liftTitle.text = "${liftType.emoji} ${liftType.displayName} Analysis"
        binding.backBtn.setOnClickListener { finish() }

        setupOverlayToggles()
        setupSlowMoControls()
        setupExportButton()
        startAnalysis()
    }

    // ─── Analysis ─────────────────────────────────────────────────────────────

    private fun startAnalysis() {
        showLoading(true)
        analyzer.onProgress = { p ->
            runOnUiThread {
                binding.progressBar.progress = (p * 100).toInt()
                binding.progressText.text = "Analyzing… ${(p * 100).toInt()}%"
            }
        }
        lifecycleScope.launch {
            try {
                val result = analyzer.analyzeVideo(videoUri, liftType)
                analysisResult = result
                withContext(Dispatchers.IO) {
                    retrieverLock.withLock { retriever.setDataSource(this@AnalysisActivity, videoUri) }
                }
                runOnUiThread { onAnalysisComplete(result) }

                // Fetch Claude coaching report in background
                val tip = coach.getCoachingReport(result)
                if (tip != null) runOnUiThread { showCoachingTip(tip) }

            } catch (e: Exception) {
                runOnUiThread {
                    binding.errorText.text = "Analysis failed: ${e.message}"
                    binding.errorText.visibility = View.VISIBLE
                    showLoading(false)
                }
            }
        }
    }

    private fun onAnalysisComplete(result: AnalysisResult) {
        showLoading(false)
        binding.playbackSection.visibility = View.VISIBLE
        binding.resultsSection.visibility  = View.VISIBLE
        binding.exportButton.isEnabled       = true
        binding.saveOriginalButton.isEnabled = true
        barPositions = result.frames.mapNotNull { it.barPosition }   // computed once, not per frame

        setupSeekbar(result)
        setupPlaybackControls(result)
        showResults(result)
        if (result.frames.isNotEmpty()) showFrame(0, result)
    }

    // ─── Playback ─────────────────────────────────────────────────────────────

    private fun setupSeekbar(result: AnalysisResult) {
        binding.frameSeekbar.max = (result.frames.size - 1).coerceAtLeast(1)
        binding.frameSeekbar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) { stopPlayback(); showFrame(p, result) }
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }

    private fun setupPlaybackControls(result: AnalysisResult) {
        binding.playPauseButton.setOnClickListener { if (isPlaying) stopPlayback() else startPlayback(result) }
        binding.prevFrameButton.setOnClickListener { stopPlayback(); if (currentFrameIndex > 0) showFrame(currentFrameIndex - 1, result) }
        binding.nextFrameButton.setOnClickListener { stopPlayback(); if (currentFrameIndex < result.frames.size - 1) showFrame(currentFrameIndex + 1, result) }
        binding.rewindButton.setOnClickListener    { stopPlayback(); showFrame(0, result) }
    }

    private fun startPlayback(result: AnalysisResult) {
        isPlaying = true
        binding.playPauseButton.text = "⏸"
        frameJob?.cancel()
        playbackJob = lifecycleScope.launch {
            var prefetched: Deferred<Bitmap?>? = null
            for (i in currentFrameIndex until result.frames.size) {
                if (!isPlaying) break
                val started = SystemClock.elapsedRealtime()

                // Use the frame we started decoding during the last delay, or decode it now
                val bitmap = prefetched?.await() ?: fetchBitmap(result.frames[i].timestampMs)
                applyFrame(i, result, bitmap)

                // Start decoding the next frame in the background while we wait
                prefetched = if (i + 1 < result.frames.size)
                    async { fetchBitmap(result.frames[i + 1].timestampMs) } else null

                // Subtract time spent decoding so playback speed stays accurate
                val spent = SystemClock.elapsedRealtime() - started
                delay((frameDelayMs - spent).coerceAtLeast(0L))
            }
            isPlaying = false
            binding.playPauseButton.text = "▶"
        }
    }

    private fun stopPlayback() {
        isPlaying = false; playbackJob?.cancel()
        binding.playPauseButton.text = "▶"
    }

    /** Decode one video frame off the main thread. Returns null if it can't be read. */
    private suspend fun fetchBitmap(timestampMs: Long): Bitmap? = withContext(Dispatchers.IO) {
        try {
            retrieverLock.withLock {
                retriever.getFrameAtTime(timestampMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
            }
        } catch (e: Exception) { null }
    }

    /** Show a single frame (scrubbing / stepping). Cancels any earlier pending request so fast scrubbing stays responsive. */
    private fun showFrame(index: Int, result: AnalysisResult) {
        if (index < 0 || index >= result.frames.size) return
        currentFrameIndex = index
        frameJob?.cancel()
        frameJob = lifecycleScope.launch {
            val bitmap = fetchBitmap(result.frames[index].timestampMs)
            applyFrame(index, result, bitmap)
        }
    }

    /** Update image, skeleton and text together, once the bitmap is ready (runs on the main thread). */
    private fun applyFrame(index: Int, result: AnalysisResult, bitmap: Bitmap?) {
        if (index < 0 || index >= result.frames.size) return
        val frame = result.frames[index]
        currentFrameIndex = index
        binding.frameSeekbar.progress = index

        bitmap?.let {
            // Tell the overlay the video's pixel size so the skeleton lines up with the letterboxed image
            binding.skeletonOverlay.setVideoSize(it.width, it.height)
            binding.videoFrame.setImageBitmap(it)
        }

        binding.skeletonOverlay.setFrame(frame, barPositions, result.barPathStats)

        val t = frame.timestampMs / 1000f
        val speedTag = if (isSlowMo) " · ${String.format("%.2f", playbackSpeed)}x" else ""
        binding.frameInfoText.text =
            "Frame ${index + 1}/${result.frames.size}  ·  ${String.format("%.2f", t)}s  ·  ${frame.liftPhase.name}$speedTag"

        updateAnglePanel(frame.angles)
    }

    private fun updateAnglePanel(a: JointAngles) {
        binding.angleKneeL.text  = "L Knee:  ${a.kneeLeft.toInt()}°"
        binding.angleKneeR.text  = "R Knee:  ${a.kneeRight.toInt()}°"
        binding.angleHipL.text   = "L Hip:   ${a.hipLeft.toInt()}°"
        binding.angleHipR.text   = "R Hip:   ${a.hipRight.toInt()}°"
        binding.angleElbowL.text = "L Elbow: ${a.elbowLeft.toInt()}°"
        binding.angleElbowR.text = "R Elbow: ${a.elbowRight.toInt()}°"
        binding.angleSpine.text  = "Spine:   ${a.spine.toInt()}°"
        binding.angleNeck.text   = "Neck:    ${a.neck.toInt()}°"
        binding.angleSpine.setTextColor(when {
            a.spine < 20f -> Color.parseColor("#00E676")
            a.spine < 35f -> Color.parseColor("#FFC107")
            else          -> Color.parseColor("#FF5252")
        })
    }

    // ─── Slow-Mo ──────────────────────────────────────────────────────────────

    private fun setupSlowMoControls() {
        binding.speedSlider.min      = 5
        binding.speedSlider.max      = 100
        binding.speedSlider.progress = 100
        updateSpeedLabel()

        binding.slowMoButton.setOnClickListener {
            isSlowMo = !isSlowMo
            binding.speedControlPanel.visibility = if (isSlowMo) View.VISIBLE else View.GONE

            if (isSlowMo) {
                playbackSpeed = binding.speedSlider.progress / 100f
                binding.slowMoButton.text = "🐢 Slow Mo ON"
                binding.slowMoButton.setBackgroundColor(Color.parseColor("#FF6D00"))
            } else {
                playbackSpeed = 1.0f
                binding.slowMoButton.text = "🐢 Slow Mo"
                binding.slowMoButton.setBackgroundColor(Color.parseColor("#2E2E2E"))
            }
            updateSpeedLabel()
            if (isPlaying) { val r = analysisResult ?: return@setOnClickListener; stopPlayback(); startPlayback(r) }
        }

        binding.speedSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!isSlowMo || !fromUser) return
                playbackSpeed = (progress / 100f).coerceIn(0.05f, 1.0f)
                updateSpeedLabel()
                if (isPlaying) { val r = analysisResult ?: return; stopPlayback(); startPlayback(r) }
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }

    private fun updateSpeedLabel() {
        binding.speedLabel.text = "${String.format("%.2f", playbackSpeed)}x"
    }

    // ─── Export ───────────────────────────────────────────────────────────────

    /** The overlay layers currently switched on in the UI — the exported video matches what you see. */
    private fun currentOverlayOptions() = OverlayOptions(
        skeleton  = true,
        angles    = binding.toggleAngles.isChecked,
        barTrace  = binding.traceSwitch.isChecked,
        idealLine = binding.toggleIdealPath.isChecked,
        deviation = binding.toggleDeviation.isChecked
    )

    private fun setupExportButton() {
        binding.exportButton.isEnabled = false
        binding.saveOriginalButton.isEnabled = false

        // Save video with overlay (respects the trace on/off switch and other toggles)
        binding.exportButton.setOnClickListener {
            val result = analysisResult ?: return@setOnClickListener
            stopPlayback()
            val options = currentOverlayOptions()
            setSaveButtonsEnabled(false)
            binding.exportProgressBar.progress = 0
            binding.exportProgressBar.visibility = View.VISIBLE

            exporter.onProgress = { p ->
                runOnUiThread {
                    binding.exportProgressBar.progress = (p * 100).toInt()
                    binding.exportButton.text = "Exporting… ${(p * 100).toInt()}%"
                }
            }

            lifecycleScope.launch {
                val uri = exporter.export(videoUri, result, options)
                runOnUiThread {
                    binding.exportProgressBar.visibility = View.GONE
                    setSaveButtonsEnabled(true)
                    if (uri != null) {
                        binding.exportButton.text = "✓ Saved — tap to save again"
                        Toast.makeText(this@AnalysisActivity, "Saved to Movies/LiftAnalyzer", Toast.LENGTH_LONG).show()
                    } else {
                        binding.exportButton.text = "💾 Save Video with Overlay"
                        Toast.makeText(this@AnalysisActivity, "Export failed — check storage permission", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        // Save the untouched original video
        binding.saveOriginalButton.setOnClickListener {
            setSaveButtonsEnabled(false)
            binding.saveOriginalButton.text = "Saving…"
            lifecycleScope.launch {
                val uri = exporter.saveOriginal(videoUri)
                runOnUiThread {
                    setSaveButtonsEnabled(true)
                    if (uri != null) {
                        binding.saveOriginalButton.text = "✓ Original saved — tap to save again"
                        Toast.makeText(this@AnalysisActivity, "Original saved to Movies/LiftAnalyzer", Toast.LENGTH_LONG).show()
                    } else {
                        binding.saveOriginalButton.text = "📁 Save Original Video (no overlay)"
                        Toast.makeText(this@AnalysisActivity, "Save failed — check storage permission", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun setSaveButtonsEnabled(enabled: Boolean) {
        binding.exportButton.isEnabled = enabled
        binding.saveOriginalButton.isEnabled = enabled
    }

    // ─── Claude coaching tip ──────────────────────────────────────────────────

    private fun showCoachingTip(tip: String) {
        binding.coachingCard.visibility = View.VISIBLE
        binding.coachingText.text = tip
    }

    // ─── Results panel ────────────────────────────────────────────────────────

    private fun showResults(result: AnalysisResult) {
        binding.scoreValue.text = "${result.overallScore}"
        binding.scoreValue.setTextColor(when {
            result.overallScore >= 80 -> Color.parseColor("#00E676")
            result.overallScore >= 60 -> Color.parseColor("#FFC107")
            else                      -> Color.parseColor("#FF5252")
        })
        binding.scoreLabel.text   = "/ 100"
        binding.statReps.text     = "Reps: ${result.repCount}"
        binding.statFrames.text   = "Frames analyzed: ${result.totalFrames}"
        binding.statDuration.text = "Duration: ${String.format("%.1f", result.durationMs / 1000f)}s"

        result.barPathStats?.let { bp ->
            binding.barPathScore.text    = "Bar Path Score: ${bp.pathScore}/100"
            binding.barPathDrift.text    = "Avg Drift: ${bp.avgDeviationPx.toInt()}px  ·  Max: ${bp.maxDeviationPx.toInt()}px"
            binding.barPathVelocity.text = "Peak Velocity: ${bp.peakVelocityPxPerSec.toInt()} px/s"
        }

        val sb = StringBuilder()
        for (issue in result.issues) {
            sb.appendLine("${when (issue.severity) { Severity.ERROR -> "🔴"; Severity.WARNING -> "🟡"; Severity.GOOD -> "🟢" }} ${issue.title}")
            sb.appendLine("   ${issue.description}")
            sb.appendLine()
        }
        binding.issuesText.text = sb.toString().trim()
    }

    // ─── Overlay toggles ──────────────────────────────────────────────────────

    private fun setupOverlayToggles() {
        fun update() {
            val traceOn = binding.traceSwitch.isChecked
            // Ideal line and deviation shading are part of the trace, so grey them out when it's off
            binding.toggleIdealPath.isEnabled = traceOn
            binding.toggleDeviation.isEnabled = traceOn
            binding.skeletonOverlay.setOptions(
                idealPath = binding.toggleIdealPath.isChecked,
                angles    = binding.toggleAngles.isChecked,
                barPath   = traceOn,
                deviation = binding.toggleDeviation.isChecked
            )
        }
        binding.traceSwitch.setOnCheckedChangeListener      { _, _ -> update() }
        binding.toggleIdealPath.setOnCheckedChangeListener  { _, _ -> update() }
        binding.toggleAngles.setOnCheckedChangeListener     { _, _ -> update() }
        binding.toggleDeviation.setOnCheckedChangeListener  { _, _ -> update() }
    }

    private fun showLoading(loading: Boolean) {
        binding.loadingSection.visibility  = if (loading) View.VISIBLE else View.GONE
        binding.playbackSection.visibility = if (loading) View.GONE    else View.VISIBLE
    }

    override fun onDestroy() {
        super.onDestroy()
        playbackJob?.cancel()
        frameJob?.cancel()
        analyzer.release()
        // Release under the lock, off the main thread, so we never free the retriever mid-decode
        CoroutineScope(Dispatchers.IO).launch {
            retrieverLock.withLock { runCatching { retriever.release() } }
        }
    }
}
