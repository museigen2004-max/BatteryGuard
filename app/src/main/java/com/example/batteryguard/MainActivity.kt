package com.example.batteryguard

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private var isUnrestricted by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        refreshStatus()

        setContent {
            MaterialTheme {
                val state by BatteryMonitorService.uiState.collectAsState()

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { _ ->
                    startMonitoringService()
                }

                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    BatteryGuardScreen(
                        modifier = Modifier.padding(innerPadding),
                        state = state,
                        isUnrestricted = isUnrestricted,
                        onToggleMonitoring = { turnOn ->
                            if (turnOn) {
                                requestPermissionThenStart(notificationPermissionLauncher)
                            } else {
                                stopMonitoringService()
                            }
                        },
                        onThresholdChanged = { newThreshold ->
                            BatteryMonitorService.saveThreshold(this, newThreshold)
                            if (state.isMonitoring) {
                                startService(
                                    Intent(this, BatteryMonitorService::class.java).apply {
                                        action = BatteryMonitorService.ACTION_UPDATE_THRESHOLD
                                    }
                                )
                            }
                        },
                        onTestAlarm = {
                            val testIntent = Intent(this, BatteryMonitorService::class.java).apply {
                                action = BatteryMonitorService.ACTION_TEST_ALARM
                            }
                            ContextCompat.startForegroundService(this, testIntent)
                        },
                        onStopAlarm = {
                            val stopIntent = Intent(this, BatteryMonitorService::class.java).apply {
                                action = BatteryMonitorService.ACTION_STOP_ALARM
                            }
                            try {
                                startService(stopIntent)
                            } catch (_: Exception) {
                                // Service is already stopped
                            }
                        },
                        onOpenBatterySettings = { openBatteryOptimizationSettings() }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        BatteryMonitorService.refreshSnapshot(this)
        val pm = getSystemService(PowerManager::class.java)
        isUnrestricted = pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestPermissionThenStart(
        launcher: androidx.activity.result.ActivityResultLauncher<String>
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startMonitoringService()
    }

    private fun startMonitoringService() {
        val intent = Intent(this, BatteryMonitorService::class.java).apply {
            action = BatteryMonitorService.ACTION_START_MONITOR
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopMonitoringService() {
        stopService(Intent(this, BatteryMonitorService::class.java))
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimizationSettings() {
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        try {
            startActivity(directIntent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}

@Composable
private fun BatteryGuardScreen(
    modifier: Modifier = Modifier,
    state: BatteryUiState,
    isUnrestricted: Boolean,
    onToggleMonitoring: (Boolean) -> Unit,
    onThresholdChanged: (Int) -> Unit,
    onTestAlarm: () -> Unit,
    onStopAlarm: () -> Unit,
    onOpenBatterySettings: () -> Unit
) {
    var sliderValue by remember(state.threshold) { mutableStateOf(state.threshold.toFloat()) }
    val statusText = when {
        state.isRinging -> "ALARM RINGING — UNPLUG CHARGER!"
        state.isFull -> "Full Charge"
        state.isCharging -> "Charging"
        else -> "Discharging"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = "BatteryGuard",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (state.isRinging) Color(0xFFFFE5E5) else Color(0xFFEEF3FA)
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 26.dp, horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = if (state.percent >= 0) "${state.percent}%" else "--%",
                    fontSize = 56.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (state.isRinging) Color(0xFFB71C1C) else Color(0xFF1A237E)
                )
                Text(
                    text = statusText,
                    fontSize = 15.sp,
                    color = if (state.isRinging) Color(0xFFB71C1C) else Color(0xFF455A64),
                    textAlign = TextAlign.Center
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "Enable BatteryGuard", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text(
                        text = if (state.isMonitoring) "Running in background" else "Off — tap to start",
                        fontSize = 13.sp,
                        color = Color(0xFF607D8B)
                    )
                }
                Switch(
                    checked = state.isMonitoring,
                    onCheckedChange = onToggleMonitoring
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Ring Alarm At: ${sliderValue.roundToInt()}% (or Full)",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                Slider(
                    value = sliderValue,
                    onValueChange = { sliderValue = it },
                    onValueChangeFinished = { onThresholdChanged(sliderValue.roundToInt()) },
                    valueRange = 50f..100f
                )
                Text(
                    text = "Tip: lower this below your current charge while plugged in to test the real trigger.",
                    fontSize = 12.sp,
                    color = Color(0xFF607D8B)
                )
            }
        }

        if (state.isRinging) {
            Button(
                onClick = onStopAlarm,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828))
            ) {
                Text(text = "Stop Alarm", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        } else {
            OutlinedButton(
                onClick = onTestAlarm,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Text(text = "Test Alarm Sound", fontSize = 15.sp)
            }
        }

        OutlinedButton(
            onClick = onOpenBatterySettings,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = if (isUnrestricted) {
                    "Battery Optimization: Unrestricted ✓"
                } else {
                    "Allow Unrestricted Background Run"
                },
                fontSize = 14.sp
            )
        }
    }
}
