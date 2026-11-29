package com.theoutcasts.livescanner

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCaptureService : Service() {
    companion object {
        const val ACTION_START = "com.theoutcasts.livescanner.START"
        const val ACTION_STOP = "com.theoutcasts.livescanner.STOP"
        const val ACTION_STATUS = "com.theoutcasts.livescanner.STATUS"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_STATUS = "status"
        const val EXTRA_OCR_LANGUAGE = "ocr_language"

        private const val CHANNEL_ID = "outcasts_scanner"
        private const val ALERT_CHANNEL_ID = "outcasts_scammer_alerts"
        private const val NOTIFICATION_ID = 1001
        private const val ALERT_NOTIFICATION_ID = 1002
        private const val PREF_LAST_STATUS = "live_scanner_last_status"
        private const val TAG = "OutcastsScanner"
        private const val API_URL =
            "https://the-outcast-welcome-bot-production.up.railway.app/api/live-scan"

        private val TAG_PATTERN = Regex("(?i)^[^a-z0-9]*([a-z0-9]{4,6})[^a-z0-9]*$")
        private val LEVEL_PATTERN = Regex("(?i)\\b(?:l[vv][li1]|level)\\.?\\s*\\d{1,5}\\b")
        private val LEVEL_AND_TAG_PATTERN = Regex("(?i)\\b(?:l[vv][li1]|level)\\.?\\s*\\d{1,5}\\s+([a-z0-9]{4,6})\\b")
        private const val DEFAULT_OCR_LANGUAGE = "eng"
        private val SUPPORTED_OCR_LANGUAGES = setOf("eng")
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private val processingImage = AtomicBoolean(false)
    @Volatile private var firstFrameReported = false
    @Volatile private var stopping = false
    private var tessBaseAPI: TessBaseAPI? = null
    private val ocrExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var lastReportedTag: String? = null
    @Volatile private var lastOcrDiagnosticAt = 0L
    @Volatile private var lastDiagnosticImagesAt = 0L

    private var candidateTag: String? = null
    private var candidateName: String? = null
    private var candidateCount = 0
    @Volatile private var lastCandidateSeenAt = 0L
    private val submittedTags = mutableSetOf<String>()
    private val networkExecutor = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopScanner("Scanner stopped.")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultData == null) {
                    stopScanner("Could not start: screen capture permission data was missing.")
                    return START_NOT_STICKY
                }

                try {
                    stopping = false
                    candidateTag = null
                    candidateName = null
                    candidateCount = 0
                    lastCandidateSeenAt = 0L
                    lastReportedTag = null
                    lastOcrDiagnosticAt = 0L
                    lastDiagnosticImagesAt = 0L
                    submittedTags.clear()
                    startAsForegroundService()
                    // English is the only supported OCR language.
                    val requestedLanguage = DEFAULT_OCR_LANGUAGE
                    prepareTesseract(requestedLanguage)
                    startScanner(resultCode, resultData)
                } catch (e: Exception) {
                    Log.e(TAG, "Scanner startup failed", e)
                    stopScanner("Scanner failed to start: ${e.message ?: "unknown error"}")
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsForegroundService() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Live Tag Scanner", NotificationManager.IMPORTANCE_LOW)
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "Scammer match alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts when a scanned player tag exactly matches the scammer masterlist."
                    enableVibration(true)
                }
            )
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("The Outcasts Live Scanner")
            .setContentText("Screen scanning is active")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startScanner(resultCode: Int, resultData: Intent) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)

        val width = metrics.widthPixels
        val height = metrics.heightPixels
        if (width <= 0 || height <= 0) {
            throw IllegalStateException("Invalid screen dimensions: ${width}x${height}")
        }

        captureThread = HandlerThread("OutcastsScreenCapture").also { it.start() }
        captureHandler = Handler(captureThread!!.looper)
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)
            ?: throw IllegalStateException("Android did not create a screen capture session.")

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection was stopped by Android")
                if (!stopping) stopScanner("Android stopped screen sharing.")
            }
        }, captureHandler)

        imageReader?.setOnImageAvailableListener({ reader ->
            processLatestImage(reader)
        }, captureHandler)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "OutcastsLiveScanner",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            captureHandler
        ) ?: throw IllegalStateException("Android did not create the virtual display.")

        Log.i(TAG, "Screen capture started: ${width}x${height}, density=${metrics.densityDpi}")
        sendStatus("Screen capture is active. Waiting for the first frame...")
    }

    private fun processLatestImage(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            Log.e(TAG, "Could not acquire screen image", e)
            null
        } ?: return

        if (!processingImage.compareAndSet(false, true)) {
            image.close()
            return
        }

        val profileCrops = try {
            createProfileCandidates(imageToBitmap(image))
        } catch (e: Exception) {
            Log.e(TAG, "Could not convert/crop screen image", e)
            emptyList()
        } finally {
            image.close()
        }

        if (profileCrops.isEmpty()) {
            processingImage.set(false)
            sendStatus("A screen frame arrived, but it could not be converted into profile scan areas.")
            return
        }

        if (!firstFrameReported) {
            firstFrameReported = true
            val firstCrop = profileCrops.first()
            val sample = sampleBitmapPixels(firstCrop)
            Log.i(
                TAG,
                "First frame produced ${profileCrops.size} profile scan area(s); " +
                    "first=${firstCrop.width}x${firstCrop.height}; " +
                    "brightness=${sample.first}; variation=${sample.second}"
            )
            sendStatus("Screen frame received. Checking the full game view and both split-screen sides...")
        }

        ocrExecutor.execute {
            var diagnosticCrop: Bitmap? = null
            var diagnosticOcr: Bitmap? = null
            var recognisedForDiagnostic = ""
            try {
                val api = tessBaseAPI ?: throw IllegalStateException("Tesseract is not initialised.")
                var detected: Pair<String, String?>? = null

                // Check each half first to keep Discord text out of the OCR where
                // possible. The full-width candidate is the fallback for full-screen mode.
                for ((index, crop) in profileCrops.withIndex()) {
                    // The profile card is translucent even when fully open. Try two
                    // segmentation modes so Tesseract can read the name and the
                    // level/tag row whether it sees the card as one block or separate lines.
                    for (pageMode in listOf(
                        TessBaseAPI.PageSegMode.PSM_AUTO,
                        TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK,
                        TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
                    )) {
                        var processed: Bitmap? = null
                        try {
                            processed = prepareOcrBitmap(crop)
                            api.setPageSegMode(pageMode)
                            api.setImage(processed)
                            val text = api.getUTF8Text().orEmpty()
                            Log.d(
                                TAG,
                                "OCR candidate $index mode=$pageMode ${processed.width}x${processed.height}; " +
                                    "recognised ${text.length} characters:\n$text"
                            )

                            if (diagnosticCrop == null || text.length > recognisedForDiagnostic.length) {
                                diagnosticCrop = crop
                                diagnosticOcr?.recycle()
                                diagnosticOcr = processed
                                recognisedForDiagnostic = text
                                processed = null
                            }

                            val match = findProfileDetails(text)
                            if (match != null) {
                                detected = match
                                Log.i(TAG, "Profile detected in scan area $index: ${match.second} / ${match.first}")
                                break
                            }
                        } finally {
                            try {
                                api.clear()
                            } catch (e: Exception) {
                                Log.w(TAG, "Could not clear Tesseract candidate $index", e)
                            }
                            if (processed != null && !processed.isRecycled) processed.recycle()
                        }
                    }
                    if (detected != null) break
                }

                if (detected != null) {
                    recordCandidate(detected.first, detected.second)
                } else {
                    // A brief OCR miss can happen because the card is translucent,
                    // another avatar overlaps it, or an animation is playing. Do not
                    // throw away a nearly-complete confirmation count on one bad frame.
                    val now = SystemClock.elapsedRealtime()
                    if (candidateTag != null && now - lastCandidateSeenAt > 3500L) {
                        Log.d(TAG, "Clearing stale candidate after OCR timeout: $candidateTag")
                        candidateTag = null
                        candidateName = null
                        candidateCount = 0
                    }
                    reportOcrNoMatch(recognisedForDiagnostic)
                    if (diagnosticCrop != null && diagnosticOcr != null) {
                        saveOcrDiagnosticImages(diagnosticCrop!!, diagnosticOcr)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Offline text recognition failed", e)
                sendStatus("Offline text recognition failed: ${e.message ?: "unknown error"}")
            } finally {
                if (diagnosticOcr != null && !diagnosticOcr!!.isRecycled) diagnosticOcr!!.recycle()
                profileCrops.forEach { if (!it.isRecycled) it.recycle() }
                processingImage.set(false)
            }
        }
    }

    @Synchronized
    private fun recordCandidate(tag: String, playerName: String?) {
        lastCandidateSeenAt = SystemClock.elapsedRealtime()
        if (candidateTag == tag) {
            candidateCount++
            if (!playerName.isNullOrBlank()) candidateName = playerName
        } else {
            // A different tag means a different player card has been opened.
            // Start its own confirmation count immediately.
            candidateTag = tag
            candidateName = playerName
            candidateCount = 1
        }

        Log.d(TAG, "Candidate $tag seen $candidateCount time(s)")
        if (candidateCount < 3) {
            sendStatus("Possible player tag: $tag (${candidateCount}/3 confirmations). Keep the profile open.")
        }
        if (candidateCount >= 3 && tag != lastReportedTag) {
            val displayName = candidateName?.takeIf { it.isNotBlank() }
            if (displayName == null) {
                // The tag can become readable before the name on a translucent
                // or fading card. Do not mark it as reported until both are read.
                // Subsequent frames will retry while this same card remains open.
                sendStatus("Tag $tag is readable, but the player name is not clear yet. Keep the profile open.")
                return
            }

            lastReportedTag = tag
            Log.i(TAG, "Stable player profile detected: $displayName / $tag")
            sendStatus("Player profile detected: $displayName ($tag)\\nChecking The Outcasts masterlist...")
            submitTagToApi(tag, displayName)
        }
    }

    private fun saveOcrDiagnosticImages(cropBitmap: Bitmap, ocrBitmap: Bitmap?) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDiagnosticImagesAt < 8000L) return
        lastDiagnosticImagesAt = now

        fun saveToPictures(bitmap: Bitmap, fileName: String): String {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/OutcastsScannerDiagnostics"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }

                val uri = contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    values
                ) ?: throw IllegalStateException("Could not create diagnostic image in Pictures.")

                try {
                    contentResolver.openOutputStream(uri)?.use { output ->
                        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                            throw IllegalStateException("Could not encode $fileName.")
                        }
                    } ?: throw IllegalStateException("Could not open output for $fileName.")

                    val completed = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    contentResolver.update(uri, completed, null, null)
                    return uri.toString()
                } catch (e: Exception) {
                    contentResolver.delete(uri, null, null)
                    throw e
                }
            } else {
                val pictures = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES
                )
                val directory = File(pictures, "OutcastsScannerDiagnostics")
                if (!directory.exists() && !directory.mkdirs()) {
                    throw IllegalStateException("Could not create ${directory.absolutePath}")
                }
                val file = File(directory, fileName)
                FileOutputStream(file).use { output ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                        throw IllegalStateException("Could not encode $fileName.")
                    }
                }
                return file.absolutePath
            }
        }

        try {
            val cropLocation = saveToPictures(cropBitmap, "last_profile_crop.png")
            var processedLocation = "not available"
            if (ocrBitmap != null && !ocrBitmap.isRecycled) {
                processedLocation = saveToPictures(
                    ocrBitmap,
                    "last_tesseract_input.png"
                )
            }

            Log.i(
                TAG,
                "OCR diagnostic images saved to Pictures/OutcastsScannerDiagnostics. " +
                    "Crop=$cropLocation; Tesseract input=$processedLocation"
            )
            sendStatus(
                "OCR diagnostic images saved in Pictures/OutcastsScannerDiagnostics. " +
                    "Open Gallery or My Files > Pictures > OutcastsScannerDiagnostics, " +
                    "then upload last_profile_crop.png and last_tesseract_input.png here."
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not save OCR diagnostic images to Pictures", e)
            sendStatus(
                "Could not save OCR diagnostic images: ${e.message ?: "unknown error"}"
            )
        }
    }

    private fun reportOcrNoMatch(recognisedText: String) {
        // Avoid flooding the UI: report OCR diagnostics at most once every 3 seconds.
        val now = SystemClock.elapsedRealtime()
        if (now - lastOcrDiagnosticAt < 3000L) return
        lastOcrDiagnosticAt = now

        if (recognisedText.isBlank()) {
            sendStatus(
                "Screen frames are arriving, but OCR cannot read text yet. " +
                    "Keep a player profile open and check the selected OCR language."
            )
        } else {
            // Show a short sample of the actual OCR result in the app so we can
            // diagnose what Tesseract is reading without needing Logcat.
            val preview = recognisedText
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(350)

            val diagnostic = if (preview.isBlank()) {
                "No readable text was returned by OCR."
            } else {
                "OCR text: $preview"
            }

            sendStatus(
                "Profile name, level and 4–6 character tag are being scanned, but the pair was not clear. " +
                    "Keep the player profile open.\n$diagnostic"
            )
        }
    }

    private fun submitTagToApi(tag: String, playerName: String?) {
        synchronized(submittedTags) {
            if (!submittedTags.add(tag)) return
        }

        val apiKey = getSharedPreferences(
            "outcasts_scanner_settings",
            Context.MODE_PRIVATE
        ).getString("live_scanner_api_key", "").orEmpty()

        if (apiKey.isBlank()) {
            synchronized(submittedTags) { submittedTags.remove(tag) }
            sendStatus("Tag $tag detected, but the Railway API key is missing. Save it in the app.")
            return
        }

        networkExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(API_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 12000
                    readTimeout = 12000
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $apiKey")
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                }

                val body = JSONObject()
                    .put("tag", tag)
                    .put("playerName", playerName ?: "")
                    .put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}".take(60))
                    .toString()

                connection.outputStream.use { output ->
                    output.write(body.toByteArray(Charsets.UTF_8))
                }

                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val responseText = stream?.bufferedReader()?.use { it.readText() }.orEmpty()

                if (code !in 200..299) {
                    Log.e(TAG, "Live scan API returned HTTP $code: $responseText")
                    synchronized(submittedTags) { submittedTags.remove(tag) }
                    sendStatus("Tag $tag detected, but Railway returned HTTP $code: $responseText")
                    return@execute
                }

                val response = JSONObject(responseText)
                val status = response.optString("status", "UNKNOWN")
                val discordSent = response.optBoolean("discordAlertSent", false)

                if (status == "SCAMMER_MATCH") {
                    showScammerNotification(tag, playerName)
                    val suffix = if (discordSent) "Discord alert sent." else "Phone alert shown; Discord alert may not have sent."
                    sendStatus("🚨 SCAMMER MATCH: $tag\n$suffix Verify the visible tag before taking action.")
                } else {
                    val discordMessage = if (discordSent) {
                        "Discord notification sent."
                    } else {
                        "Railway check completed, but Discord did not confirm a notification."
                    }
                    sendStatus("Player: ${playerName ?: "Name not detected"}\\nTag $tag checked: $status. $discordMessage")
                }
                Log.i(TAG, "API result for $tag: $status; discordAlertSent=$discordSent")
            } catch (e: Exception) {
                synchronized(submittedTags) { submittedTags.remove(tag) }
                Log.e(TAG, "Could not contact live scan API for $tag", e)
                sendStatus("Tag $tag detected, but the Railway check failed: ${e.message ?: "network error"}")
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun showScammerNotification(tag: String, playerName: String?) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("🚨 SCAMMER TAG MATCH")
            .setContentText("${playerName ?: "Player name unknown"} — $tag matches the masterlist.")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "Player: ${playerName ?: "Name not detected"}\\nTag: $tag exactly matches The Outcasts scammer masterlist. Verify the visible tag before taking any moderation action."
                )
            )
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setAutoCancel(true)
            .build()

        try {
            manager.notify(ALERT_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.e(TAG, "Notification permission is not available", e)
        }
    }

    private fun prepareTesseract(language: String) {
        val root = File(filesDir, "tesseract")
        val tessdata = File(root, "tessdata")
        if (!tessdata.exists() && !tessdata.mkdirs()) {
            throw IllegalStateException("Could not create the OCR data directory.")
        }

        // Copy packaged models once. Tesseract loads only the selected model below.
        copyAssetFolder("tessdata", tessdata)

        val modelRelativePath = "$language.traineddata"
        val modelFile = File(tessdata, modelRelativePath)
        if (!modelFile.isFile || modelFile.length() == 0L) {
            throw IllegalStateException(
                "Missing OCR model: assets/tessdata/$modelRelativePath. " +
                    "Add the selected .traineddata file to the app assets."
            )
        }

        val api = TessBaseAPI()
        val initialized = try {
            api.init(root.absolutePath, language)
        } catch (e: Exception) {
            api.recycle()
            throw IllegalStateException("Could not initialise the $language OCR model: ${e.message}", e)
        }

        if (!initialized) {
            api.recycle()
            throw IllegalStateException(
                "Tesseract could not load '$language'. Check that its traineddata file is valid."
            )
        }

        api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK)
        tessBaseAPI = api
        sendStatus("OCR ready: $language. Only this language model is loaded.")
    }

    private fun copyAssetFolder(assetPath: String, destination: File) {
        val entries = assets.list(assetPath) ?: emptyArray()
        for (entry in entries) {
            val childAssetPath = "$assetPath/$entry"
            val childDestination = File(destination, entry)
            val children = assets.list(childAssetPath)
            if (!children.isNullOrEmpty()) {
                if (!childDestination.exists()) childDestination.mkdirs()
                copyAssetFolder(childAssetPath, childDestination)
            } else {
                if (!childDestination.exists() || childDestination.length() == 0L) {
                    assets.open(childAssetPath).use { input ->
                        childDestination.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        }
    }

    /**
     * Build overlapping scan areas for full-screen and split-screen layouts.
     * Full width is checked first; then both halves are checked independently,
     * so the game can be on either side of Discord.
     */
    private fun createProfileCandidates(source: Bitmap): List<Bitmap> {
        if (source.width < 4 || source.height < 4) {
            if (!source.isRecycled) source.recycle()
            return emptyList()
        }

        val sourceWidth = source.width
        val sourceHeight = source.height
        val top = (sourceHeight * 0.04f).toInt().coerceIn(0, sourceHeight - 2)
        val bottom = (sourceHeight * 0.96f).toInt().coerceIn(top + 1, sourceHeight)
        val verticalHeight = bottom - top

        fun makeCrop(leftFraction: Float, rightFraction: Float): Bitmap? {
            val left = (source.width * leftFraction).toInt().coerceIn(0, source.width - 1)
            val right = (source.width * rightFraction).toInt().coerceIn(left + 1, source.width)
            if (right - left < 4 || verticalHeight < 4) return null
            return Bitmap.createBitmap(source, left, top, right - left, verticalHeight)
        }

        // Detect a mostly black/unused split-screen pane and scan the game pane first.
        fun halfHasContent(left: Float, right: Float): Boolean {
            val xStart = (sourceWidth * left).toInt().coerceIn(0, sourceWidth - 1)
            val xEnd = (sourceWidth * right).toInt().coerceIn(xStart + 1, sourceWidth)
            var total = 0L
            var samples = 0
            for (row in 0 until 8) {
                for (column in 0 until 8) {
                    val x = (xStart + column * (xEnd - xStart - 1) / 7).coerceIn(0, sourceWidth - 1)
                    val y = (row * (sourceHeight - 1) / 7).coerceIn(0, sourceHeight - 1)
                    val pixel = source.getPixel(x, y)
                    val grey = (0.299 * Color.red(pixel) +
                        0.587 * Color.green(pixel) +
                        0.114 * Color.blue(pixel)).toInt()
                    total += grey
                    samples++
                }
            }
            return samples > 0 && total / samples > 18L
        }

        val leftActive = halfHasContent(0.0f, 0.49f)
        val rightActive = halfHasContent(0.51f, 1.0f)
        val candidates = mutableListOf<Bitmap>()

        try {
            when {
                leftActive && !rightActive -> {
                    // Game on the left; companion app or unused pane on the right.
                    makeCrop(0.00f, 0.54f)?.let { candidates.add(it) }
                    makeCrop(0.12f, 0.88f)?.let { candidates.add(it) }
                    makeCrop(0.04f, 0.96f)?.let { candidates.add(it) }
                    makeCrop(0.46f, 1.00f)?.let { candidates.add(it) }
                }
                rightActive && !leftActive -> {
                    // Game on the right, matching the supplied split-screen example.
                    makeCrop(0.46f, 1.00f)?.let { candidates.add(it) }
                    makeCrop(0.12f, 0.88f)?.let { candidates.add(it) }
                    makeCrop(0.04f, 0.96f)?.let { candidates.add(it) }
                    makeCrop(0.00f, 0.54f)?.let { candidates.add(it) }
                }
                else -> {
                    // Full-screen game, or both halves contain visible content.
                    makeCrop(0.12f, 0.88f)?.let { candidates.add(it) }
                    makeCrop(0.00f, 0.54f)?.let { candidates.add(it) }
                    makeCrop(0.46f, 1.00f)?.let { candidates.add(it) }
                    makeCrop(0.04f, 0.96f)?.let { candidates.add(it) }
                }
            }
        } finally {
            if (!source.isRecycled) source.recycle()
        }

        Log.i(
            TAG,
            "Created ${candidates.size} OCR candidate crops from full display " +
                "(${sourceWidth}x${sourceHeight}); leftActive=$leftActive; rightActive=$rightActive; " +
                "vertical range=$top..$bottom"
        )
        return candidates
    }

    /**
     * Enlarges and enhances the small name/tag crop for text recognition.
     * The original cropped bitmap is not modified.
     */
    private fun prepareOcrBitmap(source: Bitmap): Bitmap {
        // Three-times enlargement makes the small outlined profile text
        // large enough for Tesseract to distinguish individual characters.
        val scaledWidth = (source.width * 3).coerceAtLeast(1)
        val scaledHeight = (source.height * 3).coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, scaledWidth, scaledHeight, true)
        val result = scaled.copy(Bitmap.Config.ARGB_8888, true)
        if (scaled !== source && !scaled.isRecycled) scaled.recycle()

        val width = result.width
        val height = result.height
        val pixels = IntArray(width * height)
        result.getPixels(pixels, 0, width, 0, 0, width, height)

        for (i in pixels.indices) {
            val pixel = pixels[i]
            val grey = (
                0.299 * Color.red(pixel) +
                0.587 * Color.green(pixel) +
                0.114 * Color.blue(pixel)
            ).toInt()
            val enhanced = (((grey - 128) * 1.35) + 128).toInt().coerceIn(0, 255)
            pixels[i] = Color.rgb(enhanced, enhanced, enhanced)
        }

        result.setPixels(pixels, 0, width, 0, 0, width, height)
        return result
    }

    private fun findProfileDetails(ocrText: String): Pair<String, String?>? {
        val lines = ocrText.lines()
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { it.isNotBlank() }

        if (lines.isEmpty()) return null

        fun cleanName(raw: String): String? {
            val cleaned = raw
                .replace(Regex("[^\\p{L}\\p{M} '\\-_]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.length !in 2..40) return null
            if (!cleaned.any { it.isLetter() }) return null
            if (LEVEL_PATTERN.containsMatchIn(cleaned)) return null
            if (cleaned.equals("friends list is full", true)) return null
            if (cleaned.equals("gift a party", true)) return null
            if (cleaned.equals("report", true)) return null
            return cleaned
        }

        fun nameBefore(levelLineIndex: Int): String? {
            for (distance in 1..3) {
                val candidateIndex = levelLineIndex - distance
                if (candidateIndex !in lines.indices) continue
                val candidate = cleanName(lines[candidateIndex]) ?: continue
                return candidate
            }
            return null
        }

        fun validTag(raw: String): String? {
            val normalized = raw.lowercase(Locale.ROOT)
            if (normalized.length !in 4..6) return null
            // A tag must contain at least one letter; this rejects level numbers
            // and random numeric fragments from the game background.
            if (normalized.none { it.isLetter() }) return null
            return normalized
        }

        for (index in lines.indices) {
            val line = lines[index]

            // Expected row: "Lvl 3125 1cbmi0". The player name may be on the
            // previous OCR line OR at the start of this same OCR line.
            val combined = LEVEL_AND_TAG_PATTERN.find(line)
            if (combined != null) {
                val tag = validTag(combined.groupValues[1]) ?: continue
                val nameOnSameLine = cleanName(line.substring(0, combined.range.first))
                val name = nameOnSameLine ?: nameBefore(index) ?: continue
                Log.i(TAG, "Profile name/tag accepted: name=$name; tag=$tag")
                return tag to name
            }

            // Some OCR layouts put the level and tag on separate lines.
            if (LEVEL_PATTERN.containsMatchIn(line)) {
                val nameOnSameLine = cleanName(line.substringBefore(LEVEL_PATTERN.find(line)!!.value))
                val name = nameOnSameLine ?: nameBefore(index)

                if (index + 1 < lines.size) {
                    val nextLine = lines[index + 1]
                    val match = TAG_PATTERN.matchEntire(nextLine)
                    if (match != null) {
                        val tag = validTag(match.groupValues[1])
                        if (tag != null && name != null) {
                            Log.i(TAG, "Split profile name/tag accepted: name=$name; tag=$tag")
                            return tag to name
                        }
                    }
                }
            }
        }

        Log.d(
            TAG,
            "No complete profile name/level/tag sequence. OCR lines: " +
                lines.take(10).joinToString(" | ")
        )
        return null
    }

    /**
     * Samples a small grid across the bitmap to detect blank/black capture frames.
     * Returns average greyscale brightness and brightness range.
     */
    private fun sampleBitmapPixels(bitmap: Bitmap): Pair<Int, Int> {
        val sampleCount = 12
        var total = 0L
        var minimum = 255
        var maximum = 0
        for (row in 0 until sampleCount) {
            for (column in 0 until sampleCount) {
                val x = (column * (bitmap.width - 1) / (sampleCount - 1)).coerceIn(0, bitmap.width - 1)
                val y = (row * (bitmap.height - 1) / (sampleCount - 1)).coerceIn(0, bitmap.height - 1)
                val pixel = bitmap.getPixel(x, y)
                val grey = (
                    0.299 * Color.red(pixel) +
                    0.587 * Color.green(pixel) +
                    0.114 * Color.blue(pixel)
                ).toInt().coerceIn(0, 255)
                total += grey
                minimum = minOf(minimum, grey)
                maximum = maxOf(maximum, grey)
            }
        }
        val average = (total / (sampleCount * sampleCount)).toInt()
        return average to (maximum - minimum)
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes.firstOrNull()
            ?: throw IllegalStateException("Screen image contained no pixel plane.")
        val buffer: ByteBuffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        if (pixelStride <= 0 || rowStride <= 0 || width <= 0 || height <= 0) {
            throw IllegalStateException("Invalid image buffer dimensions.")
        }

        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + (rowPadding / pixelStride)
        val padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)
        val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
        padded.recycle()
        return cropped
    }

    private fun sendStatus(message: String) {
        // Keep the latest status even while MainActivity is stopped behind the game.
        // The activity can restore this message when the user returns to the scanner.
        getSharedPreferences("outcasts_scanner_settings", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_LAST_STATUS, message)
            .apply()

        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_STATUS, message)
        )

        // Also expose the current state in the ongoing notification while the game
        // is full-screen. Keep the title and notification ID stable.
        try {
            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("The Outcasts Live Scanner")
                .setContentText(message.replace(Regex("\\s+"), " ").take(180))
                .setStyle(NotificationCompat.BigTextStyle().bigText(message.take(1000)))
                .setSmallIcon(android.R.drawable.ic_menu_search)
                .setOngoing(true)
                .build()
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Could not update scanner status notification", e)
        }
    }

    private fun stopScanner(message: String) {
        if (stopping) return
        stopping = true
        sendStatus(message)

        imageReader?.setOnImageAvailableListener(null, null)
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null

        val projection = mediaProjection
        mediaProjection = null
        if (projection != null) {
            try {
                projection.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Error while stopping MediaProjection", e)
            }
        }

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        processingImage.set(false)
        try {
            tessBaseAPI?.recycle()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing Tesseract during stop", e)
        }
        tessBaseAPI = null
        firstFrameReported = false
        candidateTag = null
        candidateName = null
        candidateCount = 0
        lastCandidateSeenAt = 0L
        lastReportedTag = null
        lastOcrDiagnosticAt = 0L
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        imageReader?.setOnImageAvailableListener(null, null)
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null

        val projection = mediaProjection
        mediaProjection = null
        try {
            projection?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Error while destroying MediaProjection", e)
        }

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        try {
            tessBaseAPI?.recycle()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing Tesseract", e)
        }
        tessBaseAPI = null
        ocrExecutor.shutdown()
        networkExecutor.shutdown()
        super.onDestroy()
    }
}
