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
import android.graphics.Rect
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.Environment
import android.provider.MediaStore
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.Locale
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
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
        private const val TAG = "OutcastsScanner"
        private const val API_URL =
            "https://outcast-welcomer-development.up.railway.app/api/live-scan"
        private val NON_PLAYER_TAG_WORDS = setOf(
            "report", "friend", "friends", "gift", "party", "full",
            "close", "level", "unknown", "add", "list", "scan"
        )
        private const val DEFAULT_OCR_LANGUAGE = "eng"
        private val SUPPORTED_OCR_LANGUAGES = setOf("eng", "rus", "ara")
        private const val PARTY_TARGET = 23
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private val processingImage = AtomicBoolean(false)
    private val pendingFrameLock = Any()
    private val pendingFrames = ArrayDeque<Bitmap>()
    private val maxQueuedFrames = 8

    @Volatile private var firstFrameReported = false
    @Volatile private var stopping = false
    private var tessBaseAPI: TessBaseAPI? = null
    private val ocrExecutor = Executors.newSingleThreadExecutor()
    private val cardCaptureExecutor = Executors.newSingleThreadExecutor()
    private val networkExecutor = Executors.newSingleThreadExecutor()

    @Volatile private var lastReportedTag: String? = null
    @Volatile private var lastOcrDiagnosticAt = 0L

    private var candidateTag: String? = null
    private var candidateName: String? = null
    private var candidateCount = 0
    private var lastCandidateSeenAt = 0L
    private val submittedTags = mutableSetOf<String>()

    // Capture one image when a purple player-profile panel appears.
    // Character movement and background animation do not trigger new captures.
    private val visualLock = Any()
    private var profileCardCandidateSince = 0L
    private var profileCardCandidateFrames = 0
    private var profileCardCapturedForCurrentOpen = false
    @Volatile private var cardsCapturedCount = 0
    @Volatile private var tagsCheckedCount = 0
    private val requiredStableCardFrames = 3
    private val requiredStableCardMs = 280L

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
                    lastReportedTag = null
                    lastOcrDiagnosticAt = 0L
                    submittedTags.clear()
                    cardsCapturedCount = 0
                    tagsCheckedCount = 0
                    synchronized(visualLock) {
                        profileCardCandidateSince = 0L
                        profileCardCandidateFrames = 0
                        profileCardCapturedForCurrentOpen = false
                    }
                    synchronized(pendingFrameLock) {
                        while (pendingFrames.isNotEmpty()) {
                            val old = pendingFrames.removeFirst()
                            if (!old.isRecycled) old.recycle()
                        }
                    }

                    startAsForegroundService()
                    val requestedLanguage = intent.getStringExtra(EXTRA_OCR_LANGUAGE)
                        ?.takeIf { it in SUPPORTED_OCR_LANGUAGES }
                        ?: DEFAULT_OCR_LANGUAGE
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
        sendProgressStatus("Screen capture is active. Waiting for the first frame...")
    }

    private fun processLatestImage(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            Log.e(TAG, "Could not acquire screen image", e)
            null
        } ?: return

        val fullScreenBitmap = try {
            imageToBitmap(image)
        } catch (e: Exception) {
            Log.e(TAG, "Could not convert screen image", e)
            null
        } finally {
            image.close()
        }

        if (fullScreenBitmap == null) {
            sendProgressStatus("A screen frame arrived, but it could not be converted.")
            return
        }

        // Detect and save the player card against the FULL screen. The OCR crop
        // remains unchanged below so the already-working tag recognition is preserved.
        queueVisualCardCaptureIfNew(fullScreenBitmap)

        val bitmap = try {
            cropGamePane(fullScreenBitmap)
        } catch (e: Exception) {
            Log.e(TAG, "Could not crop screen image for OCR", e)
            if (!fullScreenBitmap.isRecycled) fullScreenBitmap.recycle()
            null
        }

        if (bitmap == null) {
            sendProgressStatus("A screen frame arrived, but it could not be cropped.")
            return
        }

        if (!firstFrameReported) {
            firstFrameReported = true
            val sample = sampleBitmapPixels(bitmap)
            Log.i(
                TAG,
                "First OCR-area frame=${bitmap.width}x${bitmap.height}; " +
                    "brightness=${sample.first}; variation=${sample.second}"
            )
            sendProgressStatus(
                "Screen capture is active (${bitmap.width}x${bitmap.height}). " +
                    "Waiting for a player card..."
            )
        }

        synchronized(pendingFrameLock) {
            while (pendingFrames.size >= maxQueuedFrames) {
                val oldest = pendingFrames.removeFirst()
                if (!oldest.isRecycled) oldest.recycle()
            }
            pendingFrames.addLast(bitmap)
        }
        startPendingFrameWorker()
    }

    private fun startPendingFrameWorker() {
        if (!processingImage.compareAndSet(false, true)) return
        try {
            ocrExecutor.execute {
                try {
                    while (!stopping) {
                        val nextFrame = synchronized(pendingFrameLock) {
                            if (pendingFrames.isEmpty()) null else pendingFrames.removeFirst()
                        } ?: break
                        processOcrFrame(nextFrame)
                    }
                } finally {
                    processingImage.set(false)
                    val hasPendingFrame = synchronized(pendingFrameLock) {
                        pendingFrames.isNotEmpty()
                    }
                    if (hasPendingFrame && !stopping) startPendingFrameWorker()
                }
            }
        } catch (e: Exception) {
            processingImage.set(false)
            Log.e(TAG, "Could not queue OCR worker", e)
            synchronized(pendingFrameLock) {
                while (pendingFrames.isNotEmpty()) {
                    val queued = pendingFrames.removeFirst()
                    if (!queued.isRecycled) queued.recycle()
                }
            }
        }
    }

    private fun processOcrFrame(bitmap: Bitmap) {
        var ocrBitmap: Bitmap? = null
        try {
            val sample = sampleBitmapPixels(bitmap)
            if (sample.first < 3 || sample.second < 3) {
                Log.d(
                    TAG,
                    "Skipping near-black/blank frame: brightness=${sample.first}, variation=${sample.second}"
                )
                return
            }

            val api = tessBaseAPI ?: throw IllegalStateException("Tesseract is not initialised.")
            ocrBitmap = prepareOcrBitmap(bitmap)
            api.setImage(ocrBitmap)
            val recognisedText = api.getUTF8Text().orEmpty()
            Log.d(
                TAG,
                "OCR frame ${ocrBitmap.width}x${ocrBitmap.height}; " +
                    "recognised ${recognisedText.length} characters:\n$recognisedText"
            )

            val detected = findProfileDetails(recognisedText)
            if (detected != null) {
                val playerName = detected.second
                    ?: findPlayerNameInFocusedStrip(bitmap, api)
                recordCandidate(detected.first, playerName)
            } else {
                reportOcrNoMatch(recognisedText)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Offline text recognition failed", e)
            sendProgressStatus("Offline text recognition failed: ${e.message ?: "unknown error"}")
        } finally {
            try {
                tessBaseAPI?.clear()
            } catch (e: Exception) {
                Log.w(TAG, "Could not clear the previous OCR frame", e)
            }
            if (ocrBitmap != null && !ocrBitmap.isRecycled && ocrBitmap !== bitmap) {
                ocrBitmap.recycle()
            }
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    // Locate the large purple profile panel on the FULL screen. This avoids
    // missing cards because the OCR crop is narrower/shorter than the popup.
    private fun findFullyOpenPurpleProfileBounds(bitmap: Bitmap): Rect? {
        if (bitmap.width < 100 || bitmap.height < 100) return null

        val columns = 80
        val rows = 80
        val roiLeft = (bitmap.width * 0.08f).toInt()
        val roiRight = (bitmap.width * 0.92f).toInt()
        val roiTop = (bitmap.height * 0.08f).toInt()
        val roiBottom = (bitmap.height * 0.96f).toInt()

        var minColumn = columns
        var maxColumn = -1
        var minRow = rows
        var maxRow = -1
        var purpleCount = 0

        for (row in 0 until rows) {
            val y = (roiTop + (row + 0.5f) * (roiBottom - roiTop) / rows)
                .toInt().coerceIn(0, bitmap.height - 1)
            for (column in 0 until columns) {
                val x = (roiLeft + (column + 0.5f) * (roiRight - roiLeft) / columns)
                    .toInt().coerceIn(0, bitmap.width - 1)
                val pixel = bitmap.getPixel(x, y)
                val red = Color.red(pixel)
                val green = Color.green(pixel)
                val blue = Color.blue(pixel)

                // Purple card fill; the stronger saturation threshold rejects
                // most of the pale translucent fade animation.
                val purple = red >= 75 && blue >= 115 &&
                    red > green * 1.20 && blue > green * 1.28 &&
                    blue >= red * 0.90 && (blue - green) >= 35

                if (purple) {
                    purpleCount++
                    minColumn = minOf(minColumn, column)
                    maxColumn = maxOf(maxColumn, column)
                    minRow = minOf(minRow, row)
                    maxRow = maxOf(maxRow, row)
                }
            }
        }

        if (maxColumn < minColumn || maxRow < minRow) return null

        val boxWidth = maxColumn - minColumn + 1
        val boxHeight = maxRow - minRow + 1
        val boxArea = boxWidth * boxHeight
        val density = purpleCount.toFloat() / boxArea.coerceAtLeast(1)

        val widthRatio = boxWidth.toFloat() / columns
        val heightRatio = boxHeight.toFloat() / rows

        Log.d(
            TAG,
            "Full-screen card bounds: purple=$purpleCount, density=$density, " +
                "widthRatio=$widthRatio, heightRatio=$heightRatio"
        )

        // The reference card is a large central rectangle, not a small HUD icon.
        if (purpleCount < 260 || density < 0.24f ||
            widthRatio < 0.30f || heightRatio < 0.20f
        ) {
            return null
        }

        val cellWidth = (roiRight - roiLeft).toFloat() / columns
        val cellHeight = (roiBottom - roiTop).toFloat() / rows
        val left = (roiLeft + minColumn * cellWidth).toInt()
        val top = (roiTop + minRow * cellHeight).toInt()
        val right = (roiLeft + (maxColumn + 1) * cellWidth).toInt()
        val bottom = (roiTop + (maxRow + 1) * cellHeight).toInt()

        // Include a small margin around the purple panel.
        val marginX = (right - left) * 0.035f
        val marginY = (bottom - top) * 0.035f
        return Rect(
            (left - marginX).toInt().coerceAtLeast(0),
            (top - marginY).toInt().coerceAtLeast(0),
            (right + marginX).toInt().coerceAtMost(bitmap.width),
            (bottom + marginY).toInt().coerceAtMost(bitmap.height)
        )
    }

    private fun queueVisualCardCaptureIfNew(bitmap: Bitmap) {
        val cardBounds = try {
            findFullyOpenPurpleProfileBounds(bitmap)
        } catch (e: Exception) {
            Log.w(TAG, "Could not inspect full screen for a player profile card", e)
            null
        }

        val now = SystemClock.elapsedRealtime()
        val shouldSave = synchronized(visualLock) {
            if (cardBounds == null) {
                profileCardCandidateSince = 0L
                profileCardCandidateFrames = 0
                profileCardCapturedForCurrentOpen = false
                false
            } else if (profileCardCapturedForCurrentOpen) {
                false
            } else {
                if (profileCardCandidateFrames == 0) {
                    profileCardCandidateSince = now
                }
                profileCardCandidateFrames++

                val stableLongEnough = now - profileCardCandidateSince >= requiredStableCardMs
                val enoughFrames = profileCardCandidateFrames >= requiredStableCardFrames
                if (stableLongEnough && enoughFrames) {
                    profileCardCapturedForCurrentOpen = true
                    true
                } else {
                    false
                }
            }
        }

        if (!shouldSave || cardBounds == null) return

        val copy = try {
            Bitmap.createBitmap(
                bitmap,
                cardBounds.left,
                cardBounds.top,
                cardBounds.width().coerceAtLeast(1),
                cardBounds.height().coerceAtLeast(1)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not crop fully-open player card for saving", e)
            synchronized(visualLock) {
                profileCardCapturedForCurrentOpen = false
            }
            return
        }

        try {
            cardCaptureExecutor.execute {
                try {
                    val saved = saveCaptureToGallery(copy, "player_card")
                    if (saved) {
                        cardsCapturedCount++
                        sendProgressStatus(
                            "Player cards captured: $cardsCapturedCount / $PARTY_TARGET. " +
                                "Tags checked: $tagsCheckedCount / $PARTY_TARGET."
                        )
                        Log.i(TAG, "Fully-open player card saved. Total=$cardsCapturedCount")
                    } else {
                        synchronized(visualLock) {
                            profileCardCapturedForCurrentOpen = false
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Background player-card save failed", e)
                    synchronized(visualLock) {
                        profileCardCapturedForCurrentOpen = false
                    }
                } finally {
                    if (!copy.isRecycled) copy.recycle()
                }
            }
        } catch (e: RejectedExecutionException) {
            if (!copy.isRecycled) copy.recycle()
            synchronized(visualLock) {
                profileCardCapturedForCurrentOpen = false
            }
            Log.w(TAG, "Card capture executor is no longer accepting work", e)
        }
    }

    @Synchronized
    private fun recordCandidate(tag: String, playerName: String?) {
        val now = SystemClock.elapsedRealtime()
        val isNewCandidate = candidateTag != tag || now - lastCandidateSeenAt > 5000L

        if (isNewCandidate) {
            candidateTag = tag
            candidateName = playerName
            candidateCount = 1
        } else {
            candidateCount++
            if (!playerName.isNullOrBlank()) candidateName = playerName
        }

        lastCandidateSeenAt = now
        Log.d(TAG, "Candidate $tag seen $candidateCount time(s)")

        if (candidateCount < 2) {
            sendProgressStatus(
                "Possible player tag: $tag (${candidateCount}/2 confirmations)."
            )
            return
        }

        if (tag != lastReportedTag) {
            lastReportedTag = tag
            Log.i(TAG, "Stable player tag detected: $tag")
            sendProgressStatus(
                "Player tag detected: $tag\nChecking your subscription features..."
            )
            val displayName = candidateName?.takeIf { it.isNotBlank() }
            submitTagToApi(tag, displayName)
        }
    }

    private fun reportOcrNoMatch(recognisedText: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastOcrDiagnosticAt < 3000L) return
        lastOcrDiagnosticAt = now

        if (recognisedText.isBlank()) {
            sendProgressStatus(
                "Screen frames are arriving, but OCR cannot read text yet. " +
                    "Keep a player profile open and check the selected OCR language."
            )
        } else {
            val preview = recognisedText
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(350)
            val diagnostic = if (preview.isBlank()) {
                "No readable text was returned by OCR."
            } else {
                "OCR text: $preview"
            }
            sendProgressStatus(
                "OCR is reading the game, but no clear 4–6 character player tag was found. " +
                    "The level is optional. Keep the player card open.\n$diagnostic"
            )
        }
    }

    private fun submitTagToApi(tag: String, playerName: String?) {
        synchronized(submittedTags) {
            if (!submittedTags.add(tag)) return
        }

        val sessionToken = ScannerSessionStore.getToken(this).orEmpty()
        val deviceId = getSharedPreferences("outcasts_scanner_settings", Context.MODE_PRIVATE)
            .getString("customer_device_id", "").orEmpty()

        if (sessionToken.isBlank() || deviceId.isBlank()) {
            sendProgressStatus(
                "Tag $tag detected, but your customer session is missing. " +
                    "Return to the app and sign in again."
            )
            return
        }

        try {
            networkExecutor.execute {
                var connection: HttpURLConnection? = null
                try {
                    connection = (URL(API_URL).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 12000
                        readTimeout = 12000
                        doOutput = true
                        setRequestProperty("Authorization", "Bearer $sessionToken")
                        setRequestProperty("x-device-id", deviceId)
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
                    val stream = if (code in 200..299) {
                        connection.inputStream
                    } else {
                        connection.errorStream
                    }
                    val responseText = stream?.bufferedReader()?.use { it.readText() }.orEmpty()

                    if (code !in 200..299) {
                        Log.e(TAG, "Live scan API returned HTTP $code: $responseText")
                        sendProgressStatus(when (code) {
                            401 -> "Your customer session expired or this device is not registered. Sign in again."
                            403 -> "Scanner access is locked. An active Basic or Premium subscription is required."
                            503 -> "The Premium masterlist service is temporarily unavailable. Please try again shortly."
                            else -> "Tag $tag detected, but the scanner service returned HTTP $code. Please try again later."
                        })
                        return@execute
                    }

                    val response = JSONObject(responseText)
                    val status = response.optString("status", "UNKNOWN")
                    val shouldAlert = response.optBoolean("alert", false)
                    val discordSent = response.optBoolean("discordAlertSent", false)
                    val masterlistChecked = response.optBoolean("masterlistChecked", false)
                    val plan = response.optString("plan", "basic").uppercase()

                    tagsCheckedCount++
                    sendProgressStatus(
                        "Player cards captured: $cardsCapturedCount / $PARTY_TARGET. " +
                            "Tags checked: $tagsCheckedCount / $PARTY_TARGET."
                    )

                    if (status.equals("POSITIVE", ignoreCase = true) && shouldAlert) {
                        showScammerNotification(tag, playerName)
                        val suffix = if (discordSent) {
                            "Discord alert sent."
                        } else {
                            "Phone alert shown; Discord alert may not have sent."
                        }
                        sendProgressStatus(
                            "🚨 SCAMMER MATCH: $tag\n$suffix Verify the visible tag before taking action."
                        )
                    } else if (status.equals("POSITIVE", ignoreCase = true)) {
                        sendProgressStatus(
                            "Player: ${playerName ?: "Name not detected"}\n" +
                                "Tag $tag returned POSITIVE, but the API did not request an alert. " +
                                "Please verify the backend response."
                        )
                    } else {
                        val detail = if (masterlistChecked) {
                            "No scammer-masterlist match."
                        } else {
                            "Masterlist search is a Premium feature."
                        }
                        sendProgressStatus(
                            "Player: ${playerName ?: "Name not detected"}\n" +
                                "Tag $tag checked: $status ($plan). $detail"
                        )
                    }
                    Log.i(
                        TAG,
                        "API result for $tag: $status; alert=$shouldAlert; discordAlertSent=$discordSent"
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Could not contact live scan API for $tag", e)
                    sendProgressStatus(
                        "Tag $tag detected, but the Railway check failed: ${e.message ?: "network error"}"
                    )
                } finally {
                    connection?.disconnect()
                }
            }
        } catch (e: RejectedExecutionException) {
            Log.e(TAG, "Network executor is no longer accepting work", e)
            sendProgressStatus("Tag $tag detected, but the network worker is unavailable.")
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
                    "Player: ${playerName ?: "Name not detected"}\n" +
                        "Tag: $tag exactly matches The Outcasts scammer masterlist. " +
                        "Verify the visible tag before taking any moderation action."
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
            throw IllegalStateException(
                "Could not initialise the $language OCR model: ${e.message}", e
            )
        }

        if (!initialized) {
            api.recycle()
            throw IllegalStateException(
                "Tesseract could not load '$language'. Check that its traineddata file is valid."
            )
        }

        api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
        tessBaseAPI = api
        sendProgressStatus("OCR ready: $language. Only this language model is loaded.")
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
            } else if (!childDestination.exists() || childDestination.length() == 0L) {
                assets.open(childAssetPath).use { input ->
                    childDestination.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
    }

    private fun cropGamePane(source: Bitmap): Bitmap {
        val left = (source.width * 0.22f).toInt().coerceIn(0, source.width - 1)
        val top = (source.height * 0.27f).toInt().coerceIn(0, source.height - 1)
        val right = (source.width * 0.78f).toInt().coerceIn(left + 1, source.width)
        val bottom = (source.height * 0.69f).toInt().coerceIn(top + 1, source.height)
        return Bitmap.createBitmap(source, left, top, right - left, bottom - top).also {
            if (it !== source && !source.isRecycled) source.recycle()
        }
    }

    private fun prepareOcrBitmap(source: Bitmap): Bitmap {
        val scaledWidth = (source.width * 2).coerceAtLeast(1)
        val scaledHeight = (source.height * 2).coerceAtLeast(1)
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
            val enhanced = (((grey - 128) * 1.6) + 128).toInt().coerceIn(0, 255)
            pixels[i] = Color.rgb(enhanced, enhanced, enhanced)
        }
        result.setPixels(pixels, 0, width, 0, 0, width, height)
        return result
    }

    private fun findPlayerNameInFocusedStrip(source: Bitmap, api: TessBaseAPI): String? {
        var nameCrop: Bitmap? = null
        var prepared: Bitmap? = null
        try {
            val left = (source.width * 0.25f).toInt().coerceIn(0, source.width - 1)
            val right = (source.width * 0.75f).toInt().coerceIn(left + 1, source.width)
            val top = (source.height * 0.29f).toInt().coerceIn(0, source.height - 1)
            val bottom = (source.height * 0.41f).toInt().coerceIn(top + 1, source.height)
            nameCrop = Bitmap.createBitmap(source, left, top, right - left, bottom - top)
            prepared = prepareOcrBitmap(nameCrop)

            api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SINGLE_LINE)
            api.setImage(prepared)
            val focusedText = api.getUTF8Text().orEmpty()
            Log.d(TAG, "Focused player-name OCR: $focusedText")

            val cleaned = focusedText.lines()
                .map { line ->
                    line.replace(Regex("[^\\p{L} '-]"), " ")
                        .replace(Regex("\\s+"), " ")
                        .trim(' ', '-', '\'')
                }
                .filter { line ->
                    val letters = line.count { it.isLetter() }
                    line.length in 2..20 && letters >= 2 &&
                        line.none { it.isDigit() } &&
                        !line.contains(Regex("(?i)friends|report|gift|party|level|lvl"))
                }

            return cleaned.distinct().singleOrNull()?.take(20)
        } catch (e: Exception) {
            Log.w(TAG, "Focused player-name OCR failed", e)
            return null
        } finally {
            api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
            try { api.clear() } catch (_: Exception) { }
            prepared?.let { if (!it.isRecycled) it.recycle() }
            nameCrop?.let { if (!it.isRecycled && it !== source) it.recycle() }
        }
    }

    private fun findProfileDetails(ocrText: String): Pair<String, String?>? {
        val lines = ocrText.lines().map { it.trim() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return null

        val levelThenTag = Regex(
            "(?i)\\b(?:lvl|level)\\.?\\s*\\d+\\s*[:|,;._-]?\\s*([a-z0-9]{4,6})\\b"
        )

        for (index in lines.indices) {
            val match = levelThenTag.find(lines[index])
            if (match != null) {
                val tag = match.groupValues[1].lowercase(Locale.ROOT)
                if (tag in NON_PLAYER_TAG_WORDS) continue
                val name = findPlayerName(lines, index)
                Log.i(TAG, "Player-card tag found: tag=$tag; name=$name")
                return tag to name
            }
        }

        Log.d(
            TAG,
            "No 4-6 character player tag found. OCR lines: ${lines.take(18).joinToString(" | ")}"
        )
        return null
    }

    private fun findPlayerName(lines: List<String>, levelLineIndex: Int): String? {
        for (index in (levelLineIndex - 1).downTo(maxOf(0, levelLineIndex - 3))) {
            val line = lines[index]
                .replace(Regex("[^\\p{L} ]"), "")
                .trim()
            if (line.length !in 2..12) continue
            if (line.count { it.isLetter() } < 2) continue
            return line
        }
        return null
    }

    private fun sampleBitmapPixels(bitmap: Bitmap): Pair<Int, Int> {
        val sampleCount = 12
        var total = 0L
        var minimum = 255
        var maximum = 0
        for (row in 0 until sampleCount) {
            for (column in 0 until sampleCount) {
                val x = (column * (bitmap.width - 1) / (sampleCount - 1))
                    .coerceIn(0, bitmap.width - 1)
                val y = (row * (bitmap.height - 1) / (sampleCount - 1))
                    .coerceIn(0, bitmap.height - 1)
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

    private fun saveCaptureToGallery(bitmap: Bitmap, label: String): Boolean {
        val safeLabel = label.replace(Regex("[^A-Za-z0-9_-]"), "_").take(40)
        val fileName = "Outcasts_${safeLabel}_${System.currentTimeMillis()}.png"

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/OutcastsScanner"
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }

                val uri = contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    values
                ) ?: throw IllegalStateException("Gallery did not create an image entry.")

                try {
                    contentResolver.openOutputStream(uri)?.use { output ->
                        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                            throw IllegalStateException("Could not encode the captured image.")
                        }
                    } ?: throw IllegalStateException("Could not open the Gallery image.")
                    val completed = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    contentResolver.update(uri, completed, null, null)
                } catch (e: Exception) {
                    contentResolver.delete(uri, null, null)
                    throw e
                }
            } else {
                val directory = getExternalFilesDir(Environment.DIRECTORY_PICTURES)
                    ?: throw IllegalStateException("App Pictures folder is unavailable.")
                if (!directory.exists()) directory.mkdirs()
                File(directory, fileName).outputStream().use { output ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                        throw IllegalStateException("Could not encode the captured image.")
                    }
                }
            }

            Log.i(TAG, "Saved capture image: $fileName")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Could not save capture image to Gallery", e)
            sendProgressStatus(
                "Screen frame received, but saving its image failed: ${e.message ?: "storage error"}"
            )
            false
        }
    }

    private fun sendProgressStatus(message: String) {
        val progress = "Cards captured: $cardsCapturedCount / $PARTY_TARGET | " +
            "Tags checked: $tagsCheckedCount / $PARTY_TARGET"
        sendStatus("$message\n$progress")
    }

    private fun sendStatus(message: String) {
        getSharedPreferences("outcasts_scanner_settings", Context.MODE_PRIVATE)
            .edit()
            .putString("live_scanner_last_status", message)
            .apply()

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ongoing = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("The Outcasts Live Scanner")
            .setContentText(message.replace(Regex("\\s+"), " ").take(120))
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, ongoing)
        } catch (e: SecurityException) {
            Log.w(
                TAG,
                "Notification permission is unavailable; status is still saved in app storage.",
                e
            )
        }

        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_STATUS, message)
        )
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
        synchronized(pendingFrameLock) {
            while (pendingFrames.isNotEmpty()) {
                val queued = pendingFrames.removeFirst()
                if (!queued.isRecycled) queued.recycle()
            }
        }
        try {
            tessBaseAPI?.recycle()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing Tesseract during stop", e)
        }
        tessBaseAPI = null
        firstFrameReported = false
        candidateTag = null
        candidateCount = 0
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
        synchronized(pendingFrameLock) {
            while (pendingFrames.isNotEmpty()) {
                val queued = pendingFrames.removeFirst()
                if (!queued.isRecycled) queued.recycle()
            }
        }
        ocrExecutor.shutdown()
        cardCaptureExecutor.shutdown()
        networkExecutor.shutdown()
        super.onDestroy()
    }
}
