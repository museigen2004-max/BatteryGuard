package com.example.batteryguard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BatteryUiState(
    val percent: Int = -1,
    val isCharging: Boolean = false,
    val isFull: Boolean = false,
    val isMonitoring: Boolean = false,
    val isRinging: Boolean = false,
    val threshold: Int = BatteryMonitorService.DEFAULT_THRESHOLD
)

class BatteryMonitorService : Service() {

    companion object {
        const val DEFAULT_THRESHOLD = 95
        const val PREFS_NAME = "batteryguard_prefs"
        const val KEY_THRESHOLD = "threshold_percent"
        const val KEY_MONITORING = "monitoring_enabled"

        const val ACTION_START_MONITOR = "com.example.batteryguard.START_MONITOR"
        const val ACTION_STOP_ALARM = "com.example.batteryguard.STOP_ALARM"
        const val ACTION_TEST_ALARM = "com.example.batteryguard.TEST_ALARM"
        const val ACTION_UPDATE_THRESHOLD = "com.example.batteryguard.UPDATE_THRESHOLD"

        private const val MONITOR_CHANNEL_ID = "batteryguard_monitor"
        private const val ALARM_CHANNEL_ID = "batteryguard_alarm"
        private const val MONITOR_NOTIFICATION_ID = 1001
        private const val ALARM_NOTIFICATION_ID = 1002

        private val _uiState = MutableStateFlow(BatteryUiState())
        val uiState: StateFlow<BatteryUiState> = _uiState.asStateFlow()

        fun loadThreshold(context: Context): Int {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getInt(KEY_THRESHOLD, DEFAULT_THRESHOLD).coerceIn(50, 100)
        }

        fun saveThreshold(context: Context, value: Int) {
            val safeValue = value.coerceIn(50, 100)
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_THRESHOLD, safeValue)
                .apply()
            _uiState.value = _uiState.value.copy(threshold = safeValue)
        }

        fun readCurrentBattery(context: Context): Triple<Int, Boolean, Boolean> {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            return parseBatteryIntent(intent)
        }

        private fun parseBatteryIntent(intent: Intent?): Triple<Int, Boolean, Boolean> {
            if (intent == null) return Triple(-1, false, false)
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val percent = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isFull = status == BatteryManager.BATTERY_STATUS_FULL
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || isFull
            return Triple(percent, isCharging, isFull)
        }

        fun refreshSnapshot(context: Context) {
            val (percent, isCharging, isFull) = readCurrentBattery(context)
            _uiState.value = _uiState.value.copy(
                percent = percent,
                isCharging = isCharging,
                isFull = isFull,
                threshold = loadThreshold(context)
            )
        }
    }

    private var mediaPlayer: MediaPlayer? = null
    private var receiverRegistered = false
    private var monitoringActive = false
    private var alarmDismissedForCharge = false
    private var isTestAlarmActive = false
    private var threshold = DEFAULT_THRESHOLD

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            handleBatteryUpdate(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        threshold = loadThreshold(this)
        createNotificationChannels()
        registerBatteryListener()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        threshold = loadThreshold(this)

        when (intent?.action) {
            ACTION_TEST_ALARM -> {
                promoteToForeground(buildMonitorNotification(_uiState.value.percent, _uiState.value.isCharging, true))
                isTestAlarmActive = true
                startAlarmSound(
                    title = "BatteryGuard Test Alarm",
                    message = "Tap Stop Alarm below to silence it."
                )
            }

            ACTION_STOP_ALARM -> {
                stopAlarmSound()
                if (!isTestAlarmActive && _uiState.value.isCharging) {
                    alarmDismissedForCharge = true
                }
                val wasTestOnly = isTestAlarmActive && !monitoringActive
                isTestAlarmActive = false
                if (wasTestOnly) {
                    stopSelf()
                }
            }

            ACTION_UPDATE_THRESHOLD -> {
                alarmDismissedForCharge = false
                if (monitoringActive) {
                    val snapshot = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    handleBatteryUpdate(snapshot)
                }
            }

            else -> {
                monitoringActive = true
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_MONITORING, true)
                    .apply()
                _uiState.value = _uiState.value.copy(isMonitoring = true, threshold = threshold)

                val snapshot = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val (percent, isCharging, _) = parseBatteryIntent(snapshot)
                promoteToForeground(buildMonitorNotification(percent, isCharging, false))
                handleBatteryUpdate(snapshot)
            }
        }

        return if (monitoringActive) START_STICKY else START_NOT_STICKY
    }

    private fun promoteToForeground(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, MONITOR_NOTIFICATION_ID, notification, fgsType)
    }

    private fun registerBatteryListener() {
        if (receiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ContextCompat.registerReceiver(this, batteryReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    private fun handleBatteryUpdate(intent: Intent?) {
        val (percent, isCharging, isFull) = parseBatteryIntent(intent)
        _uiState.value = _uiState.value.copy(
            percent = percent,
            isCharging = isCharging,
            isFull = isFull,
            threshold = threshold,
            isMonitoring = monitoringActive
        )

        if (!monitoringActive) return

        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(MONITOR_NOTIFICATION_ID, buildMonitorNotification(percent, isCharging, false))

        if (!isCharging) {
            alarmDismissedForCharge = false
            if (!isTestAlarmActive && mediaPlayer != null) {
                stopAlarmSound()
            }
            return
        }

        val reachedTarget = isFull || (percent >= 0 && percent >= threshold)
        if (reachedTarget && !alarmDismissedForCharge && mediaPlayer == null) {
            val title = if (isFull || percent >= 100) {
                "Battery Full ($percent%)"
            } else {
                "Battery Reached $percent%"
            }
            startAlarmSound(
                title = title,
                message = "Unplug your charger or tap Stop Alarm."
            )
        }
    }

    private fun startAlarmSound(title: String, message: String) {
        stopAlarmSound()

        val candidates: List<Uri> = listOfNotNull(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        )

        for (uri in candidates) {
            try {
                val player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
                    setDataSource(this@BatteryMonitorService, uri)
                    isLooping = true
                    prepare()
                    start()
                }
                mediaPlayer = player
                break
            } catch (_: Exception) {
                // Try next fallback ringtone URI
            }
        }

        _uiState.value = _uiState.value.copy(isRinging = true)
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(ALARM_NOTIFICATION_ID, buildAlarmNotification(title, message))
    }

    private fun stopAlarmSound() {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (_: Exception) {
            // Safe cleanup
        }
        mediaPlayer = null
        _uiState.value = _uiState.value.copy(isRinging = false)

        val manager = getSystemService(NotificationManager::class.java)
        manager.cancel(ALARM_NOTIFICATION_ID)
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java)

        val monitorChannel = NotificationChannel(
            MONITOR_CHANNEL_ID,
            "Battery Monitoring Status",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows that BatteryGuard is watching your charge level."
            setShowBadge(false)
        }

        val alarmChannel = NotificationChannel(
            ALARM_CHANNEL_ID,
            "Full Battery Alarm",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alert banner shown when BatteryGuard sounds the alarm."
            setSound(null, null)
            enableVibration(true)
        }

        manager.createNotificationChannel(monitorChannel)
        manager.createNotificationChannel(alarmChannel)
    }

    private fun openAppPendingIntent(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun stopAlarmPendingIntent(): PendingIntent {
        val stopIntent = Intent(this, BatteryMonitorService::class.java).apply {
            action = ACTION_STOP_ALARM
        }
        return PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildMonitorNotification(percent: Int, isCharging: Boolean, isTest: Boolean): Notification {
        val text = when {
            isTest -> "Testing alarm sound..."
            percent < 0 -> "Watching battery level (alarm at $threshold%)"
            isCharging -> "$percent% · Charging — alarm set at $threshold%"
            else -> "$percent% · On battery — alarm armed for $threshold%"
        }

        return NotificationCompat.Builder(this, MONITOR_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle("BatteryGuard Active")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppPendingIntent())
            .build()
    }

    private fun buildAlarmNotification(title: String, message: String): Notification {
        return NotificationCompat.Builder(this, ALARM_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(message)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .setContentIntent(openAppPendingIntent())
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop Alarm",
                stopAlarmPendingIntent()
            )
            .build()
    }

    override fun onDestroy() {
        stopAlarmSound()
        if (receiverRegistered) {
            try {
                unregisterReceiver(batteryReceiver)
            } catch (_: IllegalArgumentException) {
                // Already unregistered
            }
            receiverRegistered = false
        }
        monitoringActive = false
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_MONITORING, false)
            .apply()
        _uiState.value = _uiState.value.copy(isMonitoring = false, isRinging = false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
