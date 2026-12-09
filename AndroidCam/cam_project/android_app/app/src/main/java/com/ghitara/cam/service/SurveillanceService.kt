package com.ghitara.cam.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.graphics.RectF
import android.hardware.camera2.CaptureRequest
import android.os.Binder
import android.os.IBinder
import android.util.Range
import android.util.Size
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.ghitara.cam.camera.MotionAnalyzer
import com.ghitara.cam.network.AppConfig
import com.ghitara.cam.network.LocalWebServer
import com.ghitara.cam.network.RelayTunnelClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class SurveillanceService : LifecycleService() {

    inner class LocalBinder : Binder() {
        fun getService(): SurveillanceService = this@SurveillanceService
    }

    private val binder = LocalBinder()
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private var webServer: LocalWebServer? = null
    private var relayClient: RelayTunnelClient? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var stopRecordingJob: Job? = null
    private var previewView: PreviewView? = null
    var isFrontCamera = false
        private set

    val isSurveillanceArmed = AtomicBoolean(false)
    val isRecording = AtomicBoolean(false)
    val exclusionRect = AtomicReference<RectF?>(null)

    var onRelayStatusChanged: ((String) -> Unit)? = null
    var onRecordingStateChanged: ((Boolean) -> Unit)? = null

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        restartNetworking()
    }

    private fun startAsForeground() {
        val channelId = "ghitara_cam_channel"
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(
            NotificationChannel(channelId, "Surveillance Service", NotificationManager.IMPORTANCE_LOW)
        )
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("TeleFonCam Active")
            .setContentText("Monitoring camera and serving web dashboard")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        startForeground(101, notification)
    }

    fun restartNetworking() {
        val config = AppConfig.load(this)
        webServer?.stop()
        relayClient?.stop()

        webServer = LocalWebServer(this, config.localTcpPort, config.cameraId, config.authToken).apply { start() }
        relayClient = RelayTunnelClient(config) { status ->
            onRelayStatusChanged?.invoke(status)
        }.apply { start(lifecycleScope) }
    }

    @SuppressLint("UnsafeOptInUsageError")
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    fun bindCamera(previewView: PreviewView) {
        this.previewView = previewView
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.LOWEST))
                .build()

            val videoBuilder = VideoCapture.Builder(recorder)
            Camera2Interop.Extender(videoBuilder).setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                Range(8, 8)
            )
            videoCapture = videoBuilder.build()

            val analyzer = MotionAnalyzer(
                exclusionProvider = { exclusionRect.get() },
                isArmedProvider = { isSurveillanceArmed.get() },
                isStreamActiveProvider = { webServer?.isPreviewStreaming?.get() == true },
                isFrontCameraProvider = { isFrontCamera },
                onMotionDetected = { handleMotionTrigger() },
                onFrameForStream = { jpeg ->
                    webServer?.latestJpegFrame?.set(jpeg)
                    lifecycleScope.launch(Dispatchers.IO) {
                        relayClient?.sendUdpFrame(jpeg)
                    }
                }
            )

            val imageAnalysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(320, 240))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { it.setAnalyzer(cameraExecutor, analyzer) }

            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(
                this,
                if (isFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                imageAnalysis,
                videoCapture
            )
        }, ContextCompat.getMainExecutor(this))
    }

    fun switchCamera() {
        isFrontCamera = !isFrontCamera
        previewView?.let { bindCamera(it) }
    }

    private fun handleMotionTrigger() {
        if (!isSurveillanceArmed.get()) return

        stopRecordingJob?.cancel()
        stopRecordingJob = lifecycleScope.launch {
            delay(10_000)
            stopRecording()
        }

        if (isRecording.compareAndSet(false, true)) {
            startRecording()
        }
    }

    private fun startRecording() {
        val vc = videoCapture ?: run {
            isRecording.set(false)
            return
        }
        val dir = webServer?.getVideosDir() ?: return
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val outFile = File(dir, "motion_$timestamp.mp4")

        val outputOptions = FileOutputOptions.Builder(outFile).build()
        onRecordingStateChanged?.invoke(true)

        activeRecording = vc.output
            .prepareRecording(this, outputOptions)
            .start(ContextCompat.getMainExecutor(this)) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    isRecording.set(false)
                    onRecordingStateChanged?.invoke(false)
                }
            }
    }

    fun stopRecording() {
        activeRecording?.stop()
        activeRecording = null
        isRecording.set(false)
    }

    override fun onDestroy() {
        stopRecording()
        webServer?.stop()
        relayClient?.stop()
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}
