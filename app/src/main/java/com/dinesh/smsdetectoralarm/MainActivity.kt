package com.dinesh.smsdetectoralarm

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*
import java.util.regex.Pattern

object AppConfig {
    private const val PREFS_NAME = "SmsDetectorAlarmPrefs"

    const val DEF_BANK = "SBI"
    const val DEF_ACC = "4046"
    const val DEF_MIN = "25000"
    const val DEF_MAX = "99999999"
    const val DEF_KEYWORDS = "credited, salary, 25000, received"
    const val DEF_SAMPLE = "Dear Customer, Your A/c XXXX4046 is credited by Rs.25,000.00 on Salary transfer - SBI"

    fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun initDefaultsIfFirstRun(ctx: Context) {
        val p = prefs(ctx)
        if (!p.getBoolean("initialized", false)) {
            resetToDefaults(ctx)
        }
    }

    fun resetToDefaults(ctx: Context) {
        prefs(ctx).edit().apply {
            putBoolean("initialized", true)
            putString("bank", DEF_BANK)
            putString("acc", DEF_ACC)
            putString("min", DEF_MIN)
            putString("max", DEF_MAX)
            putString("keywords", DEF_KEYWORDS)
            putString("sample", DEF_SAMPLE)
            putBoolean("always_on", true)
            putLong("start_time", 0L)
            putLong("end_time", 0L)
            putBoolean("override_silent", true)
            putBoolean("flashlight", true)
            apply()
        }
    }

    fun addLog(ctx: Context, entry: String) {
        val p = prefs(ctx)
        val time = SimpleDateFormat("dd MMM hh:mm:ss a", Locale.getDefault()).format(Date())
        val existing = p.getString("logs", "") ?: ""
        val updated = "[$time] $entry\n---\n$existing".take(6000)
        p.edit().putString("logs", updated).apply()
    }
}

object SmartMessageEvaluator {

    data class EvalResult(val shouldTrigger: Boolean, val reason: String, val detectedAmount: Double)

    fun evaluate(ctx: Context, rawText: String, messageId: String): EvalResult {
        val p = AppConfig.prefs(ctx)

        val processedIds = p.getStringSet("processed_ids", emptySet()) ?: emptySet()
        if (processedIds.contains(messageId)) {
            return EvalResult(false, "Ignored: Duplicate/Old Message ID", 0.0)
        }

        if (!p.getBoolean("always_on", true)) {
            val now = System.currentTimeMillis()
            val start = p.getLong("start_time", 0L)
            val end = p.getLong("end_time", 0L)
            if (start > 0 && end > 0 && (now < start || now > end)) {
                return EvalResult(false, "Ignored: Outside Scheduled Date/Time", 0.0)
            }
        }

        val cleanText = rawText.lowercase(Locale.getDefault())
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val debitWords = listOf("debited", "debit", "spent", "withdrawn", "paid", "sent to", "deducted")
        if (debitWords.any { cleanText.contains(it) } && !cleanText.contains("credited") && !cleanText.contains("received")) {
            return EvalResult(false, "Blocked: Debit/Spent transaction detected", 0.0)
        }

        val creditWords = listOf("credited", "credit", "received", "deposited", "salary")
        val hasCredit = creditWords.any { cleanText.contains(it) }
        if (!hasCredit) {
            return EvalResult(false, "Ignored: No 'credited/received' keyword found", 0.0)
        }

        val extractedAmounts = extractAllAmounts(cleanText)
        val minAmt = p.getString("min", AppConfig.DEF_MIN)?.toDoubleOrNull() ?: 25000.0
        val maxAmt = p.getString("max", AppConfig.DEF_MAX)?.toDoubleOrNull() ?: 99999999.0
        val matchedAmount = extractedAmounts.firstOrNull { it in minAmt..maxAmt }

        if (matchedAmount != null) {
            val lastAmt = p.getFloat("last_trig_amt", -1f).toDouble()
            val lastTime = p.getLong("last_trig_time", 0L)
            if (lastAmt == matchedAmount && (System.currentTimeMillis() - lastTime) < 10 * 60 * 1000) {
                return EvalResult(false, "Ignored: Same amount ($matchedAmount) already alarmed within 10 mins", matchedAmount)
            }
        }

        var totalCriteria = 0
        var matchedCriteria = 0
        val matchDetails = mutableListOf<String>()

        val bank = (p.getString("bank", AppConfig.DEF_BANK) ?: "").trim().lowercase(Locale.getDefault())
        if (bank.isNotEmpty()) {
            totalCriteria++
            if (cleanText.contains(bank)) {
                matchedCriteria++
                matchDetails.add("Bank($bank)")
            }
        }

        val acc = (p.getString("acc", AppConfig.DEF_ACC) ?: "").trim()
        if (acc.isNotEmpty()) {
            totalCriteria++
            val accRegex = Regex("[xX*\\-\\s]*$acc\\b")
            if (accRegex.containsMatchIn(rawText) || cleanText.contains(acc)) {
                matchedCriteria++
                matchDetails.add("Acc($acc)")
            }
        }

        totalCriteria++
        if (matchedAmount != null) {
            matchedCriteria++
            matchDetails.add("Amt($matchedAmount)")
        }

        val keywords = (p.getString("keywords", AppConfig.DEF_KEYWORDS) ?: "")
            .split(",")
            .map { it.trim().lowercase(Locale.getDefault()) }
            .filter { it.isNotEmpty() }

        if (keywords.isNotEmpty()) {
            totalCriteria++
            val kwHit = keywords.any { kw ->
                if (kw == "25000" && matchedAmount == 25000.0) true
                else cleanText.contains(kw)
            }
            if (kwHit) {
                matchedCriteria++
                matchDetails.add("Keyword")
            }
        }

        val scorePercent = if (totalCriteria > 0) (matchedCriteria * 100) / totalCriteria else 0

        return if (scorePercent >= 50) {
            val newSet = processedIds.toMutableSet().apply {
                add(messageId)
                if (size > 500) remove(first())
            }
            p.edit()
                .putStringSet("processed_ids", newSet)
                .putFloat("last_trig_amt", (matchedAmount ?: 0.0).toFloat())
                .putLong("last_trig_time", System.currentTimeMillis())
                .apply()

            EvalResult(true, "MATCHED ($scorePercent%): ${matchDetails.joinToString(", ")}", matchedAmount ?: 0.0)
        } else {
            EvalResult(false, "Rejected ($scorePercent% < 50% required)", 0.0)
        }
    }

    private fun extractAllAmounts(text: String): List<Double> {
        val list = mutableListOf<Double>()
        val thousandMatcher = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(?:thousand|k)\\b").matcher(text)
        while (thousandMatcher.find()) {
            thousandMatcher.group(1)?.toDoubleOrNull()?.let { list.add(it * 1000.0) }
        }
        val numMatcher = Pattern.compile("\\b\\d{1,3}(?:,\\d{2,3})+(?:\\.\\d+)?\\b|\\b\\d+(?:\\.\\d+)?\\b").matcher(text)
        while (numMatcher.find()) {
            val cleanNum = numMatcher.group().replace(",", "")
            cleanNum.toDoubleOrNull()?.let {
                if (it >= 10.0) list.add(it)
            }
        }
        return list
    }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Telephony.Sms.Intents.SMS_RECEIVED_ACTION) {
            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            if (!messages.isNullOrEmpty()) {
                val fullBody = StringBuilder()
                var sender = ""
                var timestamp = 0L

                for (msg in messages) {
                    fullBody.append(msg.messageBody ?: "")
                    if (sender.isEmpty()) sender = msg.originatingAddress ?: "Unknown"
                    if (timestamp == 0L) timestamp = msg.timestampMillis
                }

                val bodyStr = fullBody.toString()
                val msgId = "SMS_${sender}_${timestamp}_${bodyStr.hashCode()}"
                val result = SmartMessageEvaluator.evaluate(context, bodyStr, msgId)

                AppConfig.addLog(context, "SMS from $sender -> ${result.reason}\nMsg: $bodyStr")

                if (result.shouldTrigger) {
                    AlarmGuardService.triggerAlarm(context, "SMS ($sender):\n$bodyStr")
                }
            }
        }
    }
}

class BankNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == packageName) return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: ""

        val combined = "$title $bigText $text".trim()
        if (combined.length < 10) return

        val msgId = "NOTIF_${sbn.packageName}_${sbn.postTime}_${combined.hashCode()}"
        val result = SmartMessageEvaluator.evaluate(this, combined, msgId)

        if (result.shouldTrigger) {
            AppConfig.addLog(this, "Notification (${sbn.packageName}) -> ${result.reason}\nMsg: $combined")
            AlarmGuardService.triggerAlarm(this, "Notification (${sbn.packageName}):\n$combined")
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AppConfig.addLog(context, "System Event (${intent.action}) -> Restarting Guard Service")
        AlarmGuardService.startGuard(context)
    }
}

class AlarmGuardService : Service() {

    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private var isAlarmRinging = false
    private var flashState = false

    companion object {
        const val CHANNEL_GUARD = "sms_guard_channel"
        const val CHANNEL_ALARM = "sms_alarm_critical_channel"
        const val ACTION_START_GUARD = "ACTION_START_GUARD"
        const val ACTION_TRIGGER_ALARM = "ACTION_TRIGGER_ALARM"
        const val ACTION_STOP_ALARM = "ACTION_STOP_ALARM"
        const val EXTRA_MSG = "EXTRA_MSG"

        fun startGuard(ctx: Context) {
            val i = Intent(ctx, AlarmGuardService::class.java).apply { action = ACTION_START_GUARD }
            ContextCompat.startForegroundService(ctx, i)
        }

        fun triggerAlarm(ctx: Context, message: String) {
            val i = Intent(ctx, AlarmGuardService::class.java).apply {
                action = ACTION_TRIGGER_ALARM
                putExtra(EXTRA_MSG, message)
            }
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stopAlarm(ctx: Context) {
            val i = Intent(ctx, AlarmGuardService::class.java).apply { action = ACTION_STOP_ALARM }
            ctx.startService(i)
        }
    }

    private val antiMuteAndFlashRunnable = object : Runnable {
        override fun run() {
            if (!isAlarmRinging) return
            val p = AppConfig.prefs(this@AlarmGuardService)

            if (p.getBoolean("override_silent", true)) {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.mode = AudioManager.MODE_NORMAL
                am.isSpeakerphoneOn = true
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                if (am.getStreamVolume(AudioManager.STREAM_ALARM) < maxVol) {
                    am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
                }
            }

            if (p.getBoolean("flashlight", true)) {
                toggleFlashlight(!flashState)
            }

            handler.postDelayed(this, 600)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannels()

        when (intent?.action) {
            ACTION_TRIGGER_ALARM -> {
                val msg = intent.getStringExtra(EXTRA_MSG) ?: "Credit SMS Detected!"
                startUnstoppableAlarm(msg)
            }
            ACTION_STOP_ALARM -> {
                stopUnstoppableAlarm()
                showGuardNotification()
            }
            else -> {
                if (!isAlarmRinging) showGuardNotification()
            }
        }
        return START_STICKY
    }

    private fun showGuardNotification() {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_GUARD)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("SMS Detector Alarm Active (24/7)")
            .setContentText("Monitoring incoming credit SMS & notifications...")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()

        startForeground(101, notif)
    }

    private fun startUnstoppableAlarm(message: String) {
        isAlarmRinging = true

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmsAlarm::WakeLock").apply {
            acquire(15 * 60 * 1000L)
        }

        val fullScreenIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("ALARM_ACTIVE", true)
            putExtra(EXTRA_MSG, message)
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            this, 999, fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alarmNotif = NotificationCompat.Builder(this, CHANNEL_ALARM)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("SALARY / CREDIT DETECTED!")
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setOngoing(true)
            .build()

        startForeground(101, alarmNotif)

        try {
            startActivity(fullScreenIntent)
        } catch (_: Exception) {}

        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION) {
            ToneGenerator(AudioManager.STREAM_VOICE_CALL, 100).startTone(ToneGenerator.TONE_PROP_BEEP2, 1000)
        }

        try {
            mediaPlayer?.release()
            val savedUriStr = AppConfig.prefs(this).getString("audio_uri", null)
            val audioUri = if (!savedUriStr.isNullOrEmpty()) Uri.parse(savedUriStr)
            else RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)

            mediaPlayer = MediaPlayer().apply {
                setDataSource(this@AlarmGuardService, audioUri)
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                isLooping = true
                prepare()
                start()
            }
        } catch (e: Exception) {
            val fallbackUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            mediaPlayer = MediaPlayer.create(this, fallbackUri)?.apply {
                isLooping = true
                start()
            }
        }

        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        val sosPattern = longArrayOf(0, 500, 200, 500, 200, 1000, 400)
        vibrator?.vibrate(VibrationEffect.createWaveform(sosPattern, 0))

        handler.post(antiMuteAndFlashRunnable)
    }

    private fun stopUnstoppableAlarm() {
        isAlarmRinging = false
        handler.removeCallbacks(antiMuteAndFlashRunnable)
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
        vibrator?.cancel()
        toggleFlashlight(false)
        if (wakeLock?.isHeld == true) wakeLock?.release()
    }

    private fun toggleFlashlight(enable: Boolean) {
        try {
            val camManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = camManager.cameraIdList.firstOrNull() ?: return
            camManager.setTorchMode(camId, enable)
            flashState = enable
        } catch (_: Exception) {}
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val restartIntent = Intent(applicationContext, BootReceiver::class.java).apply {
            action = "com.dinesh.smsdetectoralarm.RESTART_SERVICE"
        }
        val pi = PendingIntent.getBroadcast(
            applicationContext, 1001, restartIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
        )
        val alarmMgr = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarmMgr.setExactAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + 1000,
            pi
        )
        super.onTaskRemoved(rootIntent)
    }

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val guardCh = NotificationChannel(CHANNEL_GUARD, "24/7 Guard Service", NotificationManager.IMPORTANCE_LOW)
        val alarmCh = NotificationChannel(CHANNEL_ALARM, "Critical Credit Alarm", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(guardCh)
        nm.createNotificationChannel(alarmCh)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

class MainActivity : AppCompatActivity() {

    private lateinit var etBank: EditText
    private lateinit var etAcc: EditText
    private lateinit var etMin: EditText
    private lateinit var etMax: EditText
    private lateinit var etKeywords: EditText
    private lateinit var etSample: EditText
    private lateinit var swAlwaysOn: Switch
    private lateinit var layoutSchedule: LinearLayout
    private lateinit var btnStartTime: Button
    private lateinit var btnEndTime: Button
    private lateinit var tvSelectedAudio: TextView
    private lateinit var swOverrideSilent: Switch
    private lateinit var swFlashlight: Switch
    private lateinit var tvHealthStatus: TextView

    private lateinit var dashboardContainer: View
    private lateinit var alarmOverlayContainer: View
    private lateinit var tvAlarmMessageDetails: TextView
    private lateinit var btnStep1Awake: Button
    private lateinit var btnStep2Dismiss: Button

    private val audioPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            AppConfig.prefs(this).edit().putString("audio_uri", uri.toString()).apply()
            tvSelectedAudio.text = "Selected Audio: ${uri.lastPathSegment ?: "Custom Audio Saved"}"
            Toast.makeText(this, "Permanent Alarm Audio Saved!", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContentView(R.layout.activity_main)
        AppConfig.initDefaultsIfFirstRun(this)
        bindViews()
        loadSavedSettingsToUI()
        setupClickListeners()
        AlarmGuardService.startGuard(this)
        handleIncomingAlarmIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingAlarmIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        updateSystemHealthDashboard()
    }

    private fun bindViews() {
        etBank = findViewById(R.id.etBankName)
        etAcc = findViewById(R.id.etAccountLast4)
        etMin = findViewById(R.id.etMinAmount)
        etMax = findViewById(R.id.etMaxAmount)
        etKeywords = findViewById(R.id.etKeywords)
        etSample = findViewById(R.id.etSampleMessage)
        swAlwaysOn = findViewById(R.id.swAlwaysOn)
        layoutSchedule = findViewById(R.id.layoutSchedulePicker)
        btnStartTime = findViewById(R.id.btnPickStartTime)
        btnEndTime = findViewById(R.id.btnPickEndTime)
        tvSelectedAudio = findViewById(R.id.tvSelectedAudio)
        swOverrideSilent = findViewById(R.id.swOverrideSilent)
        swFlashlight = findViewById(R.id.swFlashlight)
        tvHealthStatus = findViewById(R.id.tvHealthStatus)

        dashboardContainer = findViewById(R.id.dashboardContainer)
        alarmOverlayContainer = findViewById(R.id.alarmOverlayContainer)
        tvAlarmMessageDetails = findViewById(R.id.tvAlarmMessageDetails)
        btnStep1Awake = findViewById(R.id.btnStep1Awake)
        btnStep2Dismiss = findViewById(R.id.btnStep2Dismiss)
    }

    private fun loadSavedSettingsToUI() {
        val p = AppConfig.prefs(this)
        etBank.setText(p.getString("bank", AppConfig.DEF_BANK))
        etAcc.setText(p.getString("acc", AppConfig.DEF_ACC))
        etMin.setText(p.getString("min", AppConfig.DEF_MIN))
        etMax.setText(p.getString("max", AppConfig.DEF_MAX))
        etKeywords.setText(p.getString("keywords", AppConfig.DEF_KEYWORDS))
        etSample.setText(p.getString("sample", AppConfig.DEF_SAMPLE))

        val alwaysOn = p.getBoolean("always_on", true)
        swAlwaysOn.isChecked = alwaysOn
        layoutSchedule.visibility = if (alwaysOn) View.GONE else View.VISIBLE

        swOverrideSilent.isChecked = p.getBoolean("override_silent", true)
        swFlashlight.isChecked = p.getBoolean("flashlight", true)

        val audioUri = p.getString("audio_uri", null)
        if (!audioUri.isNullOrEmpty()) {
            tvSelectedAudio.text = "Selected Audio: Custom Audio Saved"
        }
    }

    private fun setupClickListeners() {
        swAlwaysOn.setOnCheckedChangeListener { _, isChecked ->
            layoutSchedule.visibility = if (isChecked) View.GONE else View.VISIBLE
        }

        btnStartTime.setOnClickListener { pickDateTime(true) }
        btnEndTime.setOnClickListener { pickDateTime(false) }

        findViewById<Button>(R.id.btnSelectAudio).setOnClickListener {
            audioPickerLauncher.launch(arrayOf("audio/*"))
        }

        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener {
            AppConfig.prefs(this).edit().apply {
                putString("bank", etBank.text.toString().trim())
                putString("acc", etAcc.text.toString().trim())
                putString("min", etMin.text.toString().trim())
                putString("max", etMax.text.toString().trim())
                putString("keywords", etKeywords.text.toString().trim())
                putString("sample", etSample.text.toString().trim())
                putBoolean("always_on", swAlwaysOn.isChecked)
                putBoolean("override_silent", swOverrideSilent.isChecked)
                putBoolean("flashlight", swFlashlight.isChecked)
                apply()
            }
            AlarmGuardService.startGuard(this)
            Toast.makeText(this, "Settings Saved & Detector Armed 24/7!", Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.btnResetDefault).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Reset to Default?")
                .setMessage("আপনার করা সব পরিবর্তন মুছে গিয়ে প্রথম দিনের ডিফল্ট তথ্যগুলো আবার বসে যাবে। নিশ্চিত?")
                .setPositiveButton("Yes, Reset") { _, _ ->
                    AppConfig.resetToDefaults(this)
                    loadSavedSettingsToUI()
                    Toast.makeText(this, "Restored to Default Settings!", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        findViewById<Button>(R.id.btnTestAlarm).setOnClickListener {
            val bank = etBank.text.toString().ifEmpty { "SBI" }
            val acc = etAcc.text.toString().ifEmpty { "4046" }
            val amt = etMin.text.toString().ifEmpty { "25000" }
            val testMsg = "$bank $acc $amt credited"

            AlertDialog.Builder(this)
                .setTitle("Real-Time Test Alarm Guide")
                .setMessage("অ্যালার্মটি আসল পরিস্থিতিতে পরীক্ষা করতে অন্য একটি ফোন থেকে আপনার এই নম্বরে নিচের মেসেজটি SMS করুন:\n\n\"$testMsg\"\n\nমেসেজটি ঢোকার সাথে সাথেই অ্যালার্ম বেজে উঠবে!")
                .setPositiveButton("Copy Sample SMS") { _, _ ->
                    val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cb.setPrimaryClip(ClipData.newPlainText("TestSMS", testMsg))
                    Toast.makeText(this, "Copied! Send this from another phone.", Toast.LENGTH_LONG).show()
                }
                .setNegativeButton("Close", null)
                .show()
        }

        findViewById<Button>(R.id.btnViewLogs).setOnClickListener {
            val logs = AppConfig.prefs(this).getString("logs", "No messages scanned yet.")
            AlertDialog.Builder(this)
                .setTitle("Detection & Match Logs")
                .setMessage(logs)
                .setPositiveButton("OK", null)
                .setNeutralButton("Clear Logs") { _, _ ->
                    AppConfig.prefs(this).edit().remove("logs").apply()
                }
                .show()
        }

        findViewById<Button>(R.id.btnBackupRestore).setOnClickListener {
            val p = AppConfig.prefs(this)
            val json = JSONObject().apply {
                put("bank", p.getString("bank", AppConfig.DEF_BANK))
                put("acc", p.getString("acc", AppConfig.DEF_ACC))
                put("min", p.getString("min", AppConfig.DEF_MIN))
                put("max", p.getString("max", AppConfig.DEF_MAX))
                put("keywords", p.getString("keywords", AppConfig.DEF_KEYWORDS))
                put("sample", p.getString("sample", AppConfig.DEF_SAMPLE))
            }.toString()

            val input = EditText(this).apply { setText(json) }
            AlertDialog.Builder(this)
                .setTitle("Backup / Restore Settings")
                .setMessage("নিচের কোডটি কপি করে সেভ রাখুন, অথবা আগের কোড পেস্ট করে Restore চাপুন:")
                .setView(input)
                .setPositiveButton("Restore") { _, _ ->
                    try {
                        val obj = JSONObject(input.text.toString())
                        p.edit().apply {
                            putString("bank", obj.getString("bank"))
                            putString("acc", obj.getString("acc"))
                            putString("min", obj.getString("min"))
                            putString("max", obj.getString("max"))
                            putString("keywords", obj.getString("keywords"))
                            putString("sample", obj.getString("sample"))
                            apply()
                        }
                        loadSavedSettingsToUI()
                        Toast.makeText(this, "Settings Restored!", Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {
                        Toast.makeText(this, "Invalid Backup Code!", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNeutralButton("Copy Backup") { _, _ ->
                    val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cb.setPrimaryClip(ClipData.newPlainText("Backup", json))
                    Toast.makeText(this, "Backup Copied!", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        findViewById<Button>(R.id.btnFixPermissions).setOnClickListener {
            val perms = mutableListOf(
                Manifest.permission.RECEIVE_SMS,
                Manifest.permission.READ_SMS,
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.CAMERA
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)

            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(i)
            }

            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.isNotificationPolicyAccessGranted) {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            }
        }

        findViewById<Button>(R.id.btnMiuiSetup).setOnClickListener {
            try {
                val intent = Intent("miui.intent.action.OP_AUTO_START").apply {
                    addCategory(Intent.CATEGORY_DEFAULT)
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }

        findViewById<Button>(R.id.btnNotifAccess).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        findViewById<Button>(R.id.btnAppInfoRestricted).setOnClickListener {
            Toast.makeText(this, "ওপরের ডান কোণায় ৩-ডট মেনুতে ট্যাপ করে 'Allow restricted settings' অন করুন!", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        btnStep1Awake.setOnClickListener {
            btnStep1Awake.visibility = View.GONE
            btnStep2Dismiss.visibility = View.VISIBLE
        }

        btnStep2Dismiss.setOnClickListener {
            AlarmGuardService.stopAlarm(this)
            alarmOverlayContainer.visibility = View.GONE
            dashboardContainer.visibility = View.VISIBLE
            btnStep1Awake.visibility = View.VISIBLE
            btnStep2Dismiss.visibility = View.GONE
        }
    }

    private fun pickDateTime(isStart: Boolean) {
        val cal = Calendar.getInstance()
        DatePickerDialog(this, { _, y, m, d ->
            TimePickerDialog(this, { _, h, min ->
                cal.set(y, m, d, h, min, 0)
                val fmt = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(cal.time)
                if (isStart) {
                    AppConfig.prefs(this).edit().putLong("start_time", cal.timeInMillis).apply()
                    btnStartTime.text = "Start: $fmt"
                } else {
                    AppConfig.prefs(this).edit().putLong("end_time", cal.timeInMillis).apply()
                    btnEndTime.text = "End: $fmt"
                }
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), false).show()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun updateSystemHealthDashboard() {
        val smsOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batOk = pm.isIgnoringBatteryOptimizations(packageName)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val dndOk = nm.isNotificationPolicyAccessGranted

        if (smsOk && batOk && dndOk) {
            tvHealthStatus.text = "STATUS: 100% ARMED & READY (Redmi Note 10S Protected)"
            tvHealthStatus.setTextColor(0xFF34D399.toInt())
        } else {
            val missing = mutableListOf<String>()
            if (!smsOk) missing.add("SMS")
            if (!batOk) missing.add("Battery")
            if (!dndOk) missing.add("DND Override")
            tvHealthStatus.text = "WARNING: Missing ${missing.joinToString(", ")}! Tap buttons below:"
            tvHealthStatus.setTextColor(0xFFF87171.toInt())
        }
    }

    private fun handleIncomingAlarmIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("ALARM_ACTIVE", false) == true) {
            val msg = intent.getStringExtra(AlarmGuardService.EXTRA_MSG) ?: "Credit Alert!"
            tvAlarmMessageDetails.text = msg
            dashboardContainer.visibility = View.GONE
            alarmOverlayContainer.visibility = View.VISIBLE
            btnStep1Awake.visibility = View.VISIBLE
            btnStep2Dismiss.visibility = View.GONE
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (alarmOverlayContainer.visibility == View.VISIBLE &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
