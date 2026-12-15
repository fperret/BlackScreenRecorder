package com.blackscreenrecorder

import android.Manifest
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.TonemapCurve
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.util.Range
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.DynamicRange
import androidx.camera.core.FocusMeteringAction
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.camera.view.video.AudioConfig
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recording
import androidx.camera.video.Recorder
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class VideoQuality(val label: String, val cameraXQuality: Quality) {
    HD("720p", Quality.HD),
    FULL_HD("1080p", Quality.FHD),
    UHD("4K", Quality.UHD)
}

class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var previewCover: View
    private lateinit var gestureLayer: View
    private lateinit var gestureHint: TextView
    private lateinit var previewToggle: Switch
    private lateinit var recordButton: TextView
    private lateinit var settingsButton: TextView
    private var cameraController: LifecycleCameraController? = null
    private var activeRecording: Recording? = null
    private var selectedQuality = VideoQuality.HD
    private var selectedFrameRate = 30
    private var brightnessBeforeRecording: Float? = null
    private var previewModeEnabled = false
    private var contrastSupported = false
    private var contrastLevel = 1f
    private var lastAppliedContrastLevel = 1f
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var gestureStartExposureIndex = 0
    private var gestureStartContrastX = 0f
    private var gestureStartContrastY = 0f
    private var gestureStartContrastLevel = 1f
    private var contrastGestureChanged = false
    private var currentGestureWasMultiFinger = false
    private var zoomRatioDuringGesture = 1f
    private var scaleGestureDetector: ScaleGestureDetector? = null
    private var gestureTouchSlop = 0

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasRequiredPermissions()) {
                startCamera()
            } else {
                Toast.makeText(
                    this,
                    "Autorisez les accès demandés pour enregistrer.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        createCameraScreen()
        hideStatusBar()

        if (hasRequiredPermissions()) {
            startCamera()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideStatusBar()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::previewView.isInitialized) {
            previewView.layoutParams = previewViewportLayoutParams()
        }
    }

    override fun onStop() {
        activeRecording?.stop()
        restoreScreenBrightness()
        super.onStop()
    }

    private fun createCameraScreen() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        // CameraX shares PreviewView's aspect ratio with the video capture viewport.
        root.addView(previewView, previewViewportLayoutParams())
        previewCover = View(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(
            previewCover,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        gestureLayer = CameraGestureLayer(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        root.addView(
            gestureLayer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        gestureTouchSlop = ViewConfiguration.get(this).scaledTouchSlop
        scaleGestureDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    val state = cameraController?.cameraInfo?.zoomState?.value ?: return false
                    zoomRatioDuringGesture = state.zoomRatio
                    return state.maxZoomRatio > state.minZoomRatio
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val controller = cameraController ?: return false
                    val state = controller.cameraInfo?.zoomState?.value ?: return false
                    zoomRatioDuringGesture = (zoomRatioDuringGesture * detector.scaleFactor)
                        .coerceIn(state.minZoomRatio, state.maxZoomRatio)
                    controller.setZoomRatio(zoomRatioDuringGesture)
                    gestureHint.text = "Zoom ${String.format(Locale.getDefault(), "%.1f", zoomRatioDuringGesture)}×"
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    if (previewModeEnabled) updateGestureHint()
                }
            }
        )

        gestureHint = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(0xAA202020.toInt())
                cornerRadius = dp(10).toFloat()
            }
            visibility = View.GONE
        }
        root.addView(
            gestureHint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                leftMargin = dp(24)
                rightMargin = dp(24)
                topMargin = dp(72)
            }
        )

        previewToggle = Switch(this).apply {
            text = "Aperçu"
            textSize = 14f
            setTextColor(Color.WHITE)
            isEnabled = false
            setOnCheckedChangeListener { _, checked -> setPreviewMode(checked) }
        }
        root.addView(
            previewToggle,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                rightMargin = dp(16)
                bottomMargin = dp(48)
            }
        )

        recordButton = TextView(this).apply {
            text = "●"
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(Color.RED)
            setPadding(0, 0, 0, 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCC202020.toInt())
            }
            contentDescription = "Démarrer l’enregistrement vidéo"
            setOnClickListener { onRecordButtonPressed() }
        }
        val buttonParams = FrameLayout.LayoutParams(
            dp(64),
            dp(64),
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = dp(40)
        }
        root.addView(recordButton, buttonParams)

        settingsButton = TextView(this).apply {
            text = "⚙"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC202020.toInt())
            contentDescription = "Réglages vidéo"
            setOnClickListener {
                if (activeRecording == null) {
                    showSettingsDialog()
                }
            }
        }
        val settingsParams = FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.START)
            .apply {
                leftMargin = dp(24)
                bottomMargin = dp(40)
            }
        root.addView(settingsButton, settingsParams)
        setContentView(root)
    }

    private fun previewViewportLayoutParams(): FrameLayout.LayoutParams {
        val displayWidth = resources.displayMetrics.widthPixels
        val displayHeight = resources.displayMetrics.heightPixels
        val (width, height) = if (displayHeight >= displayWidth) {
            val viewportHeight = displayHeight - displayHeight % 16
            Pair(viewportHeight * 9 / 16, viewportHeight)
        } else {
            val viewportWidth = displayWidth - displayWidth % 16
            Pair(viewportWidth, viewportWidth * 9 / 16)
        }
        return FrameLayout.LayoutParams(width, height, Gravity.CENTER)
    }

    private fun hasRequiredPermissions(): Boolean =
        requiredPermissions().all { permission ->
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        }

    private fun requestPermissions() {
        permissionLauncher.launch(requiredPermissions())
    }

    private fun requiredPermissions(): Array<String> {
        val permissions = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return permissions.toTypedArray()
    }

    private fun startCamera() {
        val controller = LifecycleCameraController(this).apply {
            setEnabledUseCases(CameraController.VIDEO_CAPTURE)
            setVideoCaptureQualitySelector(QualitySelector.from(selectedQuality.cameraXQuality))
            setVideoCaptureTargetFrameRate(Range(selectedFrameRate, selectedFrameRate))
            setPinchToZoomEnabled(false)
            bindToLifecycle(this@MainActivity)
        }
        cameraController = controller
        previewView.controller = controller
        contrastSupported = supportsContrast(controller.cameraInfo)
        previewToggle.isEnabled = true
        recordButton.isEnabled = true
        if (previewModeEnabled) updateGestureHint()
    }

    private fun setPreviewMode(enabled: Boolean) {
        val showPreview = enabled && activeRecording == null
        previewModeEnabled = showPreview
        if (previewToggle.isChecked != showPreview) {
            previewToggle.isChecked = showPreview
        }
        previewCover.visibility = if (showPreview) View.GONE else View.VISIBLE
        gestureLayer.visibility = if (showPreview) View.VISIBLE else View.GONE
        gestureHint.visibility = if (showPreview) View.VISIBLE else View.GONE
        if (showPreview) updateGestureHint()
    }

    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun supportsContrast(cameraInfo: CameraInfo?): Boolean {
        if (cameraInfo == null) return false
        return try {
            Camera2CameraInfo.from(cameraInfo)
                .getCameraCharacteristic(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
                ?.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE) == true
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun updateGestureHint() {
        val cameraInfo = cameraController?.cameraInfo
        val zoomState = cameraInfo?.zoomState?.value
        val exposureState = cameraInfo?.exposureState
        val lines = mutableListOf<String>()
        lines.add("Touchez l’image pour régler la mise au point et l’exposition")
        lines.add(
            if (zoomState != null && zoomState.maxZoomRatio > zoomState.minZoomRatio) {
                "Pincez pour zoomer"
            } else {
                "Zoom indisponible"
            }
        )
        lines.add(
            if (exposureState?.isExposureCompensationSupported == true) {
                val exposureEv = exposureState.exposureCompensationIndex *
                    exposureState.exposureCompensationStep.toFloat()
                "Glissez verticalement : exposition ${formatExposure(exposureEv)} EV"
            } else {
                "Exposition indisponible"
            }
        )
        lines.add(
            if (contrastSupported) {
                "Glissez horizontalement à deux doigts : contraste"
            } else {
                "Contraste non pris en charge par cette caméra"
            }
        )
        gestureHint.text = lines.joinToString("\n")
    }

    private fun formatExposure(value: Float): String =
        String.format(Locale.getDefault(), "%+.1f", value)

    private fun handlePreviewTouch(event: MotionEvent, isTap: Boolean): Boolean {
        scaleGestureDetector?.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                currentGestureWasMultiFinger = false
                contrastGestureChanged = false
                gestureStartX = event.x
                gestureStartY = event.y
                gestureStartExposureIndex = cameraController?.cameraInfo
                    ?.exposureState?.exposureCompensationIndex ?: 0
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                currentGestureWasMultiFinger = true
                if (event.pointerCount == 2) {
                    val (x, y) = pointerCentroid(event)
                    gestureStartContrastX = x
                    gestureStartContrastY = y
                    gestureStartContrastLevel = contrastLevel
                    contrastGestureChanged = false
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (currentGestureWasMultiFinger && event.pointerCount >= 2) {
                    updateContrastFromGesture(event)
                } else if (!currentGestureWasMultiFinger && event.pointerCount == 1 &&
                    scaleGestureDetector?.isInProgress != true
                ) {
                    showExposurePreview(event.y)
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount == 2 && contrastGestureChanged) {
                    applyContrastLevel(contrastLevel)
                    lastAppliedContrastLevel = contrastLevel
                    updateGestureHint()
                }
            }

            MotionEvent.ACTION_UP -> {
                if (!currentGestureWasMultiFinger) {
                    if (isTap) {
                        startFocusAndMetering(event.x, event.y)
                    } else {
                        commitExposure(event.y)
                    }
                }
                currentGestureWasMultiFinger = false
                if (!isTap) updateGestureHint()
            }

            MotionEvent.ACTION_CANCEL -> {
                currentGestureWasMultiFinger = false
                contrastGestureChanged = false
                updateGestureHint()
            }
        }
        return true
    }

    private fun startFocusAndMetering(x: Float, y: Float) {
        val cameraControl = cameraController?.cameraControl ?: return
        if (!previewModeEnabled || previewView.width == 0 || previewView.height == 0) return

        val point = previewView.meteringPointFactory.createPoint(
            x - previewView.x,
            y - previewView.y
        )
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()

        gestureHint.text = "Mise au point et exposition automatiques..."
        val future = cameraControl.startFocusAndMetering(action)
        future.addListener({
            try {
                val result = future.get()
                gestureHint.text = if (result.isFocusSuccessful) {
                    "Mise au point et exposition ajustées"
                } else {
                    "Exposition mesurée ; mise au point non confirmée"
                }
                gestureHint.postDelayed({
                    if (previewModeEnabled) updateGestureHint()
                }, 1500L)
            } catch (_: CancellationException) {
            } catch (_: ExecutionException) {
                Toast.makeText(this, "Impossible de faire la mise au point.", Toast.LENGTH_SHORT).show()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                Toast.makeText(this, "Impossible de faire la mise au point.", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun showExposurePreview(y: Float) {
        val index = exposureIndexForDrag(y) ?: return
        val exposureState = cameraController?.cameraInfo?.exposureState ?: return
        val ev = index * exposureState.exposureCompensationStep.toFloat()
        gestureHint.text = "Exposition ${formatExposure(ev)} EV"
    }

    private fun commitExposure(y: Float) {
        val index = exposureIndexForDrag(y) ?: return
        if (index == gestureStartExposureIndex) return
        val cameraControl = cameraController?.cameraControl ?: return
        val future = cameraControl.setExposureCompensationIndex(index)
        future.addListener({
            try {
                future.get()
                if (previewModeEnabled) updateGestureHint()
            } catch (_: CancellationException) {
            } catch (_: ExecutionException) {
                Toast.makeText(this, "Impossible de régler l’exposition.", Toast.LENGTH_SHORT).show()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                Toast.makeText(this, "Impossible de régler l’exposition.", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun exposureIndexForDrag(y: Float): Int? {
        val exposureState = cameraController?.cameraInfo?.exposureState ?: return null
        if (!exposureState.isExposureCompensationSupported) return null
        val range = exposureState.exposureCompensationRange
        val rangeSpan = range.upper - range.lower
        if (rangeSpan == 0 || gestureLayer.height == 0) return null
        val delta = ((gestureStartY - y) / gestureLayer.height * rangeSpan).roundToInt()
        return (gestureStartExposureIndex + delta).coerceIn(range.lower, range.upper)
    }

    private fun updateContrastFromGesture(event: MotionEvent) {
        if (!contrastSupported) return
        val (x, y) = pointerCentroid(event)
        val deltaX = x - gestureStartContrastX
        val deltaY = y - gestureStartContrastY
        if (abs(deltaX) < gestureTouchSlop || abs(deltaX) <= abs(deltaY) * 1.25f) return
        val width = gestureLayer.width.takeIf { it > 0 } ?: return
        val nextLevel = (gestureStartContrastLevel + deltaX / width * 1.3f)
            .coerceIn(0.5f, 1.8f)
        if (abs(nextLevel - contrastLevel) < 0.02f) return
        contrastLevel = nextLevel
        contrastGestureChanged = true
        gestureHint.text = "Contraste ${String.format(Locale.getDefault(), "%.1f", contrastLevel)}×"
        if (abs(contrastLevel - lastAppliedContrastLevel) >= 0.12f) {
            applyContrastLevel(contrastLevel)
            lastAppliedContrastLevel = contrastLevel
        }
    }

    private fun pointerCentroid(event: MotionEvent): Pair<Float, Float> {
        var x = 0f
        var y = 0f
        for (index in 0 until event.pointerCount) {
            x += event.getX(index)
            y += event.getY(index)
        }
        return Pair(x / event.pointerCount, y / event.pointerCount)
    }

    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun applyContrastLevel(level: Float) {
        val cameraControl = cameraController?.cameraControl ?: return
        val camera2Control = try {
            Camera2CameraControl.from(cameraControl)
        } catch (_: IllegalArgumentException) {
            contrastSupported = false
            updateGestureHint()
            return
        }
        val curve = createContrastCurve(level)
        val options = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(
                CaptureRequest.TONEMAP_MODE,
                CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE
            )
            .setCaptureRequestOption(CaptureRequest.TONEMAP_CURVE, curve)
            .build()
        val future = camera2Control.setCaptureRequestOptions(options)
        future.addListener({
            try {
                future.get()
            } catch (_: CancellationException) {
            } catch (_: ExecutionException) {
                Toast.makeText(this, "Impossible de régler le contraste.", Toast.LENGTH_SHORT).show()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                Toast.makeText(this, "Impossible de régler le contraste.", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun createContrastCurve(level: Float): TonemapCurve {
        fun channelCurve(): FloatArray = FloatArray(34).apply {
            for (index in 0..16) {
                val x = index / 16f
                this[index * 2] = x
                this[index * 2 + 1] = ((x - 0.5f) * level + 0.5f).coerceIn(0f, 1f)
            }
        }
        return TonemapCurve(channelCurve(), channelCurve(), channelCurve())
    }

    private fun onRecordButtonPressed() {
        if (!hasRequiredPermissions()) {
            requestPermissions()
            return
        }
        if (activeRecording != null) {
            activeRecording?.stop()
            recordButton.isEnabled = false
            return
        }
        startRecording()
    }

    private fun startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(
                this,
                "Autorisez l’accès au microphone pour enregistrer.",
                Toast.LENGTH_SHORT
            ).show()
            requestPermissions()
            return
        }
        if (isBlockedCombination(selectedQuality, selectedFrameRate)) {
            Toast.makeText(
                this,
                "La combinaison 4K à 60 fps est désactivée car sa compatibilité ne peut pas être vérifiée.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val controller = cameraController ?: run {
            Toast.makeText(this, "La caméra n’est pas encore prête.", Toast.LENGTH_SHORT).show()
            return
        }
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "video_$timestamp.mp4"
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/Enregistreur video")
            } else {
                val moviesDirectory = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "Enregistreur video"
                )
                if ((!moviesDirectory.exists() && !moviesDirectory.mkdirs()) ||
                    !moviesDirectory.isDirectory
                ) {
                    Toast.makeText(
                        this@MainActivity,
                        "Impossible de créer le dossier des vidéos.",
                        Toast.LENGTH_SHORT
                    ).show()
                    recordButton.isEnabled = true
                    return
                }
                @Suppress("DEPRECATION")
                put(
                    MediaStore.MediaColumns.DATA,
                    File(moviesDirectory, fileName).absolutePath
                )
            }
        }
        val outputOptions = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )
            .setContentValues(contentValues)
            .build()

        recordButton.isEnabled = false
        settingsButton.visibility = View.GONE
        previewToggle.visibility = View.GONE
        setPreviewMode(false)
        activeRecording = controller.startRecording(
            outputOptions,
            AudioConfig.create(true),
            ContextCompat.getMainExecutor(this)
        ) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    dimScreenForRecording()
                    recordButton.text = "■"
                    recordButton.setTextColor(Color.WHITE)
                    recordButton.contentDescription = "Arrêter l’enregistrement vidéo"
                    recordButton.isEnabled = true
                }

                is VideoRecordEvent.Finalize -> {
                    activeRecording = null
                    restoreScreenBrightness()
                    recordButton.text = "●"
                    recordButton.setTextColor(Color.RED)
                    recordButton.contentDescription = "Démarrer l’enregistrement vidéo"
                    recordButton.isEnabled = true
                    settingsButton.visibility = View.VISIBLE
                    previewToggle.visibility = View.VISIBLE
                    if (event.hasError()) {
                        Toast.makeText(
                            this,
                            "Échec de l’enregistrement (${event.error}).",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private fun showSettingsDialog() {
        val controller = cameraController
        val cameraInfo = controller?.cameraInfo
        val videoCapabilities = cameraInfo?.let(Recorder::getVideoCapabilities)
        var pendingQuality = selectedQuality
        var pendingFrameRate = selectedFrameRate

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        content.addView(sectionTitle("Qualité vidéo"))
        val qualityGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        val qualityButtonIds = VideoQuality.values().associateWith { quality ->
            val supported = videoCapabilities?.isQualitySupported(
                quality.cameraXQuality,
                DynamicRange.SDR
            )
            val button = RadioButton(this).apply {
                id = View.generateViewId()
                text = when (supported) {
                    true -> quality.label
                    false -> "${quality.label} — non disponible"
                    null -> "${quality.label} — compatibilité inconnue"
                }
                isEnabled = supported != false
                isChecked = quality == pendingQuality
            }
            qualityGroup.addView(button)
            button.id
        }
        content.addView(qualityGroup)

        content.addView(sectionTitle("Images par seconde"))
        val frameRateGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        val frameRateButtonIds = listOf(30, 60).associateWith { frameRate ->
            val supported = cameraInfo?.supportedFrameRateRanges
                ?.any { it.contains(frameRate) }
            val button = RadioButton(this).apply {
                id = View.generateViewId()
                text = if (supported == true) {
                    "$frameRate fps"
                } else {
                    "${frameRate} fps — compatibilité à vérifier"
                }
                isEnabled = true
                isChecked = frameRate == pendingFrameRate
            }
            frameRateGroup.addView(button)
            button.id
        }
        content.addView(frameRateGroup)

        val compatibilityView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(0, dp(12), 0, dp(8))
        }
        content.addView(compatibilityView)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Réglages vidéo")
            .setView(content)
            .setNegativeButton("Annuler", null)
            .setPositiveButton("Appliquer", null)
            .create()

        fun updateCompatibility() {
            val qualitySupported = videoCapabilities?.isQualitySupported(
                pendingQuality.cameraXQuality,
                DynamicRange.SDR
            )
            val frameRateSupported = cameraInfo?.supportedFrameRateRanges
                ?.any { it.contains(pendingFrameRate) }

            compatibilityView.text = when {
                isBlockedCombination(pendingQuality, pendingFrameRate) ->
                    "4K à 60 fps est bloqué : CameraX ne peut pas confirmer que cette combinaison fonctionne."
                qualitySupported == false ->
                    "La qualité ${pendingQuality.label} n’est pas prise en charge par cette caméra."
                qualitySupported == null || frameRateSupported == null ->
                    "Compatibilité inconnue. La combinaison exacte n’est pas vérifiable avant l’enregistrement."
                !frameRateSupported ->
                    "CameraX ne confirme pas ${pendingFrameRate} fps avec cette qualité ; la fréquence sera demandée au démarrage."
                else ->
                    "Qualité et fréquence prises en charge séparément ; leur compatibilité combinée n’est pas garantie par l’appareil."
            }

            val canApply = !isBlockedCombination(pendingQuality, pendingFrameRate) &&
                qualitySupported != false
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = canApply
        }

        qualityGroup.setOnCheckedChangeListener { _, checkedId ->
            pendingQuality = qualityButtonIds.entries
                .firstOrNull { it.value == checkedId }?.key ?: pendingQuality
            updateCompatibility()
        }
        frameRateGroup.setOnCheckedChangeListener { _, checkedId ->
            pendingFrameRate = frameRateButtonIds.entries
                .firstOrNull { it.value == checkedId }?.key ?: pendingFrameRate
            updateCompatibility()
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                selectedQuality = pendingQuality
                selectedFrameRate = pendingFrameRate
                cameraController?.apply {
                    setVideoCaptureQualitySelector(
                        QualitySelector.from(selectedQuality.cameraXQuality)
                    )
                    setVideoCaptureTargetFrameRate(
                        Range(selectedFrameRate, selectedFrameRate)
                    )
                }
                dialog.dismiss()
            }
            updateCompatibility()
        }
        dialog.show()
    }

    private fun dimScreenForRecording() {
        val attributes = window.attributes
        if (brightnessBeforeRecording == null) {
            brightnessBeforeRecording = attributes.screenBrightness
        }
        attributes.screenBrightness = 0f
        window.attributes = attributes
    }

    private fun restoreScreenBrightness() {
        val brightness = brightnessBeforeRecording ?: return
        window.attributes = window.attributes.apply {
            screenBrightness = brightness
        }
        brightnessBeforeRecording = null
    }

    private fun hideStatusBar() {
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.statusBars())
        }
    }

    private fun sectionTitle(title: String): TextView =
        TextView(this).apply {
            text = title
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(4))
        }

    private fun isBlockedCombination(quality: VideoQuality, frameRate: Int): Boolean =
        quality == VideoQuality.UHD && frameRate == 60

    private inner class CameraGestureLayer(context: Context) : View(context) {
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val isTap = event.actionMasked == MotionEvent.ACTION_UP &&
                !currentGestureWasMultiFinger &&
                abs(event.x - gestureStartX) <= gestureTouchSlop &&
                abs(event.y - gestureStartY) <= gestureTouchSlop
            val handled = handlePreviewTouch(event, isTap)
            if (isTap) performClick()
            return handled
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
