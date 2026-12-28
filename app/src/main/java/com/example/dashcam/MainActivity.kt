package com.example.dashcam

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private var service: DashCamService? = null
    private var bound = false
    private var autoStarted = false

    private lateinit var previewBack: PreviewView
    private lateinit var previewFront: PreviewView
    private lateinit var statusText: TextView
    private lateinit var btnRec: Button
    private lateinit var btnPark: Button

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (cameraGranted()) startAndBind() else statusText.text = "Camera permission is required."
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, b: IBinder) {
            val s = (b as DashCamService.LocalBinder).service
            service = s
            s.attachUi(previewBack.surfaceProvider, previewFront.surfaceProvider) { render(it) }
            handleStartRequest(intent)
        }
        override fun onServiceDisconnected(name: ComponentName) { service = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        previewBack = findViewById(R.id.previewBack)
        previewFront = findViewById(R.id.previewFront)
        previewBack.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        previewFront.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        statusText = findViewById(R.id.status)
        btnRec = findViewById(R.id.btnRec)
        btnPark = findViewById(R.id.btnPark)

        btnRec.setOnClickListener {
            val s = service ?: run {
                statusText.text = "Camera service not connected. Reconnecting..."
                bound = false
                startAndBind()
                return@setOnClickListener
            }
            if (s.state == DashCamService.State.IDLE) s.startRecording() else s.stopRecording()
        }
        btnPark.setOnClickListener {
            val s = service ?: return@setOnClickListener
            when {
                s.state == DashCamService.State.PARKING_WATCH || s.state == DashCamService.State.PARKING_RECORDING -> s.startRecording()
                s.isParked -> s.exitParking()
                else -> s.enterParking()
            }
        }
        findViewById<Button>(R.id.btnLock).setOnClickListener { service?.lockNow() }
        findViewById<Button>(R.id.btnClips).setOnClickListener { startActivity(Intent(this, ClipsActivity::class.java)) }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
    }

    override fun onStart() {
        super.onStart()
        if (cameraGranted()) startAndBind() else {
            val perms = mutableListOf(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION
            )
            if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
            permLauncher.launch(perms.toTypedArray())
        }
    }

    override fun onStop() {
        super.onStop()
        service?.attachUi(null, null, null)
        service = null
        if (bound) { unbindService(conn); bound = false }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleStartRequest(intent)
    }

    /** Auto-start: from the setting, or when launched with action com.example.dashcam.START. */
    private fun handleStartRequest(i: Intent?) {
        val s = service ?: return
        val requested = i?.action == "com.example.dashcam.START"
        if ((requested || (!autoStarted && Settings(this).autoStart)) && s.state != DashCamService.State.DRIVING) {
            s.startRecording()
        }
        autoStarted = true
    }

    private fun startAndBind() {
        if (bound) return
        ContextCompat.startForegroundService(
            this, Intent(this, DashCamService::class.java).setAction(DashCamService.ACTION_PREVIEW)
        )
        bound = bindService(Intent(this, DashCamService::class.java), conn, Context.BIND_AUTO_CREATE)
    }

    private fun cameraGranted() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun render(st: DashCamService.Status) {
        val label = when (st.state) {
            DashCamService.State.IDLE -> "READY"
            DashCamService.State.DRIVING -> "● REC"
            DashCamService.State.PARKING_WATCH -> "PARKING (watching)"
            DashCamService.State.PARKING_RECORDING -> "● PARKING EVENT"
        }
        statusText.text = buildString {
            append(label).append("   ").append(st.speed)
            if (st.message.isNotBlank()) append("\n").append(st.message)
        }
        previewFront.visibility = if (st.cameraCount > 1) View.VISIBLE else View.GONE
        btnRec.text = if (st.state == DashCamService.State.IDLE) "Record" else "Stop"
        btnPark.text = if (st.parked) "Resume" else "Parking"
    }
}
