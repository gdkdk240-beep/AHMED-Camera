package com.ahmed.camera

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

class MainActivity : AppCompatActivity() {
    private lateinit var root: CameraLayout
    private lateinit var preview: PreviewView
    private lateinit var evfImage: ImageView
    private lateinit var mainPreview: FrameLayout
    private lateinit var focusReticle: FocusReticle
    private lateinit var hud: TextView
    private lateinit var modeLabel: TextView
    private lateinit var recTimer: TextView
    private lateinit var cameraExecutor: ExecutorService
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("alpha7pro", MODE_PRIVATE) }
    private val cameraSound = android.media.MediaActionSound()

    private var provider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var camera: androidx.camera.core.Camera? = null
    private var lens = CameraSelector.LENS_FACING_BACK
    private var mode = "AUTO"
    private var flashMode = ImageCapture.FLASH_MODE_OFF
    private var timerSeconds = 0
    private var grid = false
    private var hudVisible = true
    private var soundOn = true
    private var vibrationOn = true
    private var preferredQuality = Quality.FHD
    private var exposureIndex = 0
    private var recordingStarted = 0L
    private var latestUri: Uri? = null

    private val cameraPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.CAMERA] == true) {
            startCamera()
            if (result[Manifest.permission.RECORD_AUDIO] != true) {
                toast("يمكن تسجيل الفيديو بلا صوت حتى تسمح بإذن الميكروفون")
            }
        } else {
            permissionMessage("إذن الكاميرا مطلوب لعرض المعاينة والتصوير")
        }
    }

    private val mediaPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.all { it }) showGallery()
        else permissionMessage("إذن الصور والفيديو مطلوب لعرض ملفات المعرض")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
        loadSettings()
        cameraExecutor = Executors.newSingleThreadExecutor()
        cameraSound.load(android.media.MediaActionSound.SHUTTER_CLICK)
        cameraSound.load(android.media.MediaActionSound.START_VIDEO_RECORDING)
        buildUi()
        if (hasCameraPermission()) startCamera() else requestCameraPermissions()
    }

    private fun loadSettings() {
        mode = prefs.getString("mode", "AUTO") ?: "AUTO"
        flashMode = prefs.getInt("flash", ImageCapture.FLASH_MODE_OFF)
        timerSeconds = prefs.getInt("timer", 0)
        grid = prefs.getBoolean("grid", false)
        hudVisible = prefs.getBoolean("hud", true)
        soundOn = prefs.getBoolean("sound", true)
        vibrationOn = prefs.getBoolean("vibration", true)
        preferredQuality = when (prefs.getString("quality", "1080p")) {
            "4K" -> Quality.UHD
            "720p" -> Quality.HD
            else -> Quality.FHD
        }
        exposureIndex = prefs.getInt("exposure", 0)
    }

    private fun buildUi() {
        root = CameraLayout(this)
        preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            contentDescription = "المعاينة الحية للكاميرا"
        }
        mainPreview = FrameLayout(this)
        mainPreview.addView(preview, FrameLayout.LayoutParams(-1, -1))
        val gridOverlay = GridOverlay(this).apply { gridVisible = grid }
        mainPreview.addView(gridOverlay, FrameLayout.LayoutParams(-1, -1))
        mainPreview.tag = gridOverlay
        focusReticle = FocusReticle(this)
        mainPreview.addView(focusReticle, FrameLayout.LayoutParams(-1, -1))

        root.addPercent(mainPreview, .075f, .300f, .640f, .910f)
        evfImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "منظار إلكتروني بمعاينة حية"
        }
        root.addPercent(evfImage, .350f, .045f, .480f, .185f)

        hud = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 10f
            setShadowLayer(3f, 1f, 1f, Color.BLACK)
            gravity = Gravity.TOP or Gravity.START
            setPadding(6, 3, 0, 0)
        }
        root.addPercent(hud, .080f, .258f, .640f, .310f)
        modeLabel = TextView(this).apply {
            setTextColor(Color.YELLOW)
            textSize = 12f
            setShadowLayer(3f, 1f, 1f, Color.BLACK)
            gravity = Gravity.CENTER
        }
        root.addPercent(modeLabel, .425f, .258f, .610f, .310f)
        recTimer = TextView(this).apply {
            setTextColor(Color.RED)
            textSize = 16f
            gravity = Gravity.CENTER
            setShadowLayer(3f, 1f, 1f, Color.BLACK)
        }
        root.addPercent(recTimer, .500f, .310f, .630f, .365f)

        fun hitArea(label: String, x: Float, y: Float, w: Float, h: Float, action: () -> Unit) {
            val v = View(this).apply {
                contentDescription = label
                isClickable = true
                setOnClickListener {
                    clickFeedback()
                    action()
                }
            }
            root.addPercent(v, x, y, x + w, y + h)
        }

        hitArea("القائمة", .135f, .095f, .065f, .14f) { showMenu() }
        hitArea("التركيز التلقائي", .595f, .095f, .065f, .14f) { focusAt(.5f, .5f) }
        hitArea("قفل التعريض", .690f, .095f, .065f, .14f) { lockExposure() }
        hitArea("تبديل الكاميرا", .790f, .095f, .065f, .14f) { switchCamera() }
        hitArea("بدء أو إيقاف التسجيل", .895f, .095f, .07f, .14f) { toggleRecording() }
        hitArea("عزل الخلفية", .900f, .300f, .075f, .15f) { showPortraitNotice() }
        hitArea("المعرض", .900f, .490f, .07f, .14f) { requestGalleryPermission() }
        hitArea("حذف الملف الحالي", .900f, .685f, .07f, .14f) { confirmDelete() }
        val zoomDial = View(this).apply {
            contentDescription = "عجلة التقريب"
            setOnTouchListener(DialTouchListener(::zoomBy))
        }
        root.addPercent(zoomDial, .680f, .535f, .870f, .925f)
        val exposureDial = View(this).apply {
            contentDescription = "عجلة تعويض التعريض"
            setOnTouchListener(DialTouchListener(::adjustExposure))
        }
        root.addPercent(exposureDial, .035f, .010f, .185f, .090f)
        val modeDial = View(this).apply {
            contentDescription = "عجلة الأوضاع"
            setOnTouchListener(DialTouchListener { direction -> cycleMode(direction) })
        }
        root.addPercent(modeDial, .680f, .010f, .820f, .090f)
        hitArea("التقاط صورة", .730f, .660f, .135f, .30f) { takePhoto() }
        preview.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP && preview.width > 0 && preview.height > 0) {
                focusAt((event.x / preview.width).coerceIn(0f, 1f), (event.y / preview.height).coerceIn(0f, 1f))
            }
            true
        }

        setContentView(root)
        updateModeLabel()
        updateHud()
        startEvfMirror()
    }

    private fun startEvfMirror() {
        val mirror = object : Runnable {
            override fun run() {
                if (!isFinishing && ::preview.isInitialized && preview.width > 0 && preview.height > 0) {
                    preview.bitmap?.let { bitmap ->
                        val scaled = Bitmap.createScaledBitmap(bitmap, 220, 100, true)
                        evfImage.setImageBitmap(scaled)
                        if (scaled !== bitmap) bitmap.recycle()
                    }
                    handler.postDelayed(this, 350)
                }
            }
        }
        handler.post(mirror)
    }

    private fun requestCameraPermissions() {
        AlertDialog.Builder(this)
            .setTitle("أذونات Alpha 7 Pro")
            .setMessage("نحتاج إذن الكاميرا للمعاينة والتصوير، والميكروفون لتسجيل الصوت مع الفيديو.")
            .setNegativeButton("لاحقاً", null)
            .setPositiveButton("متابعة") { _, _ ->
                cameraPermissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
            }
            .show()
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestGalleryPermission() {
        when {
            Build.VERSION.SDK_INT >= 33 &&
                (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) ->
                mediaPermission.launch(arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO))
            Build.VERSION.SDK_INT <= 32 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED ->
                mediaPermission.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
            else -> showGallery()
        }
    }

    private fun permissionMessage(message: String) {
        AlertDialog.Builder(this)
            .setTitle("إذن مطلوب")
            .setMessage(message)
            .setNegativeButton("إغلاق", null)
            .setPositiveButton("إعادة الطلب") { _, _ ->
                if (hasCameraPermission()) requestGalleryPermission() else requestCameraPermissions()
            }
            .show()
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            bindUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindUseCases() {
        val p = provider ?: return
        val selector = CameraSelector.Builder().requireLensFacing(lens).build()
        val rotation = preview.display?.rotation ?: android.view.Surface.ROTATION_0
        val previewUseCase = Preview.Builder()
            .setTargetRotation(rotation)
            .build()
            .also { it.setSurfaceProvider(preview.surfaceProvider) }
        imageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setFlashMode(flashMode)
            .setTargetRotation(rotation)
            .build()
        val qualityOrder = when (preferredQuality) {
            Quality.UHD -> listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
            Quality.HD -> listOf(Quality.HD, Quality.FHD, Quality.SD)
            else -> listOf(Quality.FHD, Quality.HD, Quality.SD, Quality.UHD)
        }
        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.fromOrderedList(
                    qualityOrder,
                    FallbackStrategy.lowerQualityOrHigherThan(qualityOrder.first())
                )
            )
            .build()
        videoCapture = VideoCapture.withOutput(recorder)
        try {
            p.unbindAll()
            camera = p.bindToLifecycle(this, selector, previewUseCase, imageCapture, videoCapture)
            val exposure = camera?.cameraInfo?.exposureState
            if (exposure?.isExposureCompensationSupported == true) {
                val step = exposure.exposureCompensationStep.toFloat().coerceAtLeast(.01f)
                val lower = maxOf(exposure.exposureCompensationRange.lower, ceil(-3f / step).toInt())
                val upper = minOf(exposure.exposureCompensationRange.upper, floor(3f / step).toInt())
                exposureIndex = exposureIndex.coerceIn(lower, upper)
                camera?.cameraControl?.setExposureCompensationIndex(exposureIndex)
            }
            camera?.cameraControl?.enableTorch(flashMode == ImageCapture.FLASH_MODE_ON)
            updateModeLabel()
            updateHud()
        } catch (e: Exception) {
            toast("تعذر تشغيل الكاميرا: ${e.localizedMessage ?: "خطأ غير معروف"}")
        }
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        if (timerSeconds > 0) {
            var remaining = timerSeconds
            modeLabel.text = remaining.toString()
            val ticker = object : Runnable {
                override fun run() {
                    remaining--
                    if (remaining <= 0) {
                        updateModeLabel()
                        captureNow(capture)
                    } else {
                        modeLabel.text = remaining.toString()
                        handler.postDelayed(this, 1000)
                    }
                }
            }
            handler.postDelayed(ticker, 1000)
        } else {
            captureNow(capture)
        }
    }

    private fun captureNow(capture: ImageCapture) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "Alpha7Pro_${stamp()}.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Alpha7Pro")
        }
        val options = ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values
        ).build()
        flashScreen()
        capture.takePicture(options, cameraExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                latestUri = output.savedUri
                runOnUiThread {
                    if (soundOn) cameraSound.play(android.media.MediaActionSound.SHUTTER_CLICK)
                    if (vibrationOn) vibrate(45)
                    toast("تم حفظ الصورة بجودة المستشعر")
                    updateHud()
                }
            }

            override fun onError(exception: ImageCaptureException) {
                runOnUiThread { toast("فشل التصوير: ${exception.message ?: "خطأ غير معروف"}") }
            }
        })
    }

    private fun toggleRecording() {
        recording?.let {
            it.stop()
            return
        }
        val capture = videoCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "Alpha7Pro_${stamp()}.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Alpha7Pro")
        }
        val output = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()
        var pending = capture.output.prepareRecording(this, output)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        recordingStarted = System.currentTimeMillis()
        recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    if (soundOn) cameraSound.play(android.media.MediaActionSound.START_VIDEO_RECORDING)
                    if (vibrationOn) vibrate(20)
                    updateRecordingTimer()
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    recTimer.text = ""
                    if (event.hasError()) toast("فشل حفظ الفيديو") else toast("تم حفظ الفيديو")
                }
            }
        }
    }

    private fun updateRecordingTimer() {
        if (recording == null) return
        val seconds = (System.currentTimeMillis() - recordingStarted) / 1000
        recTimer.text = String.format(Locale.US, "● %02d:%02d", seconds / 60, seconds % 60)
        handler.postDelayed({ updateRecordingTimer() }, 500)
    }

    private fun focusAt(x: Float, y: Float) {
        val activeCamera = camera ?: return
        val point = preview.meteringPointFactory.createPoint(x * preview.width, y * preview.height)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        activeCamera.cameraControl.startFocusAndMetering(action)
        focusReticle.showAt(x, y)
        handler.postDelayed({ focusReticle.hide() }, 1400)
    }

    private fun lockExposure() {
        val activeCamera = camera ?: return
        val state = activeCamera.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) {
            toast("قفل التعريض غير مدعوم على هذا الهاتف")
            return
        }
        val step = state.exposureCompensationStep.toFloat().coerceAtLeast(.01f)
        val upper = minOf(state.exposureCompensationRange.upper, floor(3f / step).toInt())
        exposureIndex = if (exposureIndex == 0) upper else 0
        activeCamera.cameraControl.setExposureCompensationIndex(exposureIndex)
        prefs.edit().putInt("exposure", exposureIndex).apply()
        updateHud()
        clickFeedback()
    }

    private fun adjustExposure(direction: Int) {
        val state = camera?.cameraInfo?.exposureState ?: return
        if (!state.isExposureCompensationSupported) {
            toast("تعويض التعريض غير مدعوم")
            return
        }
        val step = state.exposureCompensationStep.toFloat().coerceAtLeast(.01f)
        val lower = maxOf(state.exposureCompensationRange.lower, ceil(-3f / step).toInt())
        val upper = minOf(state.exposureCompensationRange.upper, floor(3f / step).toInt())
        exposureIndex = (exposureIndex + direction).coerceIn(lower, upper)
        camera?.cameraControl?.setExposureCompensationIndex(exposureIndex)
        prefs.edit().putInt("exposure", exposureIndex).apply()
        clickFeedback()
        updateHud()
    }

    private fun zoomBy(direction: Int) {
        val activeCamera = camera ?: return
        val state = activeCamera.cameraInfo.zoomState.value ?: return
        val factor = if (direction > 0) 1.12f else 1f / 1.12f
        activeCamera.cameraControl.setZoomRatio((state.zoomRatio * factor).coerceIn(1f, state.maxZoomRatio))
        updateHud()
    }

    private fun cycleMode(direction: Int) {
        val modes = listOf("AUTO", "P", "A", "S", "M")
        val current = modes.indexOf(mode).coerceAtLeast(0)
        mode = modes[(current + direction + modes.size) % modes.size]
        prefs.edit().putString("mode", mode).apply()
        updateModeLabel()
        clickFeedback()
    }

    private fun switchCamera() {
        if (recording != null) {
            toast("أوقف التسجيل قبل تبديل الكاميرا")
            return
        }
        lens = if (lens == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        bindUseCases()
    }

    private fun updateModeLabel() {
        modeLabel.text = if (lens == CameraSelector.LENS_FACING_FRONT) "SELFIE • $mode" else mode
    }

    private fun updateHud() {
        if (!::hud.isInitialized) return
        hud.visibility = if (hudVisible) View.VISIBLE else View.GONE
        val battery = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val zoom = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f
        val step = camera?.cameraInfo?.exposureState?.exposureCompensationStep?.toFloat() ?: 1f
        val ev = exposureIndex * step
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes / (5L * 1024L * 1024L)
        hud.text = "${if (battery >= 0) "$battery%" else "--"}  بطاقة  ≈$free صورة   " +
            "${String.format(Locale.US, "%+.1f EV", ev)}   ISO AUTO   ${String.format(Locale.US, "%.1fx", zoom)}"
    }

    private fun showMenu() {
        val choices = arrayOf(
            "التعريض: ${exposureLabel()} (لف العجلة أعلى اليسار)",
            "الفلاش: ${flashLabel()}",
            "المؤقت: ${if (timerSeconds == 0) "مطفأ" else "$timerSeconds ثوانٍ"}",
            "الشبكة: ${if (grid) "تشغيل" else "إيقاف"}",
            "معلومات الشاشة: ${if (hudVisible) "تشغيل" else "إيقاف"}",
            "جودة الفيديو: ${qualityLabel()}",
            "الأصوات: ${if (soundOn) "تشغيل" else "إيقاف"}",
            "الاهتزاز: ${if (vibrationOn) "تشغيل" else "إيقاف"}",
            "تبديل الكاميرا",
            "فتح المعرض",
            "حدود الأوضاع اليدوية"
        )
        AlertDialog.Builder(this)
            .setTitle("Alpha 7 Pro • MENU")
            .setItems(choices) { _, selected ->
                when (selected) {
                    0 -> adjustExposure(1)
                    1 -> cycleFlash()
                    2 -> cycleTimer()
                    3 -> setGrid(!grid)
                    4 -> {
                        hudVisible = !hudVisible
                        prefs.edit().putBoolean("hud", hudVisible).apply()
                        updateHud()
                    }
                    5 -> chooseVideoQuality()
                    6 -> {
                        soundOn = !soundOn
                        prefs.edit().putBoolean("sound", soundOn).apply()
                    }
                    7 -> {
                        vibrationOn = !vibrationOn
                        prefs.edit().putBoolean("vibration", vibrationOn).apply()
                    }
                    8 -> switchCamera()
                    9 -> requestGalleryPermission()
                    10 -> showCameraLimits()
                }
            }.show()
    }

    private fun cycleFlash() {
        flashMode = when (flashMode) {
            ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
            ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
        prefs.edit().putInt("flash", flashMode).apply()
        imageCapture?.flashMode = flashMode
        camera?.cameraControl?.enableTorch(flashMode == ImageCapture.FLASH_MODE_ON)
        updateHud()
    }

    private fun cycleTimer() {
        timerSeconds = when (timerSeconds) {
            0 -> 2
            2 -> 5
            5 -> 10
            else -> 0
        }
        prefs.edit().putInt("timer", timerSeconds).apply()
        toast("المؤقت: ${if (timerSeconds == 0) "مطفأ" else "$timerSeconds ثوانٍ"}")
    }

    private fun setGrid(enabled: Boolean) {
        grid = enabled
        (mainPreview.tag as? GridOverlay)?.gridVisible = enabled
        mainPreview.invalidate()
        prefs.edit().putBoolean("grid", enabled).apply()
    }

    private fun chooseVideoQuality() {
        if (recording != null) {
            toast("أوقف التسجيل قبل تغيير الجودة")
            return
        }
        val labels = arrayOf("720p", "1080p", "4K")
        val selected = when (preferredQuality) {
            Quality.HD -> 0
            Quality.UHD -> 2
            else -> 1
        }
        AlertDialog.Builder(this)
            .setTitle("جودة الفيديو")
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                preferredQuality = when (which) {
                    0 -> Quality.HD
                    2 -> Quality.UHD
                    else -> Quality.FHD
                }
                prefs.edit().putString("quality", labels[which]).apply()
                dialog.dismiss()
                bindUseCases()
                toast("سيُستخدم أعلى خيار متاح من ${labels[which]}")
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showCameraLimits() {
        AlertDialog.Builder(this)
            .setTitle("دعم الهاتف")
            .setMessage(
                "أوضاع AUTO / P / A / S / M تحفظ اختيارك، لكن التحكم المستقل في ISO وسرعة الغالق وفتحة العدسة يعتمد على إمكانات Camera2 في الهاتف. " +
                    "هذا الإصدار يطبق تعويض التعريض والتركيز والتقريب عبر CameraX؛ ولا يدّعي التحكم اليدوي الكامل."
            )
            .setPositiveButton("حسناً", null)
            .show()
    }

    private fun showPortraitNotice() {
        AlertDialog.Builder(this)
            .setTitle("PORTRAIT AI")
            .setMessage(
                "العزل الاحترافي للأشخاص والمنتجات والحيوانات ومعالجة الحواف غير متاح في هذا الإصدار؛ " +
                    "لن نعرض معاينة شكلية أو نحفظ صورة معدّلة على أنها عزل حقيقي."
            )
            .setPositiveButton("حسناً", null)
            .show()
    }

    private data class MediaEntry(val uri: Uri, val mime: String, val name: String, val dateAdded: Long)

    private fun showGallery() {
        val entries = queryMedia()
        if (entries.isEmpty()) {
            toast("لا توجد صور أو فيديوهات محفوظة")
            return
        }
        val labels = entries.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("المعرض • ${entries.size}")
            .setItems(labels) { _, index -> openMedia(entries[index]) }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun queryMedia(): List<MediaEntry> {
        val items = mutableListOf<MediaEntry>()
        val sources = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )
        sources.forEach { collection ->
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.DATE_ADDED
            )
            contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val uri = ContentUris.withAppendedId(collection, cursor.getLong(idColumn))
                    items.add(
                        MediaEntry(
                            uri,
                            cursor.getString(mimeColumn) ?: "*/*",
                            cursor.getString(nameColumn) ?: "وسائط",
                            cursor.getLong(dateColumn)
                        )
                    )
                }
            }
        }
        return items.sortedByDescending { it.dateAdded }.take(100)
    }

    private fun openMedia(item: MediaEntry) {
        latestUri = item.uri
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(item.uri, item.mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            toast("لا يوجد تطبيق لفتح هذا الملف")
        }
    }

    private fun confirmDelete() {
        val uri = latestUri
        if (uri == null) {
            requestGalleryPermission()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("حذف الملف الحالي؟")
            .setMessage("سيُحذف الملف نهائياً من معرض الوسائط.")
            .setNegativeButton("إلغاء", null)
            .setPositiveButton("حذف") { _, _ ->
                try {
                    if (contentResolver.delete(uri, null, null) > 0) {
                        latestUri = null
                        toast("تم حذف الملف")
                    } else {
                        toast("تعذر حذف الملف")
                    }
                } catch (_: SecurityException) {
                    toast("لا يملك التطبيق إذناً لحذف هذا الملف")
                }
            }
            .show()
    }

    private fun flashScreen() {
        val overlay = View(this).apply { setBackgroundColor(Color.WHITE); alpha = .85f }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        overlay.animate().alpha(0f).setDuration(120).withEndAction { root.removeView(overlay) }.start()
    }

    private fun clickFeedback() {
        if (vibrationOn) vibrate(18)
    }

    private fun vibrate(milliseconds: Long) {
        val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(milliseconds, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(milliseconds)
        }
    }

    private fun exposureLabel(): String {
        val step = camera?.cameraInfo?.exposureState?.exposureCompensationStep?.toFloat() ?: 1f
        return String.format(Locale.US, "%+.1f EV", exposureIndex * step)
    }

    private fun flashLabel() = when (flashMode) {
        ImageCapture.FLASH_MODE_AUTO -> "تلقائي"
        ImageCapture.FLASH_MODE_ON -> "تشغيل"
        else -> "إيقاف"
    }

    private fun qualityLabel() = when (preferredQuality) {
        Quality.UHD -> "4K"
        Quality.HD -> "720p"
        else -> "1080p"
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        recording?.stop()
        handler.removeCallbacksAndMessages(null)
        if (::cameraExecutor.isInitialized) cameraExecutor.shutdown()
        cameraSound.release()
        super.onDestroy()
    }

    private class DialTouchListener(private val onStep: (Int) -> Unit) : View.OnTouchListener {
        private var previousY = 0f
        private var accumulated = 0f
        private var changed = false
        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    previousY = event.y
                    accumulated = 0f
                    changed = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    accumulated += previousY - event.y
                    previousY = event.y
                    while (abs(accumulated) >= 18f) {
                        val direction = if (accumulated > 0) 1 else -1
                        onStep(direction)
                        changed = true
                        accumulated -= direction * 18f
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!changed) onStep(1)
                    view.performClick()
                    return true
                }
            }
            return true
        }
    }

    private class GridOverlay(context: android.content.Context) : View(context) {
        var gridVisible = false
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x99FFFFFF.toInt()
            strokeWidth = 1.2f
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!gridVisible) return
            for (i in 1..2) {
                canvas.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), paint)
                canvas.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, paint)
            }
        }
    }

    private class FocusReticle(context: android.content.Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.GREEN
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        private var focusX = .5f
        private var focusY = .5f
        private var visible = false

        fun showAt(x: Float, y: Float) {
            focusX = x
            focusY = y
            visible = true
            invalidate()
        }

        fun hide() {
            visible = false
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!visible) return
            val cx = focusX * width
            val cy = focusY * height
            val side = 34f * resources.displayMetrics.density
            canvas.drawRect(cx - side, cy - side, cx + side, cy + side, paint)
        }
    }

    private class CameraLayout(context: android.content.Context) : FrameLayout(context) {
        private val placements = mutableMapOf<View, FloatArray>()
        private val background = ImageView(context)

        init {
            background.setImageResource(R.drawable.camera_body)
            background.scaleType = ImageView.ScaleType.FIT_XY
            addView(background, 0, LayoutParams(-1, -1))
        }

        fun addPercent(view: View, left: Float, top: Float, right: Float, bottom: Float) {
            placements[view] = floatArrayOf(left, top, right, bottom)
            addView(view)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val height = MeasureSpec.getSize(heightMeasureSpec)
            background.measure(
                MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
            )
            placements.forEach { (view, placement) ->
                view.measure(
                    MeasureSpec.makeMeasureSpec(((placement[2] - placement[0]) * width).toInt().coerceAtLeast(1), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(((placement[3] - placement[1]) * height).toInt().coerceAtLeast(1), MeasureSpec.EXACTLY)
                )
            }
            setMeasuredDimension(width, height)
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            background.layout(0, 0, width, height)
            placements.forEach { (view, placement) ->
                view.layout(
                    (placement[0] * width).toInt(),
                    (placement[1] * height).toInt(),
                    (placement[2] * width).toInt(),
                    (placement[3] * height).toInt()
                )
            }
        }
    }
}
