package com.peoplecounter.ai

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.peoplecounter.ai.databinding.ActivityMainBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var db: PeopleDatabase
    private lateinit var settingsStore: SettingsStore
    private lateinit var detector: TFLitePersonDetector
    private lateinit var tracker: CentroidTracker
    private lateinit var annotator: FrameAnnotator
    private lateinit var webServer: EmbeddedWebServer

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    private var cameraProviderRef: ProcessCameraProvider? = null
    private var camera: Camera? = null

    @Volatile
    private var settings: CalibrationSettings = CalibrationSettings()
    @Volatile
    private var currentFps: Float = 0f
    @Volatile
    private var cameraConnected: Boolean = false
    @Volatile
    private var frameResolution: String = "640x360"
    @Volatile
    private var latestJpeg: ByteArray = ByteArray(0)
    @Volatile
    private var isShuttingDown: Boolean = false

    private var fpsFrameCount = 0
    private var fpsStartMs = System.currentTimeMillis()
    private var suppressControlCallbacks = false
    private var lastAppliedZoom = 1.0f
    private var lastDimTapMs = 0L
    private var primaryRemoteUrl: String = ""

    private val saveSettingsRunnable = Runnable {
        try {
            settingsStore.save(settings)
        } catch (t: Throwable) {
            CrashLogger.recordWarning(this, "saveSettings", t)
        }
    }

    private val uiRefreshRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed) {
                try {
                    refreshStatsUi()
                } catch (t: Throwable) {
                    CrashLogger.recordWarning(this@MainActivity, "refreshStatsUi", t)
                }
                uiHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val camGranted = grants[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (camGranted) {
            startCamera()
        } else {
            Toast.makeText(this, "Kebenaran kamera diperlukan untuk mengira manusia.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLogger.install(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        db = PeopleDatabase(this)
        settingsStore = SettingsStore(this)
        settings = settingsStore.load()
        lastAppliedZoom = settings.cameraZoom

        detector = TFLitePersonDetector(this, numThreads = 4)
        tracker = CentroidTracker(maxDisappeared = 15, maxDistance = 0.13f)
        annotator = FrameAnnotator()
        latestJpeg = annotator.renderPlaceholderJpeg("Memulakan kamera Android...")

        webServer = EmbeddedWebServer(
            context = this,
            db = db,
            settingsStore = settingsStore,
            getSettings = { settings },
            onSettingsUpdated = { updated ->
                val prevZoom = settings.cameraZoom
                settings = updated
                binding.overlayView.updateSettings(updated)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    try {
                        applySettingsToUi(updated)
                        if (kotlin.math.abs(updated.cameraZoom - prevZoom) > 0.01f) {
                            applyCameraZoom(updated.cameraZoom)
                        }
                    } catch (t: Throwable) {
                        CrashLogger.recordWarning(this, "webSettingsSync", t)
                    }
                }
            },
            onResetRequested = {
                db.resetCounts()
                tracker.reset()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        refreshStatsUi()
                    }
                }
            },
            getStatus = {
                EngineStatus(
                    fps = currentFps,
                    cameraConnected = cameraConnected,
                    backend = detector.backendName,
                    activePeople = tracker.activeVisibleCount(),
                    resolution = frameResolution,
                    remoteViewers = webServer.activeVideoViewers.get()
                )
            },
            getLatestJpeg = { latestJpeg }
        )

        setupTabs()
        setupControls()
        applySettingsToUi(settings)
        binding.overlayView.updateSettings(settings)

        if (settings.webServerEnabled) {
            webServer.start(settings.webPort)
        }
        refreshIpDisplay()
        refreshCrashLogUi()
        startForegroundMonitorService()
        requestNeededPermissions()
    }

    override fun onResume() {
        super.onResume()
        uiHandler.removeCallbacks(uiRefreshRunnable)
        uiHandler.post(uiRefreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(uiRefreshRunnable)
        uiHandler.removeCallbacks(saveSettingsRunnable)
        settingsStore.save(settings)
    }

    override fun onDestroy() {
        isShuttingDown = true
        uiHandler.removeCallbacksAndMessages(null)
        try {
            cameraProviderRef?.unbindAll()
        } catch (_: Throwable) {
        }
        camera = null

        webServer.stop()
        cameraExecutor.shutdown()
        try {
            cameraExecutor.awaitTermination(800, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
        detector.close()
        try {
            stopService(Intent(this, PeopleMonitorService::class.java))
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun startForegroundMonitorService() {
        try {
            val intent = Intent(this, PeopleMonitorService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(this, intent)
            } else {
                startService(intent)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Foreground service skipped: ${t.message}")
        }
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isEmpty()) {
            startCamera()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            if (isFinishing || isDestroyed || isShuttingDown) return@addListener
            try {
                val cameraProvider = cameraProviderFuture.get()
                cameraProviderRef = cameraProvider
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(binding.previewView.surfaceProvider)
                }

                @Suppress("DEPRECATION")
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(640, 360))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()

                analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                    processFrame(imageProxy)
                }

                val selector = if (settings.useFrontCamera && cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }

                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this,
                    selector,
                    preview,
                    analysis
                )
                cameraConnected = true
                applyCameraZoom(settings.cameraZoom)
            } catch (t: Throwable) {
                cameraConnected = false
                CrashLogger.recordWarning(this, "startCamera", t)
                Toast.makeText(this, "Ralat kamera: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processFrame(imageProxy: ImageProxy) {
        if (isShuttingDown) {
            imageProxy.close()
            return
        }
        var rawBmp: Bitmap? = null
        var uprightBmp: Bitmap? = null
        try {
            rawBmp = imageProxy.toBitmap()
            val rot = imageProxy.imageInfo.rotationDegrees
            val cfg = settings
            uprightBmp = if (rot != 0 || cfg.useFrontCamera) {
                val matrix = Matrix().apply {
                    if (rot != 0) postRotate(rot.toFloat())
                    if (cfg.useFrontCamera) postScale(-1f, 1f)
                }
                Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
            } else {
                rawBmp
            }

            val fw = uprightBmp.width
            val fh = uprightBmp.height
            frameResolution = "${fw}x${fh}"
            cameraConnected = true

            val detections = detector.detect(
                frame = uprightBmp,
                roiLeftNorm = cfg.roiLeftPct / 100f,
                roiTopNorm = cfg.roiTopPct / 100f,
                roiRightNorm = cfg.roiRightPct / 100f,
                roiBottomNorm = cfg.roiBottomPct / 100f,
                confidenceThreshold = cfg.confidenceThreshold
            )

            val newlyCounted = tracker.update(
                detections = detections,
                linePos = cfg.linePosPct / 100f,
                lineOrientation = cfg.lineOrientation,
                invertDirection = cfg.invertDirection
            )

            for (ev in newlyCounted) {
                db.logPerson(ev.direction, ev.confidence)
            }

            val snapshots = tracker.getSnapshots()
            binding.overlayView.updateTracks(snapshots, fw, fh)

            if (webServer.activeVideoViewers.get() > 0) {
                latestJpeg = annotator.encodeAnnotatedJpeg(
                    source = uprightBmp,
                    tracks = snapshots,
                    settings = settings,
                    fps = currentFps,
                    quality = 55
                )
            }

            fpsFrameCount++
            val now = System.currentTimeMillis()
            val elapsed = now - fpsStartMs
            if (elapsed >= 1000L) {
                currentFps = fpsFrameCount * 1000f / elapsed.toFloat()
                fpsFrameCount = 0
                fpsStartMs = now
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Frame processing error", t)
        } finally {
            try {
                if (uprightBmp != null && uprightBmp !== rawBmp && !uprightBmp.isRecycled) {
                    uprightBmp.recycle()
                }
                if (rawBmp != null && !rawBmp.isRecycled) {
                    rawBmp.recycle()
                }
            } catch (_: Throwable) {
            }
            try {
                imageProxy.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun scheduleSettingsSave() {
        uiHandler.removeCallbacks(saveSettingsRunnable)
        uiHandler.postDelayed(saveSettingsRunnable, 150L)
    }

    private fun setupTabs() {
        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                binding.panelCalibration.visibility = if (tab.position == 0) View.VISIBLE else View.GONE
                binding.panelAnalytics.visibility = if (tab.position == 1) View.VISIBLE else View.GONE
                binding.panelRemote.visibility = if (tab.position == 2) View.VISIBLE else View.GONE
                if (tab.position == 1) refreshStatsUi()
                if (tab.position == 2) {
                    refreshIpDisplay()
                    refreshCrashLogUi()
                }
            }

            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })
    }

    private fun setupControls() {
        fun onSeek(bar: SeekBar, onChange: (Int) -> Unit) {
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!suppressControlCallbacks && fromUser) {
                        try {
                            onChange(progress)
                        } catch (t: Throwable) {
                            CrashLogger.recordWarning(this@MainActivity, "seekBarChange", t)
                        }
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    scheduleSettingsSave()
                }
            })
        }

        // Line Position: 10%..90% (progress 0..80)
        onSeek(binding.seekLinePos) { p ->
            val v = p + 10
            settings = settings.copy(linePosPct = v).sanitized()
            binding.txtLinePosVal.text = "${settings.linePosPct}%"
            binding.overlayView.updateSettings(settings)
            scheduleSettingsSave()
        }

        // ROI Top: 0%..80%
        onSeek(binding.seekRoiTop) { p ->
            settings = settings.withRoiTop(p)
            syncRoiSlidersAndLabels(settings)
            binding.overlayView.updateSettings(settings)
            scheduleSettingsSave()
        }

        // ROI Bottom: 20%..100%
        onSeek(binding.seekRoiBottom) { p ->
            settings = settings.withRoiBottom(p + 20)
            syncRoiSlidersAndLabels(settings)
            binding.overlayView.updateSettings(settings)
            scheduleSettingsSave()
        }

        // ROI Left: 0%..80%
        onSeek(binding.seekRoiLeft) { p ->
            settings = settings.withRoiLeft(p)
            syncRoiSlidersAndLabels(settings)
            binding.overlayView.updateSettings(settings)
            scheduleSettingsSave()
        }

        // ROI Right: 20%..100%
        onSeek(binding.seekRoiRight) { p ->
            settings = settings.withRoiRight(p + 20)
            syncRoiSlidersAndLabels(settings)
            binding.overlayView.updateSettings(settings)
            scheduleSettingsSave()
        }

        // Confidence: 25%..80%
        onSeek(binding.seekConf) { p ->
            val pct = p + 25
            settings = settings.copy(confidenceThreshold = pct / 100f).sanitized()
            binding.txtConfVal.text = "${(settings.confidenceThreshold * 100f).toInt()}%"
            scheduleSettingsSave()
        }

        // Camera Zoom: 1.0x..4.0x
        onSeek(binding.seekZoom) { p ->
            val zoom = 1.0f + p * 0.1f
            settings = settings.copy(cameraZoom = zoom).sanitized()
            binding.txtZoomVal.text = String.format(Locale.US, "%.1fx", settings.cameraZoom)
            applyCameraZoom(settings.cameraZoom)
            scheduleSettingsSave()
        }

        binding.radioOrientation.setOnCheckedChangeListener { _, checkedId ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            try {
                val orient = if (checkedId == R.id.rbOrientVertical) "vertical" else "horizontal"
                settings = settingsStore.save(settings.copy(lineOrientation = orient))
                updateDirectionHintLabel(settings)
                binding.overlayView.updateSettings(settings)
            } catch (t: Throwable) {
                CrashLogger.recordWarning(this, "radioOrientation", t)
            }
        }

        binding.switchInvertDir.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            try {
                settings = settingsStore.save(settings.copy(invertDirection = isChecked))
                updateDirectionHintLabel(settings)
                binding.overlayView.updateSettings(settings)
            } catch (t: Throwable) {
                CrashLogger.recordWarning(this, "switchInvertDir", t)
            }
        }

        binding.switchFrontCam.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            try {
                settings = settingsStore.save(settings.copy(useFrontCamera = isChecked))
                tracker.reset()
                startCamera()
            } catch (t: Throwable) {
                CrashLogger.recordWarning(this, "switchFrontCam", t)
            }
        }

        binding.switchBoxes.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            try {
                settings = settingsStore.save(settings.copy(showBoxes = isChecked))
                binding.overlayView.updateSettings(settings)
            } catch (t: Throwable) {
                CrashLogger.recordWarning(this, "switchBoxes", t)
            }
        }

        binding.switchRoi.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            try {
                settings = settingsStore.save(settings.copy(showRoi = isChecked))
                binding.overlayView.updateSettings(settings)
            } catch (t: Throwable) {
                CrashLogger.recordWarning(this, "switchRoi", t)
            }
        }

        binding.btnSaveCapacity.setOnClickListener {
            val cap = binding.edtMaxCapacity.text.toString().trim().toIntOrNull() ?: 0
            settings = settingsStore.save(settings.copy(maxCapacity = cap))
            binding.edtMaxCapacity.setText(settings.maxCapacity.toString())
            refreshStatsUi()
            Toast.makeText(
                this,
                if (settings.maxCapacity > 0) "Had kapasiti ditetapkan: ${settings.maxCapacity} orang" else "Had kapasiti dimatikan.",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnResetCounts.setOnClickListener { showResetConfirmDialog() }
        binding.btnExportCsv.setOnClickListener { exportAndShareCsv() }
        binding.btnQuickCsv.setOnClickListener { exportAndShareCsv() }

        // Dim / Battery-Saver Mode
        binding.btnDimMode.setOnClickListener { setDimMode(true) }
        binding.dimOverlay.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastDimTapMs < 450L) {
                setDimMode(false)
            }
            lastDimTapMs = now
        }

        // Remote Web Server controls
        binding.switchWebServer.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            try {
                settings = settingsStore.save(settings.copy(webServerEnabled = isChecked))
                if (isChecked) {
                    val ok = webServer.start(settings.webPort)
                    if (!ok) {
                        Toast.makeText(this, "Gagal buka port ${settings.webPort}", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    webServer.stop()
                }
                refreshIpDisplay()
            } catch (t: Throwable) {
                CrashLogger.recordWarning(this, "switchWebServer", t)
            }
        }

        binding.btnRefreshIps.setOnClickListener { refreshIpDisplay() }

        binding.btnCopyUrl.setOnClickListener {
            if (primaryRemoteUrl.isBlank()) {
                Toast.makeText(this, "Tiada URL aktif untuk disalin.", Toast.LENGTH_SHORT).show()
            } else {
                copyToClipboard("People Counter Dashboard URL", primaryRemoteUrl)
                Toast.makeText(this, "Disalin: $primaryRemoteUrl", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnSaveAuth.setOnClickListener {
            val user = binding.edtWebUser.text.toString().trim()
            val pass = binding.edtWebPass.text.toString()
            val vUser = binding.edtViewerUser.text.toString().trim().ifEmpty { "penyelia" }
            val vPass = binding.edtViewerPass.text.toString()

            if (user.isEmpty() || pass.length < 4) {
                Toast.makeText(this, "Kata laluan Admin mesti sekurang-kurangnya 4 aksara.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (vPass.isNotEmpty() && vPass.length < 4) {
                Toast.makeText(this, "Kata laluan Penyelia mesti sekurang-kurangnya 4 aksara (atau biar kosong).", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (vPass.isNotEmpty() && vUser.equals(user, ignoreCase = true)) {
                Toast.makeText(this, "Nama pengguna Penyelia mesti berbeza dari Admin.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            settings = settingsStore.save(
                settings.copy(
                    webUsername = user,
                    webPassword = pass,
                    viewerUsername = vUser,
                    viewerPassword = vPass
                )
            )
            webServer.invalidateAllSessions()
            refreshIpDisplay()
            Toast.makeText(this, "Tetapan login berjaya disimpan!", Toast.LENGTH_SHORT).show()
        }

        binding.btnCopyCrashLog.setOnClickListener {
            val log = CrashLogger.getLastLog(this)
            if (log.isNotEmpty()) {
                copyToClipboard("Smart People AI Crash Log", log)
                Toast.makeText(this, "Log ralat disalin!", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnClearCrashLog.setOnClickListener {
            CrashLogger.clearLog(this)
            refreshCrashLogUi()
        }
    }

    private fun updateDirectionHintLabel(s: CalibrationSettings) {
        val hint = if (s.lineOrientation == "vertical") {
            if (s.invertDirection) "Arah aktif: Kanan→Kiri = Masuk ← | Kiri→Kanan = Keluar →"
            else "Arah aktif: Kiri→Kanan = Masuk → | Kanan→Kiri = Keluar ←"
        } else {
            if (s.invertDirection) "Arah aktif: Bawah→Atas = Masuk ↑ | Atas→Bawah = Keluar ↓"
            else "Arah aktif: Atas→Bawah = Masuk ↓ | Bawah→Atas = Keluar ↑"
        }
        binding.txtDirectionHint.text = hint
    }

    private fun syncRoiSlidersAndLabels(s: CalibrationSettings) {
        val prev = suppressControlCallbacks
        suppressControlCallbacks = true
        try {
            binding.seekRoiTop.progress = s.roiTopPct.coerceIn(0, 80)
            binding.txtRoiTopVal.text = "${s.roiTopPct}%"

            binding.seekRoiBottom.progress = (s.roiBottomPct - 20).coerceIn(0, 80)
            binding.txtRoiBottomVal.text = "${s.roiBottomPct}%"

            binding.seekRoiLeft.progress = s.roiLeftPct.coerceIn(0, 80)
            binding.txtRoiLeftVal.text = "${s.roiLeftPct}%"

            binding.seekRoiRight.progress = (s.roiRightPct - 20).coerceIn(0, 80)
            binding.txtRoiRightVal.text = "${s.roiRightPct}%"
        } finally {
            suppressControlCallbacks = prev
        }
    }

    private fun applySettingsToUi(s: CalibrationSettings) {
        suppressControlCallbacks = true
        try {
            binding.seekLinePos.progress = (s.linePosPct - 10).coerceIn(0, 80)
            binding.txtLinePosVal.text = "${s.linePosPct}%"

            binding.seekRoiTop.progress = s.roiTopPct.coerceIn(0, 80)
            binding.txtRoiTopVal.text = "${s.roiTopPct}%"

            binding.seekRoiBottom.progress = (s.roiBottomPct - 20).coerceIn(0, 80)
            binding.txtRoiBottomVal.text = "${s.roiBottomPct}%"

            binding.seekRoiLeft.progress = s.roiLeftPct.coerceIn(0, 80)
            binding.txtRoiLeftVal.text = "${s.roiLeftPct}%"

            binding.seekRoiRight.progress = (s.roiRightPct - 20).coerceIn(0, 80)
            binding.txtRoiRightVal.text = "${s.roiRightPct}%"

            val confPct = (s.confidenceThreshold * 100f).toInt().coerceIn(25, 80)
            binding.seekConf.progress = confPct - 25
            binding.txtConfVal.text = "$confPct%"

            val zoomProg = ((s.cameraZoom - 1.0f) * 10f).toInt().coerceIn(0, 30)
            binding.seekZoom.progress = zoomProg
            binding.txtZoomVal.text = String.format(Locale.US, "%.1fx", s.cameraZoom)

            if (s.lineOrientation == "vertical") {
                binding.rbOrientVertical.isChecked = true
            } else {
                binding.rbOrientHorizontal.isChecked = true
            }

            binding.switchInvertDir.isChecked = s.invertDirection
            binding.switchFrontCam.isChecked = s.useFrontCamera
            binding.switchBoxes.isChecked = s.showBoxes
            binding.switchRoi.isChecked = s.showRoi
            binding.switchWebServer.isChecked = s.webServerEnabled
            updateDirectionHintLabel(s)

            if (!binding.edtMaxCapacity.hasFocus()) {
                binding.edtMaxCapacity.setText(s.maxCapacity.toString())
            }
            if (binding.edtWebUser.text.isNullOrEmpty()) {
                binding.edtWebUser.setText(s.webUsername)
            }
            if (binding.edtWebPass.text.isNullOrEmpty()) {
                binding.edtWebPass.setText(s.webPassword)
            }
            if (binding.edtViewerUser.text.isNullOrEmpty()) {
                binding.edtViewerUser.setText(s.viewerUsername)
            }
            if (binding.edtViewerPass.text.isNullOrEmpty() && s.viewerPassword.isNotEmpty()) {
                binding.edtViewerPass.setText(s.viewerPassword)
            }
        } finally {
            suppressControlCallbacks = false
        }
    }

    private fun applyCameraZoom(zoomRatio: Float) {
        val cam = camera ?: return
        try {
            val zoomState = cam.cameraInfo.zoomState.value
            val minZoom = zoomState?.minZoomRatio ?: 1.0f
            val maxZoom = zoomState?.maxZoomRatio ?: 4.0f
            val target = if (maxZoom >= minZoom) zoomRatio.coerceIn(minZoom, maxZoom) else 1.0f
            cam.cameraControl.setZoomRatio(target)
            lastAppliedZoom = target
        } catch (t: Throwable) {
            Log.w(TAG, "applyCameraZoom ignored: ${t.message}")
        }
    }

    private fun refreshStatsUi() {
        val counts = db.getCounts()
        val cap = settings.maxCapacity
        binding.txtCountOccupancy.text = counts.occupancy.toString()
        binding.txtCountMasuk.text = counts.masuk.toString()
        binding.txtCountKeluar.text = counts.keluar.toString()
        binding.txtCountTotal.text = counts.total.toString()

        if (cap > 0 && counts.occupancy >= cap) {
            binding.txtCountOccupancy.setTextColor(Color.rgb(239, 68, 68))
            binding.txtOccupancyLabel.text = "PENUH (${counts.occupancy}/$cap)"
            binding.txtOccupancyLabel.setTextColor(Color.rgb(252, 165, 165))
        } else {
            binding.txtCountOccupancy.setTextColor(Color.rgb(216, 180, 254))
            binding.txtOccupancyLabel.text = if (cap > 0) "DI DALAM (/$cap)" else "DI DALAM"
            binding.txtOccupancyLabel.setTextColor(Color.rgb(148, 163, 184))
        }

        binding.txtDimSummary.text =
            "Di Dalam: ${counts.occupancy}  |  Masuk: ${counts.masuk}  |  Keluar: ${counts.keluar}  |  Laluan: ${counts.total}"

        binding.txtHeaderStatus.text = String.format(
            Locale.US,
            "%s • %.1f FPS • %d orang dikesan",
            detector.backendName,
            currentFps,
            tracker.activeVisibleCount()
        )

        val viewers = webServer.activeVideoViewers.get()
        if (viewers > 0) {
            binding.txtViewerBadge.visibility = View.VISIBLE
            binding.txtViewerBadge.text = "WEB: $viewers"
        } else {
            binding.txtViewerBadge.visibility = View.GONE
        }

        if (binding.panelAnalytics.visibility == View.VISIBLE) {
            val hourly = db.getHourlyBreakdown()
            binding.txtChartDate.text = hourly.date
            binding.hourlyChartView.setData(hourly)

            val recent = db.getRecentEvents(12)
            if (recent.isEmpty()) {
                binding.txtRecentLog.text = "Belum ada pergerakan manusia dikira hari ini."
            } else {
                val sb = StringBuilder()
                for (ev in recent) {
                    val timeOnly = if (ev.timestamp.length >= 19) ev.timestamp.substring(11, 19) else ev.timestamp
                    val pct = (ev.confidence * 100f).toInt()
                    val arrow = if (ev.direction == DirectionTypes.MASUK) "↘" else "↗"
                    sb.append(String.format(Locale.US, "%s  %s %-7s  (%2d%% AI)\n", timeOnly, arrow, ev.direction, pct))
                }
                binding.txtRecentLog.text = sb.toString().trimEnd()
            }
        }
    }

    private fun refreshIpDisplay() {
        if (!webServer.isRunning()) {
            primaryRemoteUrl = ""
            binding.txtServerUrls.text = "Web Server DIMATIKAN.\nAktifkan suis di atas untuk pantau dari peranti lain."
            return
        }
        val ips = EmbeddedWebServer.getDeviceIps()
        val port = settings.webPort
        if (ips.isEmpty()) {
            primaryRemoteUrl = ""
            binding.txtServerUrls.text = "Web Server aktif (port $port), tetapi tiada IP rangkaian dikesan.\nPastikan WiFi atau Tailscale dihidupkan."
            return
        }
        primaryRemoteUrl = "http://${ips.first().ip}:$port"
        val sb = StringBuilder()
        for (info in ips) {
            val tag = if (info.isTailscale) "[TAILSCALE 4G/5G]" else "[WiFi/LAN ${info.interfaceName}]"
            sb.append("$tag\nhttp://${info.ip}:$port\n\n")
        }
        sb.append("Admin: ${settings.webUsername}")
        if (settings.viewerPassword.isNotEmpty()) {
            sb.append("  |  Penyelia: ${settings.viewerUsername} (Lihat sahaja)")
        }
        binding.txtServerUrls.text = sb.toString().trim()
    }

    private fun refreshCrashLogUi() {
        val log = CrashLogger.getLastLog(this)
        if (log.isNotEmpty()) {
            binding.cardCrashLog.visibility = View.VISIBLE
            binding.txtCrashLog.text = log
        } else {
            binding.cardCrashLog.visibility = View.GONE
        }
    }

    private fun showResetConfirmDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Sahkan Reset Kiraan")
            .setMessage("Adakah anda pasti mahu memadam semua rekod kiraan manusia (Masuk & Keluar)? Sila export CSV dahulu jika perlu simpan laporan.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Ya, Padam Semua") { _, _ ->
                db.resetCounts()
                tracker.reset()
                refreshStatsUi()
                Toast.makeText(this, "Semua kiraan manusia telah ditetapkan semula.", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun exportAndShareCsv() {
        try {
            val csv = db.buildCsv()
            val dir = File(cacheDir, "exports").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            val file = File(dir, "laporan_manusia_$stamp.csv")
            file.writeText(csv, Charsets.UTF_8)

            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Laporan Kiraan Manusia AI ($stamp)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, "Simpan atau Kongsi Laporan CSV"))
        } catch (t: Throwable) {
            CrashLogger.recordWarning(this, "exportCsv", t)
            Toast.makeText(this, "Gagal eksport CSV: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setDimMode(enabled: Boolean) {
        binding.dimOverlay.visibility = if (enabled) View.VISIBLE else View.GONE
        val lp = window.attributes
        lp.screenBrightness = if (enabled) 0.02f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    companion object {
        private const val TAG = "MainActivity"
    }
}
