package com.example.dashcam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.BatteryManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.effects.OverlayEffect
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.LifecycleService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Foreground service that owns the cameras. Recording keeps going with the screen off
 * or while you use another app (e.g. navigation).
 */
class DashCamService : LifecycleService(), SensorEventListener, LocationListener {

    enum class State { IDLE, DRIVING, PARKING_WATCH, PARKING_RECORDING }
    data class Status(val state: State, val message: String, val speed: String, val cameraCount: Int, val parked: Boolean = false)

    companion object {
        const val ACTION_PREVIEW = "com.example.dashcam.PREVIEW"
        const val ACTION_START = "com.example.dashcam.SERVICE_START"
        const val ACTION_STOP = "com.example.dashcam.STOP"
        const val ACTION_LOCK = "com.example.dashcam.LOCK"
        private const val CHANNEL = "dashcam"
        private const val NOTIF_ID = 1
        private const val TAG = "DashCam"
    }

    inner class LocalBinder : Binder() { val service get() = this@DashCamService }
    private val binder = LocalBinder()

    /** One camera: its use cases and current recording. */
    private inner class CamRec(val facing: Int) {
        val tag = if (facing == CameraSelector.LENS_FACING_BACK) "back" else "front"
        var preview: Preview? = null
        var video: VideoCapture<Recorder>? = null
        var group: UseCaseGroup? = null
        var recording: Recording? = null
        var file: File? = null
        var failures = 0
        var lockNext = false
        var restart = false
        var started = false
        var name: String? = null
        var place = ""
        var doc: DocumentFile? = null
        var pfd: ParcelFileDescriptor? = null
        var bytes = 0L
    }

    var state = State.IDLE
        private set
    private var message = ""

    private lateinit var settings: Settings
    private lateinit var storage: StorageManager
    private lateinit var sensors: SensorManager
    private lateinit var orientation: OrientationEventListener
    private var wakeLock: PowerManager.WakeLock? = null

    private var provider: ProcessCameraProvider? = null
    private val whenReadyQueue = ArrayList<() -> Unit>()
    private val cams = ArrayList<CamRec>()
    private var bound = false
    private var fgStarted = false
    private var sensorsOn = false

    private val main = Handler(Looper.getMainLooper())
    private val overlayThread = HandlerThread("dashcam-overlay").apply { start() }
    private lateinit var overlayHandler: Handler

    private var backSurface: Preview.SurfaceProvider? = null
    private var frontSurface: Preview.SurfaceProvider? = null
    private var listener: ((Status) -> Unit)? = null

    private var rotation = Surface.ROTATION_90
    @Volatile private var lastLoc: Location? = null
    @Volatile private var lastLocAt = 0L
    private var stillSince = 0L
    private var lastImpact = 0L
    private var continuousParking = false   // 24/7 parking: keep recording while parked
    val isParked get() = continuousParking || state == State.PARKING_WATCH || state == State.PARKING_RECORDING
    private var lastProgressUi = 0L
    private val statePrefs by lazy { getSharedPreferences("dashcam_state", Context.MODE_PRIVATE) }
    private var fallbackLevel = 0   // 0 = full settings, 1 = no overlay, 2 = rear camera only

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        storage = StorageManager(this, settings)
        sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        overlayHandler = Handler(overlayThread.looper)
        createChannel()

        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val r = when (o) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (r != rotation) {
                    rotation = r
                    cams.forEach { it.video?.targetRotation = r }   // applies to the next clip
                }
            }
        }
        orientation.enable()

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            whenReadyQueue.forEach { it() }
            whenReadyQueue.clear()
        }, ContextCompat.getMainExecutor(this))

        startLocation()
        ContextCompat.registerReceiver(
            this, powerReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        ensureForeground()
        when (intent?.action) {
            ACTION_START -> startRecording()
            ACTION_STOP -> stopRecording()
            ACTION_LOCK -> lockNow()
            else -> whenReady { if (state == State.IDLE && !bound) bind() }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        listener = null
        backSurface = null; frontSurface = null
        if (state == State.IDLE) stopSelf()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        orientation.disable()
        stopSensors()
        (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(this)
        provider?.unbindAll()
        releaseWake()
        runCatching { unregisterReceiver(powerReceiver) }
        screenLock?.let { if (it.isHeld) it.release() }
        overlayThread.quitSafely()
        super.onDestroy()
    }

    private fun whenReady(block: () -> Unit) {
        if (provider != null) block() else whenReadyQueue += block
    }

    // ---------------------------------------------------------------- UI hook

    fun attachUi(back: Preview.SurfaceProvider?, front: Preview.SurfaceProvider?, l: ((Status) -> Unit)?) {
        backSurface = back; frontSurface = front; listener = l
        cams.forEach {
            it.preview?.setSurfaceProvider(if (it.facing == CameraSelector.LENS_FACING_BACK) back else front)
        }
        updateUi()
    }

    private fun updateUi() {
        updateScreenLock()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        listener?.invoke(Status(state, message, speedText(), cams.size, isParked))
    }

    // ---------------------------------------------------------------- public controls

    fun startRecording() = whenReady {
        continuousParking = false
        if (state == State.DRIVING) return@whenReady
        state = State.DRIVING
        stillSince = 0
        message = ""
        fallbackLevel = 0
        bind()                       // fresh bind so new settings apply
        if (cams.isEmpty()) { state = State.IDLE; updateUi(); return@whenReady }
        startSensors(); acquireWake()
        cams.forEach { it.failures = 0; startSegment(it) }
        updateUi()
    }

    fun stopRecording(reason: String = "Stopped") {
        state = State.IDLE
        continuousParking = false
        message = reason
        releaseWake()
        stopSensors()
        if (cams.any { it.recording != null }) cams.forEach { it.recording?.stop() }
        else afterIdle()
        updateUi()
    }

    fun exitParking() { continuousParking = false; message = ""; updateUi() }

    fun enterParking() = whenReady {
        if (settings.parkingContinuous) {
            // 24/7 mode: both cameras keep recording while parked
            if (state != State.DRIVING) startRecording()
            continuousParking = true
            stillSince = 0
            message = "Parking: recording continuously"
            updateUi()
            return@whenReady
        }
        if (state == State.PARKING_WATCH) return@whenReady
        state = State.PARKING_WATCH
        message = "Parking mode: watching for bumps"
        cams.forEach { it.recording?.stop() }
        if (cams.none { it.recording != null }) unbindCams()
        startSensors(); acquireWake()
        updateUi()
    }

    fun lockNow() {
        if (state == State.IDLE) return
        cams.forEach { cam -> cam.name?.let { storage.lock(it) }; cam.lockNext = true }
        message = "Clip locked"
        updateUi()
    }

    // ---------------------------------------------------------------- camera binding

    private fun selectorFor(facing: Int) = CameraSelector.Builder().requireLensFacing(facing).build()

    private fun concurrentOk(p: ProcessCameraProvider): Boolean =
        p.availableConcurrentCameraInfos.any { pair ->
            pair.any { it.lensFacing == CameraSelector.LENS_FACING_BACK } &&
                pair.any { it.lensFacing == CameraSelector.LENS_FACING_FRONT }
        }

    private fun quality(dual: Boolean): Quality {
        val q = when (settings.resolution) {
            "UHD" -> Quality.UHD; "FHD" -> Quality.FHD; "SD" -> Quality.SD; else -> Quality.HD
        }
        // Phones only guarantee about 720p per camera when both run together.
        return if ((dual || fallbackLevel >= 1) && (q == Quality.UHD || q == Quality.FHD)) Quality.HD else q
    }

    private fun makeCam(facing: Int, dual: Boolean, effects: Boolean): CamRec {
        val cam = CamRec(facing)
        val q = quality(dual)
        val rb = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q)))
        if (settings.bitrateMbps > 0) rb.setTargetVideoEncodingBitRate(settings.bitrateMbps * 1_000_000)
        val fps = if (dual) 30 else settings.fps
        val vb = VideoCapture.Builder(rb.build())
        if (fallbackLevel == 0) vb.setTargetFrameRate(Range(fps, fps))   // a fixed frame rate stops the pipeline on some phones
        val video = vb.build()
        video.targetRotation = rotation
        val preview = Preview.Builder().build()
        preview.setSurfaceProvider(if (facing == CameraSelector.LENS_FACING_BACK) backSurface else frontSurface)

        val g = UseCaseGroup.Builder().addUseCase(preview).addUseCase(video)
        if (effects) g.addEffect(makeEffect())
        cam.video = video; cam.preview = preview; cam.group = g.build()
        return cam
    }

    private fun makeEffect(): OverlayEffect {
        val e = OverlayEffect(CameraEffect.VIDEO_CAPTURE, 0, overlayHandler) { t -> Log.e(TAG, "overlay error", t); main.post { message = "Overlay error: ${t.message}"; updateUi() } }
        e.setOnDrawListener { frame ->
            drawOverlay(frame.overlayCanvas, frame.size)
            true
        }
        return e
    }

    private fun bind() {
        val p = provider ?: return
        p.unbindAll(); cams.clear(); bound = false

        val mode = settings.cameraMode
        var dual = mode == "both" && fallbackLevel < 2
        if (dual && !concurrentOk(p)) {
            dual = false
            message = "This phone can't run both cameras at once. Using rear camera."
        }
        val facings = when {
            dual -> listOf(CameraSelector.LENS_FACING_BACK, CameraSelector.LENS_FACING_FRONT)
            mode == "front" -> listOf(CameraSelector.LENS_FACING_FRONT)
            else -> listOf(CameraSelector.LENS_FACING_BACK)
        }

        var effects = settings.anyOverlay && fallbackLevel < 1 && !statePrefs.getBoolean("no_overlay", false)
        for (attempt in 0..1) {
            cams.clear()
            facings.forEach { cams += makeCam(it, dual, effects) }
            try {
                if (dual) {
                    p.bindToLifecycle(cams.map {
                        ConcurrentCamera.SingleCameraConfig(selectorFor(it.facing), it.group!!, this)
                    })
                } else {
                    p.bindToLifecycle(this, selectorFor(cams[0].facing), cams[0].group!!)
                }
                bound = true
                return
            } catch (e: Exception) {
                Log.e(TAG, "bind failed (effects=$effects)", e)
                p.unbindAll()
                if (!effects) break
                effects = false
                message = "Overlay isn't supported with these settings; recording without it."
            }
        }
        cams.clear()
        message = "Could not open the camera with these settings."
    }

    private fun unbindCams() {
        provider?.unbindAll(); cams.clear(); bound = false
    }

    private fun afterIdle() {
        if (listener != null) { if (!bound) bind() } else { unbindCams(); stopSelf() }
        updateUi()
    }

    // ---------------------------------------------------------------- recording segments

    @SuppressLint("MissingPermission")
    private fun startSegment(cam: CamRec) {
        if (cam.recording != null) return
        if (state != State.DRIVING && state != State.PARKING_RECORDING) return
        val vc = cam.video ?: return

        val active = cams.filter { it.recording != null }.mapNotNull { it.name }
        val target = storage.prepareTarget(active)
        if (target == null) {
            message = "Storage full. Free some space or unlock clips."
            stopRecording()
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${cam.tag}_$stamp.mp4"
        cam.name = fileName
        cam.file = null; cam.doc = null; cam.pfd = null

        val limitMs = if (state == State.PARKING_RECORDING) settings.parkingRecordSec * 1000L
        else settings.segmentMinutes * 60_000L
        val maxBytes = 3_800_000_000L   // FAT32 drives cannot hold files over 4 GB
        var pending = when (target) {
            is StorageManager.Target.Dir -> {
                val file = File(target.dir, fileName)
                cam.file = file
                cam.place = target.dir.absolutePath
                vc.output.prepareRecording(this,
                    FileOutputOptions.Builder(file).setDurationLimitMillis(limitMs).setFileSizeLimit(maxBytes).build())
            }
            is StorageManager.Target.Saf -> {
                val doc = try { target.dir.createFile("video/mp4", fileName) } catch (e: Exception) { null }
                val pfd = try { doc?.let { contentResolver.openFileDescriptor(it.uri, "rw") } } catch (e: Exception) { null }
                if (doc == null || pfd == null) {
                    doc?.delete()
                    storage.skipUsbForAWhile()          // drive missing: use SD/internal for a minute
                    message = "USB drive not writable. Using SD card or internal memory."
                    startSegment(cam)
                    return
                }
                cam.doc = doc; cam.pfd = pfd; cam.place = "USB drive"
                vc.output.prepareRecording(this,
                    FileDescriptorOutputOptions.Builder(pfd).setDurationLimitMillis(limitMs).setFileSizeLimit(maxBytes).build())
            }
        }
        if (cam.lockNext) { storage.lock(fileName); cam.lockNext = false }
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (settings.audio && micOk && cam.facing == CameraSelector.LENS_FACING_BACK) {
            pending = pending.withAudioEnabled()   // only the rear file carries sound
        }
        val rec = pending.start(ContextCompat.getMainExecutor(this)) { ev -> onRecordEvent(cam, ev) }
        cam.recording = rec
        cam.started = false
        cam.bytes = 0L
        // If the camera never delivers video, fall back to simpler settings instead of silently saving nothing.
        main.postDelayed({
            if (cam in cams && cam.recording === rec && (!cam.started || cam.bytes == 0L)) degradeAndRetry()
        }, 10000)
        updateUi()
    }

    private fun degradeAndRetry() {
        if (state != State.DRIVING && state != State.PARKING_RECORDING) return
        if (fallbackLevel >= 2) {
            message = "Camera did not start. In Settings try: Rear only, 720p, overlays off."
            stopRecording(); return
        }
        fallbackLevel++
        if (fallbackLevel == 1) statePrefs.edit().putBoolean("no_overlay", true).apply()   // overlay is the most likely cause
        message = if (fallbackLevel == 1) "No video data received. Retrying without overlay (overlay switched off)..." else "Retrying with rear camera only..."
        val old = cams.toList()
        bind()   // replaces cams, so callbacks from the old ones are ignored
        old.forEach { runCatching { it.recording?.stop() } }
        if (cams.isEmpty()) { stopRecording(); return }
        cams.forEach { it.failures = 0; startSegment(it) }
        updateUi()
    }

    private fun onRecordEvent(cam: CamRec, ev: VideoRecordEvent) {
        if (cam !in cams) return
        if (ev is VideoRecordEvent.Start) {
            cam.failures = 0; cam.started = true
            message = "Recording to ${cam.place}"
            updateUi(); return
        }
        if (ev is VideoRecordEvent.Status) {
            cam.bytes = ev.recordingStats.numBytesRecorded
            val now = SystemClock.elapsedRealtime()
            if (now - lastProgressUi > 2000 && (message.isEmpty() || message.startsWith("Recording"))) {
                lastProgressUi = now
                val sec = ev.recordingStats.recordedDurationNanos / 1_000_000_000L
                val mb = cams.sumOf { it.bytes } / 1_000_000L
                message = "Recording %d:%02d  %d MB  (%s)".format(sec / 60, sec % 60, mb, cam.place)
                updateUi()
            }
            return
        }
        if (ev !is VideoRecordEvent.Finalize) return

        cam.recording = null
        runCatching { cam.pfd?.close() }; cam.pfd = null
        val err = ev.error
        val ok = err == VideoRecordEvent.Finalize.ERROR_NONE ||
            err == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED ||
            err == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED
        if (err == VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE) storage.makeRoom(2_000_000_000L)
        if (!ok) {
            cam.failures++
            message = "Recording error ($err)"
            cam.file?.let { if (it.exists() && it.length() == 0L) it.delete() }
            cam.doc?.let { if (it.exists() && it.length() == 0L) it.delete() }
        }
        val allDone = cams.all { it.recording == null }

        when (state) {
            State.DRIVING -> when {
                cam.failures > 3 -> {
                    message = "Stopped after repeated recording errors."
                    if (allDone) stopRecording()
                }
                ok && settings.stopAfterClip && err == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED -> {
                    message = "Finished: clip length reached"
                    if (allDone) stopRecording("Finished: clip length reached")
                }
                ok -> startSegment(cam)   // next clip straight away (loop recording)
                else -> main.postDelayed({ if (state == State.DRIVING && cam.recording == null) startSegment(cam) }, 1000)
            }
            State.PARKING_RECORDING -> when {
                cam.restart -> { cam.restart = false; startSegment(cam) }   // another bump: keep recording
                allDone -> { state = State.PARKING_WATCH; message = "Parking mode: watching for bumps"; unbindCams() }
            }
            State.PARKING_WATCH -> if (allDone) unbindCams()
            State.IDLE -> if (allDone) afterIdle()
        }
        updateUi()
    }

    // ---------------------------------------------------------------- impact / parking

    private fun startSensors() {
        if (sensorsOn) return
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            sensorsOn = true
        }
    }

    private fun stopSensors() {
        if (sensorsOn) { sensors.unregisterListener(this); sensorsOn = false }
    }

    override fun onSensorChanged(e: SensorEvent) {
        val g = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]) /
            SensorManager.GRAVITY_EARTH
        val delta = abs(g - 1f)
        val now = SystemClock.elapsedRealtime()
        when (state) {
            State.DRIVING -> if ((settings.impactEnabled || continuousParking) &&
                delta > (if (continuousParking) settings.parkingG else settings.impactG) && now - lastImpact > 5000) {
                lastImpact = now
                lockNow()
                message = "Impact detected: clips locked"
                updateUi()
            }
            State.PARKING_WATCH, State.PARKING_RECORDING ->
                if (delta > settings.parkingG && now - lastImpact > 3000) { lastImpact = now; onParkingBump() }
            State.IDLE -> {}
        }
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private fun onParkingBump() {
        when (state) {
            State.PARKING_WATCH -> {
                state = State.PARKING_RECORDING
                message = "Parking: bump detected, recording"
                bind()
                cams.forEach { it.failures = 0; startSegment(it) }
                updateUi()
            }
            State.PARKING_RECORDING -> cams.forEach { it.restart = true }
            else -> {}
        }
    }

    // ---------------------------------------------------------------- GPS, speed, auto-parking

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        (getSystemService(Context.LOCATION_SERVICE) as LocationManager)
            .requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
    }

    override fun onLocationChanged(loc: Location) {
        lastLoc = loc
        lastLocAt = SystemClock.elapsedRealtime()
        val v = if (loc.hasSpeed()) loc.speed else 0f   // m/s
        val now = SystemClock.elapsedRealtime()

        if (continuousParking && v > 3f) { continuousParking = false; message = "" }   // driving again
        if (settings.parkingAuto) {
            if (state == State.DRIVING) {
                if (v < 1f) {
                    if (stillSince == 0L) stillSince = now
                    else if (!continuousParking && now - stillSince > settings.parkingAutoMinutes * 60_000L) { stillSince = 0; enterParking() }
                } else stillSince = 0
            } else if (state == State.PARKING_WATCH && v > 3f) {
                startRecording()   // car is moving again
            }
        }
        listener?.invoke(Status(state, message, speedText(), cams.size, isParked))
    }

    private fun speedText(): String {
        val kmh = settings.speedUnit == "kmh"
        val unit = if (kmh) "km/h" else "mph"
        val l = lastLoc
        val fresh = l != null && l.hasSpeed() && SystemClock.elapsedRealtime() - lastLocAt < 3000
        if (!fresh || l == null) return "-- $unit"
        return "${(l.speed * (if (kmh) 3.6f else 2.23694f)).roundToInt()} $unit"
    }

    // ---------------------------------------------------------------- overlay drawing (runs on overlay thread)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.MONOSPACE
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private fun drawOverlay(c: Canvas, size: Size) {
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val lines = ArrayList<String>()
        if (settings.overlayTime) lines += dateFmt.format(Date())
        if (settings.overlaySpeed) lines += speedText()
        if (settings.overlayCoords) {
            val l = lastLoc
            lines += if (l != null) "%.5f, %.5f".format(Locale.US, l.latitude, l.longitude) else "no GPS"
        }
        if (settings.overlayText.isNotBlank()) lines += settings.overlayText
        if (lines.isEmpty()) return

        val ts = size.height * 0.04f
        paint.textSize = ts
        val margin = ts
        var y = if (settings.overlayTop) margin + ts else size.height - margin - ts * 1.2f * (lines.size - 1)
        for (line in lines) {
            c.drawText(line, margin, y, paint)
            y += ts * 1.2f
        }
    }

    // ---------------------------------------------------------------- foreground notification

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL, "Dash cam", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun stateText() = when (state) {
        State.IDLE -> "Ready"
        State.DRIVING -> "Recording"
        State.PARKING_WATCH -> "Parking mode: watching for bumps"
        State.PARKING_RECORDING -> "Parking mode: recording event"
    }

    private fun buildNotification(): Notification {
        fun action(a: String, title: String, code: Int) = NotificationCompat.Action(
            0, title,
            PendingIntent.getService(
                this, code, Intent(this, DashCamService::class.java).setAction(a),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Dash cam")
            .setContentText(stateText())
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(action(ACTION_STOP, "Stop", 1))
            .addAction(action(ACTION_LOCK, "Lock clip", 2))
            .build()
    }

    @SuppressLint("InlinedApi")
    private fun ensureForeground() {
        if (fgStarted) return
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
        if (granted(Manifest.permission.RECORD_AUDIO)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), types)
        fgStarted = true
    }

    // ---- keep the screen on while recording and the charger is connected ----
    private var screenLock: PowerManager.WakeLock? = null
    private var screenLockMode = ""

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            updateScreenLock()
            main.postDelayed({ updateScreenLock() }, 1500)   // battery status can lag a moment
            when (i?.action) {
                Intent.ACTION_POWER_CONNECTED ->
                    if (state == State.PARKING_WATCH) startRecording()   // car started again
                Intent.ACTION_POWER_DISCONNECTED ->
                    if (state == State.DRIVING && settings.onPowerLost != "keep") {
                        // wait 30 s so a brief power flicker does not stop recording
                        main.postDelayed({
                            if (state == State.DRIVING && !isCharging()) {
                                if (settings.onPowerLost == "stop") stopRecording("Stopped: charger disconnected")
                                else enterParking()
                            }
                        }, 30_000)
                    }
            }
        }
    }

    private fun isCharging(): Boolean {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    @Suppress("DEPRECATION")
    private fun updateScreenLock() {
        val mode = settings.keepScreen
        val want = mode != "off" &&
            ((state == State.DRIVING && !continuousParking) || state == State.PARKING_RECORDING) && isCharging()
        val wanted = if (want) mode else ""
        if (wanted == screenLockMode) return
        screenLock?.let { if (it.isHeld) it.release() }
        screenLock = null
        screenLockMode = wanted
        if (!want) return
        val level = if (mode == "dim") PowerManager.SCREEN_DIM_WAKE_LOCK else PowerManager.SCREEN_BRIGHT_WAKE_LOCK
        screenLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(level or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "dashcam:screen")
            .apply { acquire(24 * 60 * 60 * 1000L) }
    }

    private fun acquireWake() {
        if (wakeLock?.isHeld == true) return
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dashcam:rec")
            .apply { acquire(24 * 60 * 60 * 1000L) }
    }

    private fun releaseWake() { if (wakeLock?.isHeld == true) wakeLock?.release() }
}
