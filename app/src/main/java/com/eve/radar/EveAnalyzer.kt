package com.eve.radar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections

class EveAnalyzer(
    private val onResult: (Int, Int, Int, Int) -> Unit
) : ImageAnalysis.Analyzer {

    var isMonitoring = false
    
    // V9 Dynamic Cropping Proportions (0.0f - 1.0f)
    var cropCenterXRatio = 0.5f
    var cropCenterYRatio = 0.65f
    var cropWidthRatio = 0.8f
    var cropHeightRatio = 0.6f
    
    private var lastAnalyzedTime = 0L
    private val analysisInterval = 500L 

    // V12 Replace Latin with Sino-Matrix OCR Model
    private val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())

    // V9 Regex: 名字行必须包含至少一个英文字母或者一个属于中文字符集的字，否则（纯数字角标）剔除。
    private val validNameRegex = Regex("[a-zA-Z\\u4e00-\\u9fa5]")

    data class DebugFrame(
        val jpegBytes: ByteArray,
        val log: String,
        val timestamp: Long
    )
    
    private val debugBuffer = Collections.synchronizedList(ArrayList<DebugFrame>())

    @androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        if (!isMonitoring) {
            imageProxy.close()
            return
        }

        val currentTime = System.currentTimeMillis()
        if (currentTime - lastAnalyzedTime < analysisInterval) {
            imageProxy.close()
            return
        }
        lastAnalyzedTime = currentTime

        val mediaImage = imageProxy.image
        if (mediaImage != null) {
            try {
                // ImageProxy 原始图
                val fullBitmap = imageProxy.toBitmap()
                val fw = fullBitmap.width
                val fh = fullBitmap.height
                
                // --- V9 核心：动态绝对画面裁切 (Dynamic Hard Crop) ---
                val cropWidth = (fw * cropWidthRatio).toInt()
                val cropHeight = (fh * cropHeightRatio).toInt()
                // 由中心点推算回左上角的起始点，并加入防越界限制
                val rawCropX = (fw * cropCenterXRatio).toInt() - (cropWidth / 2)
                val rawCropY = (fh * cropCenterYRatio).toInt() - (cropHeight / 2)
                val cropX = rawCropX.coerceIn(0, fw - cropWidth)
                val cropY = rawCropY.coerceIn(0, fh - cropHeight)
                
                // 完全物理裁切，只留下 UI 框内的部分，拒绝一切外界特效光
                val croppedBitmap = Bitmap.createBitmap(fullBitmap, cropX, cropY, cropWidth, cropHeight)
                
                // 【V11 防泄漏】原图不再需要，立刻手动丢弃，防止挤爆内存
                fullBitmap.recycle()
                
                // 送入 OCR 的微距子图
                val image = InputImage.fromBitmap(croppedBitmap, imageProxy.imageInfo.rotationDegrees)

                recognizer.process(image)
                    .addOnSuccessListener { visionText ->
                        var totalCount = 0
                        var finalEnemyCount = 0
                        var finalFriendlyCount = 0
                        var finalNeutralCount = 0
                        val frameLogBuilder = StringBuilder()

                        for (block in visionText.textBlocks) {
                            for (line in block.lines) {
                                val boundingBox = line.boundingBox
                                
                                // V9 Regex Filter - 屏蔽只有数字的战损统计角标
                                val text = line.text.trim()
                                // V13: 黑名单屏蔽常见的本地 UI 关键词，防止中文引擎误认为玩家
                                if (text.contains("本地") || text.contains("Local") || text.contains("频道")) {
                                    frameLogBuilder.appendLine(" -> [IGNORED] UI Keyword:'${text}'")
                                    continue
                                }
                                
                                if (boundingBox == null || text.isEmpty() || !validNameRegex.containsMatchIn(text)) {
                                    frameLogBuilder.appendLine(" -> [IGNORED] Invalid Text:'${text}'")
                                    continue
                                }
                                
                                val roiHeight = boundingBox.height()
                                val roiWidth = (roiHeight * 1.5).toInt()
                                val leftPadding = roiHeight / 4
                                val roiLeft = maxOf(0, boundingBox.left - roiWidth - leftPadding)
                                val roiTop = maxOf(0, boundingBox.top)
                                val roiRight = minOf(croppedBitmap.width, boundingBox.left - leftPadding)
                                val roiBottom = minOf(croppedBitmap.height, boundingBox.bottom)

                                val safeRect = Rect(roiLeft, roiTop, roiRight, roiBottom)
                                
                                if (safeRect.width() > 2 && safeRect.height() > 2) {
                                    val (isEnemy, isFriendly, hasIcon) = checkRoiColors(croppedBitmap, safeRect)
                                    
                                    if (isEnemy) {
                                        finalEnemyCount++
                                        totalCount++
                                        frameLogBuilder.appendLine(" -> [ENEMY/RED] TEXT:'${text}' | ROI: $safeRect")
                                    } else if (isFriendly) {
                                        finalFriendlyCount++
                                        totalCount++
                                        frameLogBuilder.appendLine(" -> [FRIENDLY/BLUE] TEXT:'${text}' | ROI: $safeRect")
                                    } else if (hasIcon) {
                                        // V13: 只有探测到了 ROI 存在高亮像素(白等效或灰图标)，才认为是真正的中立
                                        finalNeutralCount++
                                        totalCount++
                                        frameLogBuilder.appendLine(" -> [NEUTRAL/GRAY] TRUE NEUTRAL TEXT:'${text}' | ROI: $safeRect")
                                    } else {
                                        // ROI 里全是极度黑暗的背景，说明左侧根本没有任何声望标志，这只是 UI 乱入的孤立文字（比如聊天记录）！
                                        frameLogBuilder.appendLine(" -> [IGNORED] (EMPTY ROI/NO ICON) TEXT:'${text}'")
                                    }
                                } else {
                                    // V13: 如果用户切割把图标都扔在框外了，不应该直接判它为中立，而是选择忽略，逼迫用户把选区拉大包含标签！
                                    frameLogBuilder.appendLine(" -> [IGNORED] (ROI Out Of Bounds) TEXT:'${text}'")
                                }
                            }
                        }

                        val logStr = "Total:$totalCount | E:$finalEnemyCount | F:$finalFriendlyCount | N:$finalNeutralCount\n$frameLogBuilder"
                        Log.d("EveRadarDebug", "Frame [$currentTime] | cropped: ${cropWidth}x${cropHeight} | $logStr")
                        
                        // ======= V7 Debug Buffer 保存绝对裁剪后的小图，方便查看去噪效果 =======
                        val out = ByteArrayOutputStream()
                        croppedBitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)
                        val jpegBytes = out.toByteArray()
                        
                        synchronized(debugBuffer) {
                            if (debugBuffer.size >= 50) {
                                debugBuffer.removeAt(0)
                            }
                            debugBuffer.add(DebugFrame(jpegBytes, logStr, currentTime))
                        }

                        onResult(totalCount, finalEnemyCount, finalFriendlyCount, finalNeutralCount)
                        
                    }
                    .addOnFailureListener { e ->
                        Log.e("EveRadarDebug", "OCR 分析错误: ${e.message}")
                    }
                    .addOnCompleteListener {
                        // 【V11 防泄漏】无论是跑出结果还是抛了异常中断，只要这帧结束立刻回收图片缓存，关闭相机通道
                        imageProxy.close()
                        croppedBitmap.recycle()
                    }
            } catch (e: Exception) {
               Log.e("EveRadarDebug", "V7 Crop Exception: ${e.message}")
               // 如果在这中途就崩溃了，必须保证 Proxy 关闭，这是保底防死锁
               imageProxy.close()
            }
        } else {
            imageProxy.close()
        }
    }

    private fun checkRoiColors(bitmap: Bitmap, roi: Rect): Triple<Boolean, Boolean, Boolean> {
        var enemyPixelsCount = 0
        var friendlyPixelsCount = 0
        var neutralPixelsCount = 0
        
        for (y in roi.top until roi.bottom step 2) {
            for (x in roi.left until roi.right step 2) {
                val pixel = bitmap.getPixel(x, y)
                val type = getPixelType(pixel)
                if (type == "ENEMY") enemyPixelsCount++
                else if (type == "FRIENDLY") friendlyPixelsCount++
                else if (type == "NEUTRAL") neutralPixelsCount++
            }
        }
        return Triple(enemyPixelsCount >= 5, friendlyPixelsCount >= 5, neutralPixelsCount >= 5)
    }

    private fun getPixelType(pixel: Int): String {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)

        val maxRGB = maxOf(r, g, b)
        if (maxRGB < 60) return "NONE"

        val hsv = FloatArray(3)
        Color.colorToHSV(pixel, hsv)
        val hue = hsv[0]
        val sat = hsv[1]
        val v = hsv[2]

        if (sat > 0.4f && v > 0.35f) {
            // 红(0/360), 橙(30), 黄(60), 粉红(330+) 作为敌对色
            if (hue <= 70f || hue >= 320f) return "ENEMY"
            // 绿(120), 青蓝(180), 蓝(240), 紫(300) 作为友方色
            if (hue > 70f && hue < 320f) return "FRIENDLY"
        } else if (maxRGB > 80) {
            // V13 修复：在暗色背景(RGB<60被屏蔽)之上，如果像素的饱和度很低但绝对亮度达到了 80 以上，将其视为中立的浅灰色/白色等效标！
            // 防止将无图标的纯黑区域误归类进入玩家列表
            return "NEUTRAL"
        }
        return "NONE"
    }
    
    fun exportDebugData(context: Context): String? {
        try {
            val dir = File(context.externalCacheDir, "EveRadarDebug_${System.currentTimeMillis()}")
            dir.mkdirs()
            val logFile = File(dir, "debug_log.txt")
            val logWriter = logFile.bufferedWriter()
            
            synchronized(debugBuffer) {
                debugBuffer.forEachIndexed { index, frame ->
                   val imgFile = File(dir, "frame_${index}_${frame.timestamp}.jpg")
                   imgFile.writeBytes(frame.jpegBytes)
                   logWriter.appendLine("=== Frame $index [${frame.timestamp}] ===")
                   logWriter.appendLine(frame.log)
                   logWriter.appendLine()
                }
            }
            logWriter.close()
            return dir.absolutePath
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }
    }
}
