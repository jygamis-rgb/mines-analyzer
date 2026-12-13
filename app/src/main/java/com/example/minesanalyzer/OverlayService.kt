package com.example.minesanalyzer

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var database: MinesDatabase
    private lateinit var roundDao: RoundDao
    private lateinit var gridAnalyzer: GridAnalyzer
    private lateinit var screenCaptureManager: ScreenCaptureManager

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var gridOverlayView: ComposeView? = null
    private var controlPanelView: ComposeView? = null
    private var gridLifecycleOwner: OverlayLifecycleOwner? = null
    private var panelLifecycleOwner: OverlayLifecycleOwner? = null

    private lateinit var gridParams: WindowManager.LayoutParams
    private lateinit var panelParams: WindowManager.LayoutParams

    private val isGridLocked = MutableStateFlow(false)
    private val isMonitoring = MutableStateFlow(false)
    private val selectedMineCount = MutableStateFlow(3)
    private val analysisState = MutableStateFlow(GridAnalysisState())
    private val cachedHistory = MutableStateFlow<List<RoundRecord>>(emptyList())

    private var pendingResultCode: Int = Activity.RESULT_CANCELED
    private var pendingResultData: Intent? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        database = MinesDatabase.getInstance(this)
        roundDao = database.roundDao()
        gridAnalyzer = GridAnalyzer()

        screenCaptureManager = ScreenCaptureManager(
            context = this,
            onCroppedFrame = { croppedBitmap ->
                serviceScope.launch(Dispatchers.Default) {
                    try {
                        val (newState, completedRound) = gridAnalyzer.analyzeFrame(
                            bitmap = croppedBitmap,
                            mineCount = selectedMineCount.value,
                            historicalRounds = cachedHistory.value
                        )
                        analysisState.value = newState
                        if (completedRound != null) {
                            launch(Dispatchers.IO) {
                                roundDao.insertRound(completedRound)
                            }
                        }
                    } finally {
                        croppedBitmap.recycle()
                    }
                }
            },
            onProjectionStopped = {
                serviceScope.launch {
                    isMonitoring.value = false
                    pendingResultCode = Activity.RESULT_CANCELED
                    pendingResultData = null
                    promoteForegroundNotification(withMediaProjection = false)
                }
            }
        )

        createNotificationChannel()
        promoteForegroundNotification(withMediaProjection = false)

        serviceScope.launch {
            roundDao.observeRecentRounds(limit = 500).collect { rounds ->
                cachedHistory.value = rounds
                analysisState.value = gridAnalyzer.recomputeStatsOnly(
                    mineCount = selectedMineCount.value,
                    historicalRounds = rounds
                )
            }
        }

        attachOverlayWindows()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_WITH_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    pendingResultCode = resultCode
                    pendingResultData = resultData
                    startMonitoringInternal()
                }
            }

            ACTION_STOP_SERVICE -> {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        screenCaptureManager.stopCapture()
        detachOverlayWindows()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun attachOverlayWindows() {
        val density = resources.displayMetrics.density
        val initialGridSizePx = (280 * density).roundToInt()

        gridParams = WindowManager.LayoutParams(
            initialGridSizePx,
            initialGridSizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (40 * density).roundToInt()
            y = (180 * density).roundToInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        panelParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (24 * density).roundToInt()
            y = (48 * density).roundToInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val gridOwner = OverlayLifecycleOwner().also { it.moveToResumed() }
        gridLifecycleOwner = gridOwner
        val gridView = ComposeView(this).apply {
            gridOwner.attachToView(this)
            setContent {
                MaterialTheme {
                    AlignmentGridOverlay()
                }
            }
        }
        gridOverlayView = gridView
        windowManager.addView(gridView, gridParams)

        val panelOwner = OverlayLifecycleOwner().also { it.moveToResumed() }
        panelLifecycleOwner = panelOwner
        val panelView = ComposeView(this).apply {
            panelOwner.attachToView(this)
            setContent {
                MaterialTheme {
                    FloatingControlPanel()
                }
            }
        }
        controlPanelView = panelView
        windowManager.addView(panelView, panelParams)
    }

    private fun detachOverlayWindows() {
        gridOverlayView?.let {
            windowManager.removeViewImmediate(it)
        }
        controlPanelView?.let {
            windowManager.removeViewImmediate(it)
        }
        gridLifecycleOwner?.moveToDestroyed()
        panelLifecycleOwner?.moveToDestroyed()
        gridOverlayView = null
        controlPanelView = null
        gridLifecycleOwner = null
        panelLifecycleOwner = null
    }

    private fun toggleGridLock() {
        val newLocked = !isGridLocked.value
        isGridLocked.value = newLocked

        gridParams.flags = if (newLocked) {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        gridOverlayView?.let { windowManager.updateViewLayout(it, gridParams) }
    }

    private fun toggleMonitoring() {
        if (isMonitoring.value) {
            screenCaptureManager.stopCapture()
            isMonitoring.value = false
            promoteForegroundNotification(withMediaProjection = false)
        } else {
            startMonitoringInternal()
        }
    }

    private fun startMonitoringInternal() {
        val data = pendingResultData
        if (pendingResultCode != Activity.RESULT_OK || data == null) {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                action = MainActivity.ACTION_REQUEST_PROJECTION_FROM_SERVICE
            }
            startActivity(intent)
            return
        }

        promoteForegroundNotification(withMediaProjection = true)

        val started = screenCaptureManager.startCapture(pendingResultCode, data)
        if (started) {
            isMonitoring.value = true
            pendingResultCode = Activity.RESULT_CANCELED
            pendingResultData = null
        } else {
            isMonitoring.value = false
            promoteForegroundNotification(withMediaProjection = false)
        }
    }

    private fun updateMineCount(delta: Int) {
        val updated = (selectedMineCount.value + delta).coerceIn(1, 24)
        selectedMineCount.value = updated
        analysisState.value = gridAnalyzer.recomputeStatsOnly(
            mineCount = updated,
            historicalRounds = cachedHistory.value
        )
    }

    private fun resetSessionData() {
        gridAnalyzer.resetSessionState()
        serviceScope.launch(Dispatchers.IO) {
            roundDao.deleteAllRounds()
        }
    }

    @Composable
    private fun AlignmentGridOverlay() {
        val locked by isGridLocked.collectAsState()
        val state by analysisState.collectAsState()
        val density = resources.displayMetrics.density
        val minGridPx = (160 * density).roundToInt()
        val maxGridPx = (520 * density).roundToInt()

        Box(
            modifier = Modifier
                .fillMaxSize()
                .border(
                    width = if (locked) 1.5.dp else 2.dp,
                    color = if (locked) Color(0xFF00E676).copy(alpha = 0.65f) else Color(0xFFFFD54F),
                    shape = RoundedCornerShape(6.dp)
                )
                .background(
                    if (locked) Color.Transparent else Color.Black.copy(alpha = 0.14f)
                )
                .onGloballyPositioned { coordinates ->
                    val rootView = gridOverlayView ?: return@onGloballyPositioned
                    val loc = IntArray(2)
                    rootView.getLocationOnScreen(loc)
                    val bounds = coordinates.boundsInWindow()
                    val screenRect = Rect(
                        (loc[0] + bounds.left).roundToInt(),
                        (loc[1] + bounds.top).roundToInt(),
                        (loc[0] + bounds.right).roundToInt(),
                        (loc[1] + bounds.bottom).roundToInt()
                    )
                    screenCaptureManager.updateCropRect(screenRect)
                }
                .then(
                    if (!locked) {
                        Modifier.pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                gridParams.x += dragAmount.x.roundToInt()
                                gridParams.y += dragAmount.y.roundToInt()
                                gridOverlayView?.let {
                                    windowManager.updateViewLayout(it, gridParams)
                                }
                            }
                        }
                    } else {
                        Modifier
                    }
                )
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                for (row in 0 until 5) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        for (col in 0 until 5) {
                            val index = row * 5 + col
                            val tileState = state.tileStates[index]
                            val probPct = (state.tileMineProbabilities[index] * 100.0)
                            val isColdest = index in state.coldestTileIndices

                            val borderColor = when {
                                tileState == GridAnalysisState.TILE_MINE -> Color(0xFFFF1744)
                                tileState == GridAnalysisState.TILE_SAFE -> Color(0xFFFFC107)
                                isColdest -> Color(0xFF00E5FF)
                                else -> Color.White.copy(alpha = 0.30f)
                            }
                            val borderWidth = if (isColdest || tileState != 0) 2.dp else 0.75.dp

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .padding(1.5.dp)
                                    .border(
                                        border = BorderStroke(borderWidth, borderColor),
                                        shape = RoundedCornerShape(4.dp)
                                    )
                            ) {
                                Text(
                                    text = "${probPct.roundToInt()}%",
                                    color = if (isColdest) Color(0xFF00E5FF) else Color.White,
                                    fontSize = 8.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .background(
                                            Color.Black.copy(alpha = 0.55f),
                                            RoundedCornerShape(bottomEnd = 4.dp)
                                        )
                                        .padding(horizontal = 3.dp, vertical = 1.dp)
                                )

                                if (isColdest && tileState == GridAnalysisState.TILE_UNOPENED) {
                                    Text(
                                        text = "COLD",
                                        color = Color.Black,
                                        fontSize = 7.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .background(
                                                Color(0xFF00E5FF),
                                                RoundedCornerShape(topStart = 4.dp)
                                            )
                                            .padding(horizontal = 3.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (!locked) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(28.dp)
                        .background(Color(0xFFFFD54F), RoundedCornerShape(topStart = 8.dp))
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                val delta = ((dragAmount.x + dragAmount.y) / 2f).roundToInt()
                                val newW = (gridParams.width + delta).coerceIn(minGridPx, maxGridPx)
                                val newH = (gridParams.height + delta).coerceIn(minGridPx, maxGridPx)
                                gridParams.width = newW
                                gridParams.height = newH
                                gridOverlayView?.let {
                                    windowManager.updateViewLayout(it, gridParams)
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("↘", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                }
            }
        }
    }

    @Composable
    private fun FloatingControlPanel() {
        val locked by isGridLocked.collectAsState()
        val monitoring by isMonitoring.collectAsState()
        val mines by selectedMineCount.collectAsState()
        val state by analysisState.collectAsState()

        Surface(
            color = Color(0xEE121826),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, Color(0xFF2E3B55)),
            shadowElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .width(270.dp)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                panelParams.x += dragAmount.x.roundToInt()
                                panelParams.y += dragAmount.y.roundToInt()
                                controlPanelView?.let {
                                    windowManager.updateViewLayout(it, panelParams)
                                }
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.DragIndicator,
                            contentDescription = "Drag HUD",
                            tint = Color(0xFF90A4AE),
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Safe Odds: ${"%.1f".format(state.hypergeometricSafeProb * 100.0)}%",
                            color = Color(0xFF00E676),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    IconButton(
                        onClick = { stopSelf() },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close Overlay",
                            tint = Color(0xFFFF5252),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Safe: ${state.revealedSafeCount}/${25 - mines}",
                        color = Color(0xFFB0BEC5),
                        fontSize = 11.sp
                    )
                    Text(
                        text = "Rounds (N): ${state.totalLoggedRounds}",
                        color = Color(0xFFB0BEC5),
                        fontSize = 11.sp
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1D263B), RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Mines (M): $mines",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { updateMineCount(-1) },
                            modifier = Modifier
                                .size(26.dp)
                                .background(Color(0xFF2E3B55), CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Remove,
                                contentDescription = "Decrease Mines",
                                tint = Color.White,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        IconButton(
                            onClick = { updateMineCount(+1) },
                            modifier = Modifier
                                .size(26.dp)
                                .background(Color(0xFF2E3B55), CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Increase Mines",
                                tint = Color.White,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Button(
                        onClick = { toggleGridLock() },
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (locked) Color(0xFFFFA000) else Color(0xFF3949AB)
                        )
                    ) {
                        Icon(
                            imageVector = if (locked) Icons.Default.Lock else Icons.Default.LockOpen,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (locked) "Unlock" else "Lock", fontSize = 11.sp)
                    }

                    Button(
                        onClick = { toggleMonitoring() },
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (monitoring) Color(0xFFD32F2F) else Color(0xFF00897B)
                        )
                    ) {
                        Icon(
                            imageVector = if (monitoring) Icons.Default.Stop else Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (monitoring) "Stop" else "Monitor", fontSize = 11.sp)
                    }
                }

                Button(
                    onClick = { resetSessionData() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(32.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF37474F))
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Reset Session Data", fontSize = 11.sp)
                }
            }
        }
    }

    private fun promoteForegroundNotification(withMediaProjection: Boolean) {
        val notification = buildNotification(withMediaProjection)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (withMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (withMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    private fun buildNotification(isCapturing: Boolean): Notification {
        val text = if (isCapturing) {
            "Monitoring 5x5 grid at 2 FPS"
        } else {
            "Alignment overlay active (idle)"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Mines Probability Tracker")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Mines Overlay Service",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private class OverlayLifecycleOwner :
        LifecycleOwner,
        SavedStateRegistryOwner,
        ViewModelStoreOwner {

        private val lifecycleRegistry = LifecycleRegistry(this)
        private val savedStateController = SavedStateRegistryController.create(this)
        private val store = ViewModelStore()

        override val lifecycle: Lifecycle
            get() = lifecycleRegistry

        override val savedStateRegistry: SavedStateRegistry
            get() = savedStateController.savedStateRegistry

        override val viewModelStore: ViewModelStore
            get() = store

        fun attachToView(view: ComposeView) {
            view.setViewTreeLifecycleOwner(this)
            view.setViewTreeSavedStateRegistryOwner(this)
            view.setViewTreeViewModelStoreOwner(this)
        }

        fun moveToResumed() {
            savedStateController.performRestore(Bundle())
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        fun moveToDestroyed() {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            store.clear()
        }
    }

    companion object {
        const val ACTION_START_WITH_PROJECTION = "com.example.minesanalyzer.START_WITH_PROJECTION"
        const val ACTION_STOP_SERVICE = "com.example.minesanalyzer.STOP_SERVICE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "mines_overlay_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
