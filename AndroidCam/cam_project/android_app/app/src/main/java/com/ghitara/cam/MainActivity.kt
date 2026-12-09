package com.ghitara.cam

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.view.Menu
import android.view.MenuItem
import android.view.Gravity
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.ghitara.cam.network.AppConfig
import com.ghitara.cam.network.RelayTunnelClient
import com.ghitara.cam.service.SurveillanceService
import com.ghitara.cam.ui.ExclusionOverlayView
import kotlinx.coroutines.launch
import java.io.File
import java.net.Inet4Address

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var exclusionOverlay: ExclusionOverlayView
    private lateinit var tvRecIndicator: TextView
    private lateinit var tvConnectionStatus: TextView
    private lateinit var recordingsList: LinearLayout
    private lateinit var btnToggleSurveillance: Button
    private lateinit var btnClearExclusion: Button
    private lateinit var btnSwitchCamera: Button
    private lateinit var btnStopApp: Button

    private var surveillanceService: SurveillanceService? = null
    private var isBound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as SurveillanceService.LocalBinder
            surveillanceService = binder.getService().apply {
                bindCamera(previewView)
                exclusionOverlay.onExclusionChanged = { rect -> exclusionRect.set(rect) }
                onRelayStatusChanged = { status ->
                    runOnUiThread { /* Update relay status if needed */ }
                }
                onRecordingStateChanged = { recording ->
                    runOnUiThread {
                        tvRecIndicator.visibility = if (recording) View.VISIBLE else View.GONE
                        refreshRecordings()
                    }
                }
            }
            isBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            surveillanceService = null
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.CAMERA] == true) {
            startAndBindService()
        } else {
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()

        updateConnectionStatus()
        refreshRecordings()

        btnClearExclusion.setOnClickListener {
            exclusionOverlay.clearExclusion()
        }

        btnSwitchCamera.setOnClickListener {
            surveillanceService?.switchCamera()
            val nowFront = surveillanceService?.isFrontCamera == true
            btnSwitchCamera.text = if (nowFront) "Back Cam" else "Front Cam"
        }

        btnStopApp.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Stop App?")
                .setMessage("This will stop surveillance and close the app.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Sure Stop") { _, _ ->
                    if (isBound) {
                        unbindService(connection)
                        isBound = false
                        surveillanceService = null
                    }
                    stopService(Intent(this, SurveillanceService::class.java))
                    finishAndRemoveTask()
                }
                .show()
        }

        btnToggleSurveillance.setOnClickListener {
            val svc = surveillanceService ?: return@setOnClickListener
            val nextState = !svc.isSurveillanceArmed.get()
            svc.isSurveillanceArmed.set(nextState)
            if (!nextState) svc.stopRecording()

            btnToggleSurveillance.text = if (nextState) "Stop Surveillance" else "Start Surveillance"
            btnToggleSurveillance.setBackgroundColor(
                if (nextState) 0xFFDC2626.toInt() else 0xFF16A34A.toInt()
            )
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startAndBindService()
        } else {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS)
            )
        }
    }

    private fun startAndBindService() {
        val intent = Intent(this, SurveillanceService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun bindViews() {
        previewView = findViewById(R.id.previewView)
        exclusionOverlay = findViewById(R.id.exclusionOverlay)
        tvRecIndicator = findViewById(R.id.tvRecIndicator)
        tvConnectionStatus = findViewById(R.id.tvConnectionStatus)
        recordingsList = findViewById(R.id.recordingsList)
        btnToggleSurveillance = findViewById(R.id.btnToggleSurveillance)
        btnClearExclusion = findViewById(R.id.btnClearExclusion)
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera)
        btnStopApp = findViewById(R.id.btnStopApp)
    }

    private fun getDeviceLocalIp(): String? {
        val cm = getSystemService(ConnectivityManager::class.java)
        val linkProps = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return linkProps.linkAddresses
            .map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }

    private fun updateConnectionStatus() {
        val cfg = AppConfig.load(this)
        val ip = getDeviceLocalIp() ?: "127.0.0.1"
        tvConnectionStatus.text = buildString {
            append("Relay: http://${cfg.serverDomain}:8980/cam/${cfg.cameraId}\n")
            append("Local: http://$ip:${cfg.localTcpPort}")
        }
    }

    private fun refreshRecordings() {
        val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MOVIES), "TeleFonCamRecordings")
        val files = dir.listFiles { file -> file.extension.equals("mp4", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

        recordingsList.removeAllViews()
        if (files.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No recordings"
                setTextColor(0xFF94A3B8.toInt())
                setPadding(8, 8, 8, 8)
            }
            recordingsList.addView(empty)
            return
        }

        for (file in files) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(8, 4, 8, 4)
            }
            val name = TextView(this).apply {
                text = file.name
                setTextColor(0xFFF8FAFC.toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val delete = Button(this).apply {
                text = "Delete"
                setBackgroundColor(0xFFDC2626.toInt())
                setTextColor(0xFFFFFFFF.toInt())
                setOnClickListener {
                    if (file.delete()) {
                        refreshRecordings()
                        Toast.makeText(context, "Recording deleted", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, "Could not delete recording", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            row.addView(name)
            row.addView(delete)
            recordingsList.addView(row)
        }
    }

    override fun onDestroy() {
        if (isBound) {
            unbindService(connection)
            isBound = false
        }
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_settings -> {
                showSettingsDialog()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun showSettingsDialog() {
        val cfg = AppConfig.load(this)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }

        fun addField(hint: String, value: String, inputType: Int = android.text.InputType.TYPE_CLASS_TEXT): EditText {
            return EditText(this).apply {
                this.hint = hint
                setText(value)
                setSingleLine(true)
                this.inputType = inputType
                content.addView(this, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ))
            }
        }

        val etServerDomain = addField("Server Domain", cfg.serverDomain, android.text.InputType.TYPE_TEXT_VARIATION_URI)
        val etServerTcpPort = addField("Server TCP Port", cfg.serverTcpPort.toString(), android.text.InputType.TYPE_CLASS_NUMBER)
        val etServerUdpPort = addField("Server UDP Port", cfg.serverUdpPort.toString(), android.text.InputType.TYPE_CLASS_NUMBER)
        val etLocalTcpPort = addField("Local TCP Port", cfg.localTcpPort.toString(), android.text.InputType.TYPE_CLASS_NUMBER)
        val etCameraId = addField("Camera Name/ID", cfg.cameraId)
        val etAuthToken = addField("Token / Password", cfg.authToken, android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val tvTestResult = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFFACC15.toInt())
            content.addView(this)
        }

        val scrollView = ScrollView(this).apply {
            addView(content)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(scrollView)
            .setNeutralButton("Test") { _, _ -> }
            .setNegativeButton("Close", null)
            .setPositiveButton("Save & Connect") { _, _ ->
                val updated = AppConfig(
                    serverDomain = etServerDomain.text.toString().trim().ifEmpty { "ghitara.com" },
                    serverTcpPort = etServerTcpPort.text.toString().toIntOrNull() ?: 9900,
                    serverUdpPort = etServerUdpPort.text.toString().toIntOrNull() ?: 0,
                    localTcpPort = etLocalTcpPort.text.toString().toIntOrNull() ?: 8981,
                    cameraId = etCameraId.text.toString().trim().ifEmpty { "cam_1" },
                    authToken = etAuthToken.text.toString()
                )
                updated.save(this)
                surveillanceService?.restartNetworking()
                Toast.makeText(this, "Saved & Reconnected", Toast.LENGTH_SHORT).show()
            }
            .create()

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val testCfg = AppConfig(
                serverDomain = etServerDomain.text.toString().trim().ifEmpty { "ghitara.com" },
                serverTcpPort = etServerTcpPort.text.toString().toIntOrNull() ?: 9900,
                serverUdpPort = etServerUdpPort.text.toString().toIntOrNull() ?: 0,
                localTcpPort = etLocalTcpPort.text.toString().toIntOrNull() ?: 8981,
                cameraId = etCameraId.text.toString().trim().ifEmpty { "cam_1" },
                authToken = etAuthToken.text.toString()
            )
            tvTestResult.text = "Testing connection..."
            lifecycleScope.launch {
                val res = RelayTunnelClient.testConnection(testCfg)
                tvTestResult.text = res.fold(
                    onSuccess = { ms -> "SUCCESS: Authenticated in ${ms}ms" },
                    onFailure = { err -> "FAILED: ${err.message}" }
                )
            }
        }
    }
}
