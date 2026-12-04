package com.liftanalyzer.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.core.content.ContextCompat
import com.liftanalyzer.databinding.ActivityRecordBinding
import com.liftanalyzer.models.LiftType
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class RecordActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRecordBinding
    private lateinit var liftType: LiftType

    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var isRecording = false

    private val permissions = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        if (perms.all { it.value }) startCamera()
        else { Toast.makeText(this, "Camera & microphone permission required", Toast.LENGTH_LONG).show(); finish() }
    }

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? -> uri?.let { launchAnalysis(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding  = ActivityRecordBinding.inflate(layoutInflater)
        setContentView(binding.root)

        liftType = LiftType.valueOf(intent.getStringExtra("LIFT_TYPE") ?: LiftType.SQUAT.name)
        binding.liftTitle.text    = "${liftType.emoji} ${liftType.displayName}"
        binding.cameraHintText.text = liftType.cameraHint

        binding.backBtn.setOnClickListener { finish() }
        binding.recordButton.setOnClickListener { if (isRecording) stopRecording() else startRecording() }
        binding.pickVideoButton.setOnClickListener { pickVideoLauncher.launch("video/*") }

        if (permissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED })
            startCamera()
        else permissionLauncher.launch(permissions)
    }

    private fun startCamera() {
        ProcessCameraProvider.getInstance(this).addListener({
            val provider = ProcessCameraProvider.getInstance(this).get()
            val preview  = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.cameraPreview.surfaceProvider)
            }
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.HD))
                .build()
            videoCapture = VideoCapture.withOutput(recorder)
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, videoCapture)
            } catch (e: Exception) { Log.e("RecordActivity", "Camera bind failed", e) }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startRecording() {
        val vc = videoCapture ?: return
        isRecording = true
        binding.recordButton.text = "⏹ Stop Recording"
        binding.recordButton.setBackgroundColor(0xFFFF5252.toInt())
        binding.recordingIndicator.visibility = View.VISIBLE
        binding.pickVideoButton.isEnabled = false

        val file = File(getExternalFilesDir(null),
            "lift_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4")
        val opts = FileOutputOptions.Builder(file).build()

        recording = vc.output.prepareRecording(this, opts)
            .apply {
                if (ContextCompat.checkSelfPermission(this@RecordActivity, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) withAudioEnabled()
            }
            .start(ContextCompat.getMainExecutor(this)) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    if (!event.hasError()) launchAnalysis(Uri.fromFile(file))
                    else Toast.makeText(this, "Recording failed", Toast.LENGTH_SHORT).show()
                }
            }
    }

    private fun stopRecording() {
        isRecording = false
        recording?.stop(); recording = null
        binding.recordButton.text = "● Record"
        binding.recordButton.setBackgroundColor(0xFFE53935.toInt())
        binding.recordingIndicator.visibility = View.GONE
        binding.pickVideoButton.isEnabled = true
    }

    private fun launchAnalysis(uri: Uri) {
        startActivity(Intent(this, AnalysisActivity::class.java).apply {
            putExtra("VIDEO_URI",  uri.toString())
            putExtra("LIFT_TYPE",  liftType.name)
        })
    }

    override fun onDestroy() { super.onDestroy(); recording?.stop() }
}
