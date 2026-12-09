package com.theoutcasts.livescanner

import android.util.Log
import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    companion object {
        private const val API_BASE_URL = "https://outcast-welcomer-development.up.railway.app"
    }

    private lateinit var statusText: TextView
    private lateinit var emailInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var accountText: TextView
    private lateinit var discordCard: LinearLayout
    private lateinit var discordStatusText: TextView
    private lateinit var notificationMethodSpinner: Spinner
    private lateinit var discordGuildSpinner: Spinner
    private lateinit var discordChannelSpinner: Spinner
    private lateinit var discordInviteButton: Button
    private var discordGuilds: List<DiscordOption> = emptyList()
    private var discordChannels: List<DiscordOption> = emptyList()
    private var selectedDiscordGuildId: String? = null
    private var selectedDiscordChannelId: String? = null
    private var savedDiscordGuildId: String? = null
    private var savedDiscordChannelId: String? = null
    private var discordBotInviteUrl: String? = null
    private var updatingGuildSpinner = false

    private data class DiscordOption(val id: String, val name: String)
    private val networkExecutor = Executors.newSingleThreadExecutor()
    private lateinit var projectionManager: MediaProjectionManager
    private var receiverRegistered = false

    private val preferences by lazy {
        getSharedPreferences("outcasts_scanner_settings", Context.MODE_PRIVATE)
    }

    private val notificationPermissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(
                    this,
                    "Phone scammer alerts may be blocked. Enable notifications in Android settings.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ScreenCaptureService.ACTION_STATUS) {
                val message = intent.getStringExtra(ScreenCaptureService.EXTRA_STATUS)
                if (!message.isNullOrBlank()) {
                    statusText.text = message
                }
            }
        }
    }

    private val screenCaptureRequest =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_START
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
                    putExtra(
                        ScreenCaptureService.EXTRA_OCR_LANGUAGE,
                        "eng"
                    )
                }

                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(serviceIntent)
                    } else {
                        startService(serviceIntent)
                    }
                    statusText.text = "Starting screen capture…"
                } catch (e: Exception) {
                    statusText.text = "Could not start scanner: ${e.message ?: "unknown error"}"
                }
            } else {
                statusText.text = "Screen-capture permission was not granted."
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.rgb(17, 15, 29)
        window.navigationBarColor = Color.rgb(17, 15, 29)
        projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Remove any legacy shared API key previously entered in the old scanner UI.
        preferences.edit().remove("live_scanner_api_key").apply()

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(26), dp(22), dp(28))
            background = solid(Color.rgb(17, 15, 29))
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            background = solid(Color.rgb(17, 15, 29))
            addView(page)
        }

        val brand = TextView(this).apply {
            text = "THE OUTCASTS"
            textSize = 13f
            letterSpacing = 0.24f
            setTextColor(Color.rgb(207, 178, 255))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }

        val heading = TextView(this).apply {
            text = "LIVE TAG SCANNER"
            textSize = 29f
            letterSpacing = 0.02f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, dp(5))
        }

        val subtitle = TextView(this).apply {
            text = "PLAYER CHECK  •  SUBSCRIPTION-BASED ACCESS"
            textSize = 11f
            letterSpacing = 0.12f
            setTextColor(Color.rgb(169, 160, 190))
            gravity = Gravity.CENTER
        }

        val emblem = TextView(this).apply {
            text = "⚔"
            textSize = 34f
            setTextColor(Color.rgb(244, 199, 107))
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
        }

        page.addView(brand, match())
        page.addView(heading, match())
        page.addView(subtitle, match())
        page.addView(emblem, match())

        val accountCard = card()
        accountCard.addView(sectionLabel("CUSTOMER ACCOUNT"))
        accountCard.addView(
            bodyText(
                "Sign in with the email and password you use on The Outcasts customer portal. Your account is limited to its registered device.",
                13f
            )
        )

        emailInput = EditText(this).apply {
            hint = "Email address"
            setHintTextColor(Color.rgb(137, 130, 154))
            setTextColor(Color.WHITE)
            textSize = 15f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = rounded(Color.rgb(35, 31, 51), Color.rgb(91, 76, 125), dp(12).toFloat())
            setText(preferences.getString("customer_email", "") ?: "")
        }
        accountCard.addView(emailInput, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(14) })

        passwordInput = EditText(this).apply {
            hint = "Password"
            setHintTextColor(Color.rgb(137, 130, 154))
            setTextColor(Color.WHITE)
            textSize = 15f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = rounded(Color.rgb(35, 31, 51), Color.rgb(91, 76, 125), dp(12).toFloat())
        }
        accountCard.addView(passwordInput, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(10) })

        accountText = bodyText("Not signed in.", 13f)
        accountCard.addView(accountText)

        val loginButton = actionButton("SIGN IN", Color.rgb(91, 65, 145), Color.WHITE)
        loginButton.setOnClickListener { signInCustomer() }
        accountCard.addView(loginButton, buttonParams())

        val logoutButton = actionButton("SIGN OUT", Color.rgb(48, 43, 62), Color.rgb(235, 225, 245))
        logoutButton.setOnClickListener { signOutCustomer() }
        accountCard.addView(logoutButton, buttonParams())
        page.addView(accountCard, sectionParams())

        // Premium-only Discord scammer alert configuration.
        discordCard = card()
        discordCard.addView(sectionLabel("DISCORD SCAMMER ALERTS"))
        discordCard.addView(bodyText(
            "Choose phone alerts, Discord alerts or both. Basic alerts cover your private list; Premium alerts also cover The Outcasts masterlist. Discord is optional.",
            13f
        ))
        discordStatusText = bodyText("Checking your account…", 13f)
        discordCard.addView(discordStatusText)

        discordCard.addView(sectionLabel("SCAMMER ALERT METHOD"))
        notificationMethodSpinner = Spinner(this)
        val notificationOptions = listOf("Phone only", "Discord only", "Both phone and Discord")
        notificationMethodSpinner.background = rounded(
            Color.rgb(43, 37, 59), Color.rgb(91, 76, 125), dp(12).toFloat()
        )
        notificationMethodSpinner.adapter = themedSpinnerAdapter(notificationOptions)
        discordCard.addView(notificationMethodSpinner, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(8) })
        val saveNotificationButton = actionButton("SAVE ALERT PREFERENCE", Color.rgb(91, 65, 145), Color.WHITE)
        saveNotificationButton.setOnClickListener { saveNotificationSettings() }
        discordCard.addView(saveNotificationButton, buttonParams())

        val connectDiscordButton = actionButton("CONNECT DISCORD", Color.rgb(91, 65, 145), Color.WHITE)
        connectDiscordButton.setOnClickListener { startDiscordConnection() }
        discordCard.addView(connectDiscordButton, buttonParams())

        val loadServersButton = actionButton("I HAVE AUTHORISED — LOAD SERVERS", Color.rgb(48, 43, 62), Color.WHITE)
        loadServersButton.setOnClickListener { loadDiscordGuilds() }
        discordCard.addView(loadServersButton, buttonParams())

        discordGuildSpinner = Spinner(this)
        discordGuildSpinner.background = rounded(
            Color.rgb(43, 37, 59), Color.rgb(91, 76, 125), dp(12).toFloat()
        )
        discordGuildSpinner.adapter = themedSpinnerAdapter(listOf("Authorise Discord and load servers"))
        discordCard.addView(discordGuildSpinner, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(12) })

        discordChannelSpinner = Spinner(this)
        discordChannelSpinner.background = rounded(
            Color.rgb(43, 37, 59), Color.rgb(91, 76, 125), dp(12).toFloat()
        )
        discordChannelSpinner.adapter = themedSpinnerAdapter(listOf("Select a server first"))
        discordCard.addView(discordChannelSpinner, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(8) })

        discordInviteButton = actionButton("ADD SCANNER BOT TO MY SERVER", Color.rgb(48, 43, 62), Color.WHITE)
        discordInviteButton.visibility = android.view.View.GONE
        discordInviteButton.setOnClickListener {
            val invite = discordBotInviteUrl
            if (!invite.isNullOrBlank()) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(invite)))
            }
        }
        discordCard.addView(discordInviteButton, buttonParams())

        val saveDiscordButton = actionButton("SAVE DISCORD ALERT CHANNEL", Color.rgb(126, 86, 196), Color.WHITE)
        saveDiscordButton.setOnClickListener { saveDiscordSettings() }
        discordCard.addView(saveDiscordButton, buttonParams())

        discordCard.visibility = android.view.View.GONE
        page.addView(discordCard, sectionParams())
        refreshSavedAccountStatus()

        discordGuildSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {
                selectedDiscordGuildId = null
            }
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                if (updatingGuildSpinner) return
                val chosen = discordGuilds.getOrNull(position) ?: return
                if (selectedDiscordGuildId != chosen.id) {
                    selectedDiscordGuildId = chosen.id
                    selectedDiscordChannelId = null
                    loadDiscordChannels(chosen.id)
                }
            }
        }
        discordChannelSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {
                selectedDiscordChannelId = null
            }
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                selectedDiscordChannelId = discordChannels.getOrNull(position)?.id
            }
        }

        // This scanner uses English OCR only.
        val languageCard = card()
        languageCard.addView(sectionLabel("SCANNING LANGUAGE"))
        languageCard.addView(
            bodyText(
                "English only. The scanner reads the English player name and tag.",
                13f
            )
        )
        languageCard.addView(
            bodyText(
                "OCR language: English",
                14f
            )
        )
        page.addView(languageCard, sectionParams())

        val statusCard = card()
        statusCard.addView(sectionLabel("SCANNER STATUS"))

        statusText = TextView(this).apply {
            text = preferences.getString(
                "live_scanner_last_status",
                "Scanner is stopped. Sign in with an active customer account to start scanning."
            ) ?: "Scanner is stopped. Sign in with an active customer account to start scanning."
            textSize = 14f
            setTextColor(Color.rgb(232, 226, 245))
            gravity = Gravity.CENTER_VERTICAL
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = rounded(
                Color.rgb(35, 31, 51),
                Color.rgb(69, 61, 91),
                dp(12).toFloat()
            )
        }

        statusCard.addView(
            statusText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
        )
        page.addView(statusCard, sectionParams())

        val startButton = actionButton(
            "▶   START LIVE SCANNER",
            Color.rgb(126, 86, 196),
            Color.WHITE
        )

        startButton.setOnClickListener {
            validateSubscriptionThenStart()
        }

        page.addView(startButton, sectionParams())

        val stopButton = actionButton(
            "■   STOP SCANNER",
            Color.rgb(48, 43, 62),
            Color.rgb(235, 225, 245)
        )

        stopButton.setOnClickListener {
            val stopIntent = Intent(
                this@MainActivity,
                ScreenCaptureService::class.java
            ).apply {
                action = ScreenCaptureService.ACTION_STOP
            }

            startService(stopIntent)
            statusText.text = "Stopping scanner…"
        }

        page.addView(
            stopButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(54)
            ).apply {
                topMargin = dp(10)
            }
        )

        val footer = TextView(this).apply {
            text = "THE OUTCASTS  •  LIVE PLAYER TAG CHECKS"
            textSize = 10f
            letterSpacing = 0.08f
            setTextColor(Color.rgb(119, 111, 137))
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, dp(4))
        }

        page.addView(footer, match())
        setContentView(scroll)
    }

    private fun deviceId(): String {
        val existing = preferences.getString("customer_device_id", "").orEmpty()
        if (existing.matches(Regex("^[A-Za-z0-9_-]{32,80}$"))) return existing
        val created = UUID.randomUUID().toString().replace("-", "")
        preferences.edit().putString("customer_device_id", created).apply()
        return created
    }

    private fun signInCustomer() {
        val email = emailInput.text?.toString()?.trim().orEmpty()
        val password = passwordInput.text?.toString().orEmpty()
        if (email.isBlank() || password.isBlank()) {
            statusText.text = "Enter your customer email address and password."
            return
        }
        accountText.text = "Signing in securely…"
        networkExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL("$API_BASE_URL/api/customer/auth/login").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 15000; readTimeout = 15000; doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                }
                val body = JSONObject()
                    .put("email", email)
                    .put("password", password)
                    .put("deviceId", deviceId())
                    .put("deviceLabel", "${Build.MANUFACTURER} ${Build.MODEL}".take(80))
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val payload = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val result = if (payload.isNotBlank()) JSONObject(payload) else JSONObject()
                if (code !in 200..299) {
                    val error = result.optString("error", "login_failed")
                    runOnUiThread {
                        accountText.text = when (error) {
                            "email_not_verified" -> "Please verify your email address using the link we emailed you."
                            "different_device_registered" -> "This account is already registered to another device. Contact support if you need a device change."
                            "invalid_credentials" -> "Email or password is incorrect."
                            else -> "Sign-in failed: $error"
                        }
                    }
                    return@execute
                }
                val token = result.optString("token", "")
                if (token.isBlank() || !ScannerSessionStore.saveToken(this, token)) {
                    runOnUiThread { accountText.text = "Secure sign-in storage failed. Please try again." }
                    return@execute
                }
                preferences.edit().putString("customer_email", email).apply()
                runOnUiThread {
                    passwordInput.setText("")
                    accountText.text = "Signed in as $email. Checking your subscription…"
                    refreshSavedAccountStatus()
                }
            } catch (e: Exception) {
                runOnUiThread { accountText.text = "Could not sign in: ${e.message ?: "network error"}" }
            } finally { connection?.disconnect() }
        }
    }

    private fun refreshSavedAccountStatus() {
        val token = ScannerSessionStore.getToken(this)
        if (token.isNullOrBlank()) {
            accountText.text = "Not signed in."
            discordCard.visibility = android.view.View.GONE
            return
        }
        networkExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL("$API_BASE_URL/api/customer/me").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 12000; readTimeout = 12000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("x-device-id", deviceId())
                    setRequestProperty("Accept", "application/json")
                }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val payload = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val result = if (payload.isNotBlank()) JSONObject(payload) else JSONObject()
                if (code !in 200..299) {
                    ScannerSessionStore.clearToken(this)
                    runOnUiThread { accountText.text = "Session expired or device not recognised. Please sign in again." }
                    return@execute
                }
                val subscription = result.optJSONObject("subscription") ?: JSONObject()
                val plan = subscription.optString("plan", "").uppercase()
                val status = subscription.optString("status", "").lowercase()
                runOnUiThread {
                    val active = status == "active" && plan in listOf("BASIC", "PREMIUM")
                    accountText.text = if (active)
                        "Signed in • $plan subscription active"
                    else "Signed in • No active scanner package. Choose a plan on the customer portal to unlock scanning."
                    discordCard.visibility = if (active) android.view.View.VISIBLE else android.view.View.GONE
                    if (active) {
                        discordStatusText.text = "$plan active • Choose your alert method below. Connect Discord only if you want Discord alerts."
                        loadNotificationSettings()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { accountText.text = "Signed in, but subscription status could not be checked." }
            } finally { connection?.disconnect() }
        }
    }

    private fun validateSubscriptionThenStart() {
        val token = ScannerSessionStore.getToken(this)
        if (token.isNullOrBlank()) {
            statusText.text = "Please sign in with your customer account first."
            return
        }
        statusText.text = "Checking your active subscription…"
        networkExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL("$API_BASE_URL/api/customer/me").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 12000; readTimeout = 12000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("x-device-id", deviceId())
                    setRequestProperty("Accept", "application/json")
                }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val payload = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val result = if (payload.isNotBlank()) JSONObject(payload) else JSONObject()
                if (code !in 200..299) {
                    ScannerSessionStore.clearToken(this)
                    runOnUiThread { statusText.text = "Your session is no longer valid. Please sign in again." }
                    return@execute
                }
                val subscription = result.optJSONObject("subscription") ?: JSONObject()
                val plan = subscription.optString("plan", "").lowercase()
                val status = subscription.optString("status", "").lowercase()
                if (status != "active" || plan !in listOf("basic", "premium")) {
                    runOnUiThread { statusText.text = "Scanner locked: an active Basic or Premium subscription is required. Your saved data remains on your account." }
                    return@execute
                }
                runOnUiThread {
                    requestNotificationPermissionIfNeeded()
                    statusText.text = "$plan subscription confirmed. Waiting for screen-capture permission…"
                    screenCaptureRequest.launch(projectionManager.createScreenCaptureIntent())
                }
            } catch (e: Exception) {
                runOnUiThread { statusText.text = "Could not verify your subscription: ${e.message ?: "network error"}" }
            } finally { connection?.disconnect() }
        }
    }

    private fun discordApiRequest(path: String, method: String = "GET", body: JSONObject? = null): Pair<Int, JSONObject> {
        val token = ScannerSessionStore.getToken(this) ?: throw IllegalStateException("Please sign in first.")
        var connection: HttpURLConnection? = null
        try {
            connection = (URL("$API_BASE_URL$path").openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 15000
                readTimeout = 15000
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("x-device-id", deviceId())
                setRequestProperty("Accept", "application/json")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (body != null) {
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val payload = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            return Pair(code, if (payload.isNotBlank() && payload.trimStart().startsWith("{")) JSONObject(payload) else JSONObject())
        } finally {
            connection?.disconnect()
        }
    }

    private fun loadNotificationSettings() {
        networkExecutor.execute {
            try {
                val (code, result) = discordApiRequest("/api/customer/notification-settings")
                if (code in 200..299) {
                    val method = result.optString("notificationMethod", "phone")
                    val index = when (method) { "discord" -> 1; "both" -> 2; else -> 0 }
                    runOnUiThread { if (::notificationMethodSpinner.isInitialized) notificationMethodSpinner.setSelection(index) }
                }
            } catch (e: Exception) {
                Log.w("OutcastsScanner", "Could not load notification preference: ${e.message}")
            }
        }
    }

    private fun saveNotificationSettings() {
        val method = when (notificationMethodSpinner.selectedItemPosition) {
            1 -> "discord"
            2 -> "both"
            else -> "phone"
        }
        discordStatusText.text = "Saving alert preference…"
        networkExecutor.execute {
            try {
                val (code, result) = discordApiRequest(
                    "/api/customer/notification-settings", "PUT",
                    JSONObject().put("notificationMethod", method)
                )
                runOnUiThread {
                    discordStatusText.text = if (code in 200..299 && result.optBoolean("saved")) {
                        when (method) {
                            "discord" -> "Saved. Alerts will be sent to your connected Discord channel only."
                            "both" -> "Saved. Phone and connected Discord alerts are enabled."
                            else -> "Saved. Phone notifications are enabled."
                        }
                    } else "Could not save alert preference: ${result.optString("error", "request_failed")}"
                }
            } catch (e: Exception) {
                runOnUiThread { discordStatusText.text = "Could not save alert preference: ${e.message ?: "network error"}" }
            }
        }
    }

    private fun startDiscordConnection() {
        if (ScannerSessionStore.getToken(this).isNullOrBlank()) {
            discordStatusText.text = "Please sign in to your scanner account first."
            return
        }
        discordStatusText.text = "Opening secure Discord authorisation…"
        networkExecutor.execute {
            try {
                val (code, result) = discordApiRequest("/api/customer/discord/connect")
                if (code !in 200..299) {
                    val error = result.optString("error", "discord_connect_failed")
                    runOnUiThread { discordStatusText.text = "Could not connect Discord: $error" }
                    return@execute
                }
                val authUrl = result.optString("authorizationUrl", "")
                if (authUrl.isBlank()) {
                    runOnUiThread { discordStatusText.text = "Discord did not return an authorisation link." }
                    return@execute
                }
                runOnUiThread {
                    discordStatusText.text = "Authorise The Outcasts Live Scanner in Discord, then return here and load your servers."
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)))
                }
            } catch (e: Exception) {
                runOnUiThread { discordStatusText.text = "Discord connection failed: ${e.message ?: "network error"}" }
            }
        }
    }

    private fun loadDiscordGuilds() {
        discordStatusText.text = "Loading your authorised Discord servers…"
        networkExecutor.execute {
            try {
                val (settingsCode, settings) = discordApiRequest("/api/customer/discord/settings")
                if (settingsCode == 403) {
                    runOnUiThread { discordStatusText.text = "Discord scammer alerts require an active Premium subscription." }
                    return@execute
                }
                val (code, result) = discordApiRequest("/api/customer/discord/guilds")
                if (code !in 200..299) {
                    val error = result.optString("error", "discord_guild_list_failed")
                    runOnUiThread {
                        discordStatusText.text = if (error == "discord_authorization_required" || code == 409)
                            "Connect Discord first, complete authorisation, then tap LOAD SERVERS."
                        else "Could not load servers: $error"
                    }
                    return@execute
                }
                val array = result.optJSONArray("guilds")
                val found = mutableListOf<DiscordOption>()
                if (array != null) {
                    for (i in 0 until array.length()) {
                        val item = array.optJSONObject(i) ?: continue
                        found.add(DiscordOption(item.optString("id"), item.optString("name")))
                    }
                }
                savedDiscordGuildId = settings.optString("guildId").takeIf { it.isNotBlank() && it != "null" }
                savedDiscordChannelId = settings.optString("channelId").takeIf { it.isNotBlank() && it != "null" }
                discordBotInviteUrl = result.optString("botInviteUrl").takeIf { it.isNotBlank() }
                val needsInvite = result.optBoolean("botInviteRequired", false)
                runOnUiThread {
                    discordGuilds = found
                    updatingGuildSpinner = true
                    discordGuildSpinner.adapter = themedSpinnerAdapter(
                        found.map { it.name }.ifEmpty { listOf("No available servers yet") }
                    )
                    val savedIndex = found.indexOfFirst { it.id == savedDiscordGuildId }
                    if (savedIndex >= 0) discordGuildSpinner.setSelection(savedIndex)
                    selectedDiscordGuildId = null
                    updatingGuildSpinner = false
                    discordInviteButton.visibility = if (needsInvite) android.view.View.VISIBLE else android.view.View.GONE
                    discordStatusText.text = when {
                        found.isNotEmpty() -> "Discord connected. Choose a server, then choose an alert channel."
                        needsInvite -> "Discord account authorised. Add the Scanner bot to a server you manage, then tap LOAD SERVERS again."
                        else -> "No eligible servers found. Check that your Discord account manages a server."
                    }
                    if (savedIndex >= 0) {
                        selectedDiscordGuildId = found[savedIndex].id
                        loadDiscordChannels(found[savedIndex].id)
                    } else if (found.isNotEmpty()) {
                        selectedDiscordGuildId = found[0].id
                        loadDiscordChannels(found[0].id)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { discordStatusText.text = "Could not load Discord servers: ${e.message ?: "network error"}" }
            }
        }
    }

    private fun loadDiscordChannels(guildId: String) {
        discordStatusText.text = "Loading channels…"
        networkExecutor.execute {
            try {
                val (code, result) = discordApiRequest("/api/customer/discord/channels?guildId=$guildId")
                if (code !in 200..299) {
                    val error = result.optString("error", "discord_channel_list_failed")
                    runOnUiThread {
                        discordStatusText.text = when (error) {
                            "add_scanner_bot_to_guild" -> "Add the Scanner bot to this server, then reload servers."
                            else -> "Could not load channels: $error"
                        }
                    }
                    return@execute
                }
                val array = result.optJSONArray("channels")
                val found = mutableListOf<DiscordOption>()
                if (array != null) {
                    for (i in 0 until array.length()) {
                        val item = array.optJSONObject(i) ?: continue
                        found.add(DiscordOption(item.optString("id"), "#${item.optString("name")}"))
                    }
                }
                runOnUiThread {
                    discordChannels = found
                    discordChannelSpinner.adapter = themedSpinnerAdapter(
                        found.map { it.name }.ifEmpty { listOf("No permitted text channels") }
                    )
                    val savedIndex = found.indexOfFirst { it.id == savedDiscordChannelId }
                    if (savedIndex >= 0) discordChannelSpinner.setSelection(savedIndex)
                    selectedDiscordChannelId = found.getOrNull(if (savedIndex >= 0) savedIndex else 0)?.id
                    if (found.isEmpty()) discordStatusText.text = "The Scanner bot needs View Channel, Send Messages and Embed Links permissions in a text channel."
                    else discordStatusText.text = "Choose one channel and tap SAVE DISCORD ALERT CHANNEL."
                }
            } catch (e: Exception) {
                runOnUiThread { discordStatusText.text = "Could not load Discord channels: ${e.message ?: "network error"}" }
            }
        }
    }

    private fun saveDiscordSettings() {
        val guildId = selectedDiscordGuildId
        val channelId = selectedDiscordChannelId
        if (guildId.isNullOrBlank() || channelId.isNullOrBlank()) {
            discordStatusText.text = "Choose an available server and text channel first."
            return
        }
        discordStatusText.text = "Saving your Discord alert channel…"
        networkExecutor.execute {
            try {
                val body = JSONObject().put("guildId", guildId).put("channelId", channelId)
                val (code, result) = discordApiRequest("/api/customer/discord/settings", "PUT", body)
                runOnUiThread {
                    if (code in 200..299 && result.optBoolean("saved")) {
                        savedDiscordGuildId = guildId
                        savedDiscordChannelId = channelId
                        discordStatusText.text = "Discord scammer alerts are set up successfully. ❤️"
                    } else {
                        val error = result.optString("error", "discord_settings_save_failed")
                        discordStatusText.text = when (error) {
                            "add_scanner_bot_to_guild" -> "Add the Scanner bot to this server, then try again."
                            "guild_not_authorized_reconnect_discord" -> "Your Discord authorisation expired. Connect Discord again."
                            "channel_unavailable_or_missing_permissions" -> "The Scanner bot needs View Channel, Send Messages and Embed Links permissions."
                            else -> "Could not save Discord settings: $error"
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { discordStatusText.text = "Could not save Discord settings: ${e.message ?: "network error"}" }
            }
        }
    }

    private fun signOutCustomer() {
        val token = ScannerSessionStore.getToken(this)
        if (token.isNullOrBlank()) {
            accountText.text = "You are already signed out."
            return
        }
        networkExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL("$API_BASE_URL/api/customer/auth/logout").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 10000; readTimeout = 10000; doOutput = true
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json")
                }
                connection.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
                connection.responseCode
            } catch (_: Exception) {
            } finally {
                connection?.disconnect()
                runOnUiThread {
                    try {
                        startService(Intent(this@MainActivity, ScreenCaptureService::class.java).apply {
                            action = ScreenCaptureService.ACTION_STOP
                        })
                    } catch (_: Exception) { }
                    ScannerSessionStore.clearToken(this@MainActivity)
                    accountText.text = "Signed out."
                    discordCard.visibility = android.view.View.GONE
                    statusText.text = "Scanner stopped. Sign in with an active customer account to continue."
                }
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (
            Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun themedSpinnerAdapter(items: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                val view = super.getView(position, convertView, parent)
                (view as? TextView)?.apply {
                    setTextColor(Color.WHITE)
                    textSize = 14f
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), 0, dp(38), 0)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                return view
            }

            override fun getDropDownView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                val view = super.getDropDownView(position, convertView, parent)
                (view as? TextView)?.apply {
                    setTextColor(Color.WHITE)
                    textSize = 14f
                    setPadding(dp(16), dp(13), dp(16), dp(13))
                    setBackgroundColor(Color.rgb(43, 37, 59))
                    maxLines = 2
                }
                return view
            }
        }.also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(17), dp(16), dp(17))
        background = rounded(
            Color.rgb(28, 25, 42),
            Color.rgb(57, 49, 76),
            dp(18).toFloat()
        )
    }

    private fun sectionLabel(value: String) = TextView(this).apply {
        text = value
        textSize = 12f
        letterSpacing = 0.13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.rgb(244, 199, 107))
    }

    private fun bodyText(value: String, size: Float) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(Color.rgb(174, 166, 192))
        setPadding(0, dp(9), 0, 0)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun actionButton(label: String, color: Int, textColor: Int) =
        Button(this).apply {
            text = label
            textSize = 14f
            letterSpacing = 0.04f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textColor)
            isAllCaps = false
            background = rounded(color, color, dp(14).toFloat())
            stateListAnimator = null
            minHeight = dp(54)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

    private fun buttonParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        dp(52)
    ).apply {
        topMargin = dp(14)
    }

    private fun sectionParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply {
        topMargin = dp(16)
    }

    private fun match() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    )

    private fun rounded(fill: Int, stroke: Int, radius: Float) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radius
            setStroke(dp(1), stroke)
        }

    private fun solid(color: Int) =
        GradientDrawable().apply {
            setColor(color)
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onStart() {
        super.onStart()

        // Restore statuses generated while the game was covering this activity.
        statusText.text = preferences.getString(
            "live_scanner_last_status",
            statusText.text?.toString().orEmpty()
        ) ?: statusText.text?.toString().orEmpty()

        if (!receiverRegistered) {
            val filter = IntentFilter(ScreenCaptureService.ACTION_STATUS)

            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(
                    statusReceiver,
                    filter,
                    Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(statusReceiver, filter)
            }

            receiverRegistered = true
        }
    }

    override fun onStop() {
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver)
            receiverRegistered = false
        }

        super.onStop()
    }
}

/** Stores the customer session token encrypted with an Android Keystore AES key. */
object ScannerSessionStore {
    private const val PREFS = "outcasts_scanner_session"
    private const val TOKEN_KEY = "encrypted_customer_token"
    private const val KEY_ALIAS = "the_outcasts_scanner_session_key"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    fun saveToken(context: Context, token: String): Boolean = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val combined = cipher.iv + encrypted
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(TOKEN_KEY, Base64.encodeToString(combined, Base64.NO_WRAP)).commit()
    } catch (_: Exception) { false }

    fun getToken(context: Context): String? {
        return try {
            val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(TOKEN_KEY, null) ?: return null
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= 12) return null
            val iv = combined.copyOfRange(0, 12)
            val ciphertext = combined.copyOfRange(12, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: Exception) { null }
    }

    fun clearToken(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(TOKEN_KEY).apply()
    }
}
