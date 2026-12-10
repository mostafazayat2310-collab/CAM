package com.litecam

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity(), SurfaceHolder.Callback, LiteCamEngine.Listener {

    private lateinit var surfaceView: SurfaceView
    private lateinit var formatBtn: Button
    private lateinit var qualityBtn: Button
    private lateinit var timerText: TextView

    private lateinit var portraitBtn: Button
    private lateinit var blurBtn: Button
    private lateinit var cinematicBtn: Button
    private lateinit var micBtn: Button
    private lateinit var reverbBtn: Button

    private lateinit var flipBtn: Button
    private lateinit var photoBtn: Button
    private lateinit var recordBtn: Button
    private lateinit var scanBtn: Button

    private val ioExecutor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        LiteCamEngine.init(this)
        buildUi()
        requestRequiredPermissions()
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@MainActivity)
        }
        root.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(36), dp(12), dp(12))
            setBackgroundColor(0x66000000)
        }

        formatBtn = makePillButton("MP4 H264").apply {
            setOnClickListener { showFormatDialog() }
        }
        qualityBtn = makePillButton("1080p").apply {
            setOnClickListener { LiteCamEngine.cycleQuality() }
        }
        timerText = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.RED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            visibility = View.INVISIBLE
        }

        topBar.addView(formatBtn, wrapMarginRight(dp(8)))
        topBar.addView(qualityBtn, wrapMarginRight(dp(8)))
        topBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        topBar.addView(timerText)

        root.addView(
            topBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        val bottomContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(10), dp(10), dp(10), dp(24))
            setBackgroundColor(0x77000000)
        }

        val fxRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        }
        portraitBtn = makePillButton("Portrait: OFF").apply {
            setOnClickListener { LiteCamEngine.togglePortrait() }
        }
        blurBtn = makePillButton("Blur: Med").apply {
            setOnClickListener { LiteCamEngine.cycleBlurLevel() }
        }
        cinematicBtn = makePillButton("Cinema: OFF").apply {
            setOnClickListener { LiteCamEngine.toggleCinematic() }
        }
        micBtn = makePillButton("Mic: Pro").apply {
            setOnClickListener { LiteCamEngine.toggleProMic() }
        }
        reverbBtn = makePillButton("Reverb: OFF").apply {
            setOnClickListener { LiteCamEngine.toggleReverb() }
        }
        fxRow.addView(portraitBtn, wrapMarginRight(dp(5)))
        fxRow.addView(blurBtn, wrapMarginRight(dp(5)))
        fxRow.addView(cinematicBtn, wrapMarginRight(dp(5)))
        fxRow.addView(micBtn, wrapMarginRight(dp(5)))
        fxRow.addView(reverbBtn)
        val fxScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(fxRow)
        }
        bottomContainer.addView(fxScroll)

        val mainRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        flipBtn = makeActionButton("Flip", 0xFF333333.toInt()).apply {
            setOnClickListener { LiteCamEngine.flipCamera() }
        }
        photoBtn = makeActionButton("Photo", 0xFF455A64.toInt()).apply {
            setOnClickListener {
                if (hasCameraPermission()) {
                    LiteCamEngine.takePhoto()
                } else {
                    requestRequiredPermissions()
                }
            }
        }
        recordBtn = makeActionButton("REC", 0xFFD32F2F.toInt()).apply {
            setOnClickListener {
                if (LiteCamEngine.isRecording) {
                    LiteCamEngine.stopRecording(this@MainActivity)
                } else {
                    if (hasCameraAndAudioPermissions()) {
                        LiteCamEngine.startRecording(this@MainActivity)
                    } else {
                        requestRequiredPermissions()
                    }
                }
            }
        }
        scanBtn = makeActionButton("Scan", 0xFF1976D2.toInt()).apply {
            setOnClickListener { startDocumentScan() }
        }

        mainRow.addView(flipBtn, LinearLayout.LayoutParams(dp(72), dp(48)).apply { marginEnd = dp(10) })
        mainRow.addView(photoBtn, LinearLayout.LayoutParams(dp(76), dp(48)).apply { marginEnd = dp(10) })
        mainRow.addView(recordBtn, LinearLayout.LayoutParams(dp(92), dp(54)).apply { marginEnd = dp(10) })
        mainRow.addView(scanBtn, LinearLayout.LayoutParams(dp(72), dp(48)))
        bottomContainer.addView(mainRow)

        root.addView(
            bottomContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )

        setContentView(root)
    }

    private fun makePillButton(label: String): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(9), dp(4), dp(9), dp(4))
            minHeight = dp(34)
            minimumHeight = dp(34)
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(0x99222222.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0x66FFFFFF)
            }
        }
    }

    private fun makeActionButton(label: String, bgColor: Int): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(24).toFloat()
            }
        }
    }

    private fun wrapMarginRight(marginPx: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = marginPx }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun showFormatDialog() {
        if (LiteCamEngine.isRecording) return
        val all = VideoFormatOption.entries
        val labels = all.map { it.label }.toTypedArray()
        val currentIdx = all.indexOf(LiteCamEngine.selectedFormat)
        AlertDialog.Builder(this)
            .setTitle("Video Format")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                LiteCamEngine.setFormat(all[which])
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startDocumentScan() {
        try {
            val options = GmsDocumentScannerOptions.Builder()
                .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                .setGalleryImportAllowed(true)
                .setPageLimit(20)
                .setResultFormats(
                    GmsDocumentScannerOptions.RESULT_FORMAT_JPEG,
                    GmsDocumentScannerOptions.RESULT_FORMAT_PDF
                )
                .build()
            val scanner = GmsDocumentScanning.getClient(options)
            scanner.getStartScanIntent(this)
                .addOnSuccessListener { intentSender ->
                    try {
                        startIntentSenderForResult(intentSender, REQUEST_CODE_SCAN, null, 0, 0, 0)
                    } catch (t: Throwable) {
                        onToast("Scanner launch failed: ${t.message}")
                    }
                }
                .addOnFailureListener { e ->
                    onToast("Document scanner unavailable (Play Services missing?): ${e.message}")
                }
        } catch (t: Throwable) {
            onToast("Document scanner error: ${t.message}")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_SCAN && resultCode == RESULT_OK) {
            val result = GmsDocumentScanningResult.fromActivityResultIntent(data) ?: return
            ioExecutor.execute {
                saveScanResults(result)
            }
        }
    }

    private fun saveScanResults(result: GmsDocumentScanningResult) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        var savedCount = 0

        result.pages?.forEachIndexed { idx, page ->
            val srcUri = page.imageUri
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "Scan_${stamp}_${idx + 1}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LiteCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            if (copyUriToMediaStore(srcUri, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)) {
                savedCount++
            }
        }

        result.pdf?.let { pdf ->
            val values = ContentValues().apply {
                put(MediaStore.Files.FileColumns.DISPLAY_NAME, "Scan_${stamp}.pdf")
                put(MediaStore.Files.FileColumns.MIME_TYPE, "application/pdf")
                put(MediaStore.Files.FileColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/LiteCam")
                put(MediaStore.Files.FileColumns.IS_PENDING, 1)
            }
            if (copyUriToMediaStore(pdf.uri, MediaStore.Files.getContentUri("external"), values)) {
                savedCount++
            }
        }

        runOnUiThread {
            Toast.makeText(this, "Saved $savedCount scan file(s) to LiteCam folders", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyUriToMediaStore(srcUri: Uri, tableUri: Uri, values: ContentValues): Boolean {
        return try {
            val dstUri = contentResolver.insert(tableUri, values) ?: return false
            contentResolver.openInputStream(srcUri)?.use { input ->
                contentResolver.openOutputStream(dstUri)?.use { output ->
                    input.copyTo(output)
                }
            }
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            contentResolver.update(dstUri, done, null, null)
            true
        } catch (t: Throwable) {
            onToast("Save scan failed: ${t.message}")
            false
        }
    }

    private fun requestRequiredPermissions() {
        val perms = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_CODE_PERMS)
        } else {
            LiteCamEngine.openCameraIfNeeded()
        }
    }

    private fun hasCameraPermission(): Boolean {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasCameraAndAudioPermissions(): Boolean {
        return hasCameraPermission() &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMS) {
            if (hasCameraPermission()) {
                LiteCamEngine.openCameraIfNeeded()
            } else {
                onToast("Camera permission is required")
            }
        }
    }

    override fun onStart() {
        super.onStart()
        LiteCamEngine.setListener(this)
        updateUiState()
        if (hasCameraPermission()) {
            LiteCamEngine.openCameraIfNeeded()
        }
    }

    override fun onStop() {
        super.onStop()
        LiteCamEngine.setListener(null)
        LiteCamEngine.onActivityStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdown()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val frame = holder.surfaceFrame
        LiteCamEngine.attachPreviewSurface(holder.surface, frame.width(), frame.height())
        if (hasCameraPermission()) {
            LiteCamEngine.openCameraIfNeeded()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        LiteCamEngine.resizePreview(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        LiteCamEngine.detachPreviewSurfaceSync()
    }

    override fun onStateChanged() {
        updateUiState()
    }

    override fun onTimerTick(elapsedSec: Long) {
        val m = elapsedSec / 60
        val s = elapsedSec % 60
        timerText.text = String.format(Locale.US, "%02d:%02d", m, s)
    }

    override fun onToast(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun updateUiState() {
        val rec = LiteCamEngine.isRecording
        formatBtn.text = LiteCamEngine.selectedFormat.shortLabel
        qualityBtn.text = LiteCamEngine.selectedQuality.label
        formatBtn.isEnabled = !rec
        qualityBtn.isEnabled = !rec
        formatBtn.alpha = if (rec) 0.45f else 1f
        qualityBtn.alpha = if (rec) 0.45f else 1f

        val portraitOn = LiteCamEngine.isPortraitEnabled()
        portraitBtn.text = if (portraitOn) "Portrait: ON" else "Portrait: OFF"
        blurBtn.text = "Blur: ${LiteCamEngine.blurLevel.label}"
        blurBtn.visibility = if (portraitOn) View.VISIBLE else View.GONE
        cinematicBtn.text = if (LiteCamEngine.cinematicEnabled) "Cinema: ON" else "Cinema: OFF"
        micBtn.text = if (LiteCamEngine.proMicEnabled) "Mic: Pro" else "Mic: Raw"
        reverbBtn.text = if (LiteCamEngine.reverbEnabled) "Reverb: ON" else "Reverb: OFF"

        recordBtn.text = if (rec) "STOP" else "REC"
        timerText.visibility = if (rec) View.VISIBLE else View.INVISIBLE
        if (!rec) timerText.text = "00:00"
    }

    companion object {
        private const val REQUEST_CODE_PERMS = 101
        private const val REQUEST_CODE_SCAN = 102
    }
}
