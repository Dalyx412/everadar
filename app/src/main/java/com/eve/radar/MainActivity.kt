package com.eve.radar

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.speech.tts.TextToSpeech
import java.util.Locale
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import android.annotation.SuppressLint

@SuppressLint("InvalidFragmentVersionForActivityResult")
class MainActivity : ComponentActivity() {

    private var hasCameraPermission by mutableStateOf(false)

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted: Boolean ->
            hasCameraPermission = isGranted
            if (!isGranted) {
                Toast.makeText(this, "需要相机权限才能运行", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        checkCameraPermission()

        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (hasCameraPermission) {
                        EveRadarScreen()
                    } else {
                        Box(contentAlignment = Alignment.Center) {
                            Text("等待相机权限...")
                        }
                    }
                }
            }
        }
    }

    private fun checkCameraPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            hasCameraPermission = true
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }
}

@Composable
fun EveRadarScreen() {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    
    val sharedPref = remember { context.getSharedPreferences("EveRadarPrefs", Context.MODE_PRIVATE) }
    var alertSystemName by remember { mutableStateOf(sharedPref.getString("systemName", "") ?: "") }
    var showSystemDialog by remember { mutableStateOf(false) }
    
    val tts = remember(context) {
        var ttsInstance: TextToSpeech? = null
        ttsInstance = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsInstance?.language = Locale.CHINESE
            }
        }
        ttsInstance
    }
    DisposableEffect(tts) {
        onDispose {
            tts?.stop()
            tts?.shutdown()
        }
    }
    
    var isAlarmActive by remember { mutableStateOf(false) }
    var isAcknowledged by remember { mutableStateOf(false) }
    var isMonitoring by remember { mutableStateOf(false) }
    
    // State variables for tracking counts
    var currentTotalCount by remember { mutableStateOf(0) }
    var currentEnemyCount by remember { mutableStateOf(0) }
    var currentFriendlyCount by remember { mutableStateOf(0) }
    var currentNeutralCount by remember { mutableStateOf(0) }
    var consecutiveAlarms by remember { mutableStateOf(0) }
    var heartbeat by remember { mutableStateOf(false) }
    
    // Object tracking the Center coordinates of the crop rect (0.0~1.0 ratio)
    var cropCenterXRatio by remember { mutableStateOf(0.5f) }
    var cropCenterYRatio by remember { mutableStateOf(0.65f) }
    
    // V10 Drag and Pinch to Zoom tracking the Width/Height of the crop rect
    var cropWidthRatio by remember { mutableStateOf(0.8f) }
    var cropHeightRatio by remember { mutableStateOf(0.6f) }
    
    // V7 Manual Focus and Hardware Zoom Sliders
    var focusDistance by remember { mutableStateOf(5f) }
    var zoomRatio by remember { mutableStateOf(1f) }
    
    // Alarm flash animation
    val infiniteTransition = rememberInfiniteTransition(label = "alarm")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.2f,
        animationSpec = infiniteRepeatable(
            animation = tween(500, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ), label = "alpha"
    )

    // Image Analyzer Instance ( V10 Dynamic Transform Hard Crop + OCR )
    val analyzer = remember {
        EveAnalyzer { totalLocalCount, enemyCount, friendlyCount, neutralCount ->
            currentTotalCount = totalLocalCount
            currentEnemyCount = enemyCount
            currentFriendlyCount = friendlyCount
            currentNeutralCount = neutralCount
            heartbeat = !heartbeat
            
            // Trigger Logic: 00地区默认自己1个中立，如果中立 >1 或者发现敌人，则触发警报。友军(蓝/绿/紫)完全安全，绝不会触发警报。
            val triggerCondition = (enemyCount > 0) || (neutralCount > 1)
            
            // Debounce counter updates
            if (triggerCondition) {
                consecutiveAlarms++
            } else {
                consecutiveAlarms = 0
                // 安全后自动重置确认状态，以便下次继续报警
                isAcknowledged = false
            }
            
            // Need 3 consecutive frames of alarm condition to actually fire the alarm
            val shouldAlarm = consecutiveAlarms >= 3 && !isAcknowledged
            
            if (shouldAlarm && !isAlarmActive) {
                isAlarmActive = true
                try {
                    val alertText = if (alertSystemName.isNotEmpty()) "$alertSystemName 有红或者进人" else "本地有红"
                    tts?.speak(alertText, TextToSpeech.QUEUE_FLUSH, null, "Alarm")
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            } else if (!shouldAlarm && isAlarmActive) {
                isAlarmActive = false
                if (consecutiveAlarms == 0) {
                    tts?.stop()
                }
            }
        }
    }
    
    LaunchedEffect(isMonitoring) {
        analyzer.isMonitoring = isMonitoring
        if (!isMonitoring) {
            // 当点击暂停监控时，自动重置所有视觉和报警状态
            isAlarmActive = false
            isAcknowledged = false
            consecutiveAlarms = 0
            currentTotalCount = 0
            currentEnemyCount = 0
            currentFriendlyCount = 0
            currentNeutralCount = 0
            if (isAlarmActive) {
                tts?.stop()
            }
        }
    }
    
    // Pass updated crop ratios and sizes to the analyzer
    LaunchedEffect(cropCenterXRatio, cropCenterYRatio, cropWidthRatio, cropHeightRatio) {
        analyzer.cropCenterXRatio = cropCenterXRatio
        analyzer.cropCenterYRatio = cropCenterYRatio
        analyzer.cropWidthRatio = cropWidthRatio
        analyzer.cropHeightRatio = cropHeightRatio
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // V7: Pass zoomRatio to CameraPreview
        CameraPreview(analyzer = analyzer, focusDistance = focusDistance, zoomRatio = zoomRatio)
        
        // Drawing transparent overlay and V10 transformable scanning reticle
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        // Calculate how much ratio moved regarding whole screen size
                        val ratioDx = pan.x.div(size.width.toFloat())
                        val ratioDy = pan.y.div(size.height.toFloat())
                        
                        // Limit the center so the crop box doesn't go off screen heavily
                        cropCenterXRatio = cropCenterXRatio.plus(ratioDx).coerceIn(0.2f, 0.8f)
                        cropCenterYRatio = cropCenterYRatio.plus(ratioDy).coerceIn(0.2f, 0.8f)
                        
                        // Apply Pinch Zoom to the width/height sizes
                        val currentW: Float = cropWidthRatio
                        val currentH: Float = cropHeightRatio
                        val z: Float = zoom
                        cropWidthRatio = (currentW * z).coerceIn(0.3f, 1.0f)
                        cropHeightRatio = (currentH * z).coerceIn(0.2f, 1.0f)
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val canvasWidth = size.width
                val canvasHeight = size.height
                
                // V10 Dynamic Proportions
                val scanWidth = canvasWidth.times(cropWidthRatio)
                val scanHeight = canvasHeight.times(cropHeightRatio)
                
                // Map the theoretical center ratio to actual pixel left/top offsets
                val centerX = canvasWidth * cropCenterXRatio
                val centerY = canvasHeight * cropCenterYRatio
                
                val left = centerX - (scanWidth / 2f)
                val top = centerY - (scanHeight / 2f)

                drawRect(color = Color(0x99000000))

                drawContext.canvas.nativeCanvas.apply {
                    save()
                    clipRect(left, top, left + scanWidth, top + scanHeight, android.graphics.Region.Op.DIFFERENCE)
                    drawColor(android.graphics.Color.parseColor("#99000000"))
                    restore()
                }

                val borderColor = if (!isMonitoring) Color.Gray else if (isAlarmActive) Color.Red else if (isAcknowledged) Color.Yellow else Color.Green
                drawRect(
                    color = borderColor.copy(alpha = if (isAlarmActive) alpha else 1f),
                    topLeft = Offset(left, top),
                    size = Size(scanWidth, scanHeight),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 4f)
                )
            }
        }
        
        // ================= Top UI: Monitoring Toggle and Export =================
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Button(
                onClick = { isMonitoring = !isMonitoring },
                colors = ButtonDefaults.buttonColors(containerColor = if (isMonitoring) Color.DarkGray else Color(0xFF007BFF))
            ) {
                Text(if (isMonitoring) "⏸ 暂停监控" else "▶ 开始预警监控", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }

            var menuExpanded by remember { mutableStateOf(false) }
            Box {
                Button(onClick = { menuExpanded = true }) {
                    Text("⚙️ 菜单")
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("🌍 设置预警星系") },
                        onClick = {
                            menuExpanded = false
                            showSystemDialog = true
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("📁 导出日志文件") },
                        onClick = {
                            menuExpanded = false
                            coroutineScope.launch(Dispatchers.IO) {
                                val path = analyzer.exportDebugData(context)
                                withContext(Dispatchers.Main) {
                                    if (path != null) {
                                        Toast.makeText(context, "裁切后小图已导出!\n$path", Toast.LENGTH_LONG).show()
                                    } else {
                                        Toast.makeText(context, "导出失败", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                    )
                }
            }
        }
        
        if (showSystemDialog) {
            var tempSystemName by remember { mutableStateOf(alertSystemName) }
            AlertDialog(
                onDismissRequest = { showSystemDialog = false },
                title = { Text("设置预警星系") },
                text = {
                    OutlinedTextField(
                        value = tempSystemName,
                        onValueChange = { tempSystemName = it },
                        label = { Text("输入星系名称 (如 '吉他')") }
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        alertSystemName = tempSystemName
                        sharedPref.edit().putString("systemName", tempSystemName).apply()
                        showSystemDialog = false
                    }) { Text("保存") }
                },
                dismissButton = {
                    Button(onClick = { showSystemDialog = false }) { Text("取消") }
                }
            )
        }
        
        // Bottom Control UI (V10 Optical, Drag & Transform Feedback)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 32.dp, start = 32.dp, end = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val statusStr = if (!isMonitoring) "⏸ 暂停" else if (isAcknowledged) "🟡 危险确认 (雷达静默)" else if (isAlarmActive) "🔴 发生异常：警报触发" else "预警值守中... " + if (heartbeat) "●" else "○"
            val detailsStr = "总人数: $currentTotalCount | 友军: $currentFriendlyCount\n红名: $currentEnemyCount | 白名/中立: $currentNeutralCount"
            
            Text(
                text = "$statusStr\n$detailsStr",
                color = if (!isMonitoring) Color.LightGray else if (isAlarmActive) Color.Red.copy(alpha = alpha) else if(isAcknowledged) Color.Yellow else Color.Green,
                fontSize = if (isAlarmActive) 22.sp else 18.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = 16.dp)
            )
            
            if (isAlarmActive || isAcknowledged) {
                Button(
                    onClick = {
                        isAcknowledged = true
                        isAlarmActive = false
                        tts?.stop()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.Red),
                    modifier = Modifier.fillMaxWidth().height(64.dp)
                ) {
                    Text("解除警报 (等待降级)", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "焦距锁定:", color = Color.White, fontSize = 12.sp, modifier = Modifier.weight(0.2f))
                    androidx.compose.material3.Slider(
                        value = focusDistance,
                        onValueChange = { focusDistance = it },
                        valueRange = 0f..10f,
                        modifier = Modifier.weight(0.8f)
                    )
                }

                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "物理变焦 ${String.format("%.1fx", zoomRatio)}:", color = Color.White, fontSize = 12.sp, modifier = Modifier.weight(0.2f))
                    androidx.compose.material3.Slider(
                        value = zoomRatio,
                        onValueChange = { zoomRatio = it },
                        valueRange = 1f..5f,
                        modifier = Modifier.weight(0.8f)
                    )
                }
            }
        }
    }
}
