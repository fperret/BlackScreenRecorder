package com.blackscreenrecorder

import android.Manifest
import android.app.AlertDialog
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.util.Range
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.DynamicRange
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

private enum class VideoQuality(val label: String, val cameraXQuality: Quality) {
    HD("720p", Quality.HD),
    FULL_HD("1080p", Quality.FHD),
    UHD("4K", Quality.UHD)
}

class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var recordButton: TextView
    private lateinit var settingsButton: TextView
    private var cameraController: LifecycleCameraController? = null
    private var activeRecording: Recording? = null
    private var selectedQuality = VideoQuality.HD
    private var selectedFrameRate = 30
    private var brightnessBeforeRecording: Float? = null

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
        root.addView(
            previewView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(
            View(this).apply { setBackgroundColor(Color.BLACK) },
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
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
            bindToLifecycle(this@MainActivity)
        }
        cameraController = controller
        previewView.controller = controller
        recordButton.isEnabled = true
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
                text = when (supported) {
                    true -> "${frameRate} fps"
                    false -> "${frameRate} fps — non disponible"
                    null -> "${frameRate} fps — compatibilité inconnue"
                }
                isEnabled = supported != false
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
                frameRateSupported == false ->
                    "${pendingFrameRate} fps n’est pas pris en charge par cette caméra."
                qualitySupported == null || frameRateSupported == null ->
                    "Compatibilité inconnue. La combinaison exacte n’est pas vérifiable avant l’enregistrement."
                else ->
                    "Qualité et fréquence prises en charge séparément ; leur compatibilité combinée n’est pas garantie par l’appareil."
            }

            val canApply = !isBlockedCombination(pendingQuality, pendingFrameRate) &&
                qualitySupported != false && frameRateSupported != false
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
