package com.example.minesanalyzer

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

class MainActivity : ComponentActivity() {

    private var keepAppVisibleForMockTest = false

    private val projectionManager by lazy {
        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_START_WITH_PROJECTION
                putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            if (!keepAppVisibleForMockTest) {
                moveTaskToBack(true)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        handleIncomingIntent(intent)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF0D1117)
                ) {
                    PermissionDashboard(
                        onRequestScreenCapture = { launchMediaProjectionPrompt() },
                        onLaunchOverlayOnly = { startOverlayServiceIdle() },
                        onStopOverlay = { stopOverlayService() },
                        onMockBoardVisibilityChanged = { visible ->
                            keepAppVisibleForMockTest = visible
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == ACTION_REQUEST_PROJECTION_FROM_SERVICE) {
            launchMediaProjectionPrompt()
        }
    }

    private fun launchMediaProjectionPrompt() {
        if (!Settings.canDrawOverlays(this)) return
        screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun startOverlayServiceIdle() {
        if (!Settings.canDrawOverlays(this)) return
        val serviceIntent = Intent(this, OverlayService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun stopOverlayService() {
        val serviceIntent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_STOP_SERVICE
        }
        startService(serviceIntent)
    }

    @Composable
    private fun PermissionDashboard(
        onRequestScreenCapture: () -> Unit,
        onLaunchOverlayOnly: () -> Unit,
        onStopOverlay: () -> Unit,
        onMockBoardVisibilityChanged: (Boolean) -> Unit
    ) {
        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current

        var hasOverlayPermission by remember {
            mutableStateOf(Settings.canDrawOverlays(context))
        }
        var hasNotificationPermission by remember {
            mutableStateOf(checkNotificationPermission(context))
        }
        var showMockBoard by remember { mutableStateOf(false) }

        val notificationLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            hasNotificationPermission = granted
        }

        val overlaySettingsLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) {
            hasOverlayPermission = Settings.canDrawOverlays(context)
        }

        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    hasOverlayPermission = Settings.canDrawOverlays(context)
                    hasNotificationPermission = checkNotificationPermission(context)
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "Mines 5×5 CV Tracker",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
            Text(
                text = "Grant permissions, align the 5×5 grid over your game (or the test board below), tap Lock, then tap Monitor.",
                fontSize = 13.sp,
                color = Color(0xFF9CA3AF)
            )

            PermissionCard(
                title = "1. Display Over Other Apps",
                description = "Required to render the floating 5×5 calibration grid and heatmap.",
                isGranted = hasOverlayPermission,
                buttonLabel = "Grant Overlay",
                onClick = {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    )
                    overlaySettingsLauncher.launch(intent)
                }
            )

            PermissionCard(
                title = "2. Foreground Service Notification",
                description = "Required on Android 13+ to keep screen capture active.",
                isGranted = hasNotificationPermission,
                buttonLabel = "Allow Notifications",
                onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            )

            Button(
                onClick = onLaunchOverlayOnly,
                enabled = hasOverlayPermission && hasNotificationPermission,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3949AB))
            ) {
                Text("Launch Alignment Overlay")
            }

            Button(
                onClick = onRequestScreenCapture,
                enabled = hasOverlayPermission && hasNotificationPermission,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00897B))
            ) {
                Text("Grant Screen Capture & Start Monitoring")
            }

            OutlinedButton(
                onClick = onStopOverlay,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
            ) {
                Text("Stop Overlay Service", color = Color(0xFFFF5252))
            }

            OutlinedButton(
                onClick = {
                    val next = !showMockBoard
                    showMockBoard = next
                    onMockBoardVisibilityChanged(next)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
            ) {
                Text(
                    text = if (showMockBoard) "Hide Built-In Mock 5×5 Board" else "Show Built-In Mock 5×5 Test Board",
                    color = Color(0xFFFFD54F)
                )
            }

            if (showMockBoard) {
                MockMinesBoard()
            }
        }
    }

    @Composable
    private fun MockMinesBoard() {
        var boardStates by remember { mutableStateOf(List(25) { 0 }) }

        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Mock 5×5 Test Board (Tap tiles: Blue → Gold → Red)",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(10.dp))

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (row in 0 until 5) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            for (col in 0 until 5) {
                                val index = row * 5 + col
                                val state = boardStates[index]
                                val tileColor = when (state) {
                                    1 -> Color(0xFFFFC107)
                                    2 -> Color(0xFFE53935)
                                    else -> Color(0xFF1565C0)
                                }
                                val label = when (state) {
                                    1 -> "SAFE"
                                    2 -> "MINE"
                                    else -> ""
                                }

                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .aspectRatio(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(tileColor)
                                        .clickable {
                                            val next = (state + 1) % 3
                                            boardStates = boardStates.toMutableList().also {
                                                it[index] = next
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = label,
                                        color = if (state == 1) Color.Black else Color.White,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = { boardStates = List(25) { 0 } },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Reset Mock Board (New Round)")
                }
            }
        }
    }

    @Composable
    private fun PermissionCard(
        title: String,
        description: String,
        isGranted: Boolean,
        buttonLabel: String,
        onClick: () -> Unit
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = title,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = description,
                        color = Color(0xFF9CA3AF),
                        fontSize = 12.sp
                    )
                }

                if (isGranted) {
                    Text(
                        text = "GRANTED",
                        color = Color(0xFF00E676),
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                } else {
                    Button(onClick = onClick) {
                        Text(buttonLabel, fontSize = 12.sp)
                    }
                }
            }
        }
    }

    private fun checkNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    companion object {
        const val ACTION_REQUEST_PROJECTION_FROM_SERVICE =
            "com.example.minesanalyzer.REQUEST_PROJECTION_FROM_SERVICE"
    }
}
