package dev.ondevice.gemma.app

import android.app.Application
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import dev.ondevice.gemma.app.data.AgentSettings
import dev.ondevice.gemma.app.data.LocalModelCatalog
import dev.ondevice.gemma.app.runtime.LocalModelRuntime
import dev.ondevice.gemma.app.ui.ChatViewModel
import dev.ondevice.gemma.llm.GenOptions
import dev.ondevice.gemma.llm.NativeLlama
import dev.ondevice.gemma.phone.*
import dev.ondevice.gemma.prompts.ChatMlFormat
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileOutputStream

/**
 * Real on-device MiniCPM-V benchmark & smoke test (text chat + multimodal vision + offline operate planner).
 * Requires MiniCPM-V GGUF + mmproj in app external files/models directory.
 */
class LocalMiniCpmSmokeInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        Thread {
            val output = Bundle()
            var stage = "init"
            try {
                val app = targetContext.applicationContext as Application

                stage = "discover"
                check(NativeLlama.isAvailable()) { "NativeLlama libllama.so not loaded" }
                val settings = AgentSettings(targetContext)
                val hw = LocalModelCatalog.detectHardware(targetContext, settings.modelsDir())
                val rec = LocalModelCatalog.recommend(hw)
                output.putString("hardware", "${hw.deviceName} (${hw.ramTierGb}GB RAM, ${hw.socName})")
                output.putString("recommended", rec.id)

                val localConfig = settings.discoverLocalModel()
                check(localConfig.modelPath.isNotBlank() && File(localConfig.modelPath).isFile) {
                    "Local GGUF model not found in ${AgentSettings(targetContext).modelsDir()}"
                }
                val hasMmproj = localConfig.mmprojPath.isNotBlank() && File(localConfig.mmprojPath).isFile
                output.putString("model", File(localConfig.modelPath).name)
                output.putString("mmproj", if (hasMmproj) File(localConfig.mmprojPath).name else "NONE")

                runBlocking {
                    withTimeout(180_000) {
                        var vm: ChatViewModel? = null
                        runOnMainSync {
                            vm = ChatViewModel(app)
                            vm!!.selectCloud(false)
                            vm!!.clear()
                        }
                        check(vm!!.localReady.value) { "ChatViewModel localReady=false" }
                        check(!hasMmproj || vm!!.localVisionReady.value) { "ChatViewModel localVisionReady=false" }

                        // 1. Offline Text Chat (includes cold model + mmproj load)
                        stage = "text_chat"
                        val t0 = SystemClock.elapsedRealtime()
                        var firstTokenMs = -1L
                        runOnMainSync { vm!!.send("用一句简短中文回答：12加34等于多少？") }
                        while (vm!!.busy.value) {
                            if (firstTokenMs < 0 && !vm!!.streamingFlow.value.isNullOrEmpty()) {
                                firstTokenMs = SystemClock.elapsedRealtime() - t0
                            }
                            delay(30)
                        }
                        val textElapsedMs = SystemClock.elapsedRealtime() - t0
                        val textReply = vm!!.messagesFlow.value.last().content
                        val textDetail = vm!!.messagesFlow.value.last().detail
                        output.putString("text_reply", textReply)
                        output.putString("text_detail", textDetail)
                        output.putLong("text_total_ms", textElapsedMs)
                        output.putLong("text_ttft_ms", firstTokenMs)
                        check(textReply.isNotBlank() && !textReply.startsWith("未完成：")) { "Text chat failed: $textReply" }

                        // 2. Offline Warm Text Turn (measures warm inference speed without model load)
                        stage = "warm_text_chat"
                        val tWarm = SystemClock.elapsedRealtime()
                        var warmTtft = -1L
                        runOnMainSync { vm!!.send("再把刚才的结果乘以2是多少？只回答数字。") }
                        while (vm!!.busy.value) {
                            if (warmTtft < 0 && !vm!!.streamingFlow.value.isNullOrEmpty()) {
                                warmTtft = SystemClock.elapsedRealtime() - tWarm
                            }
                            delay(30)
                        }
                        val warmElapsedMs = SystemClock.elapsedRealtime() - tWarm
                        val warmReply = vm!!.messagesFlow.value.last().content
                        output.putString("warm_reply", warmReply)
                        output.putLong("warm_total_ms", warmElapsedMs)
                        output.putLong("warm_ttft_ms", warmTtft)

                        // Clean up text chat test conversation
                        val convId = vm!!.conversationId.value
                        runOnMainSync { vm!!.clear() }
                        if (convId.isNotBlank()) vm!!.history.delete(convId)

                        // 3. Offline Multimodal Vision Q&A
                        if (hasMmproj) {
                            stage = "vision_chat"
                            val imgFile = createSyntheticTestImage(File(targetContext.cacheDir, "minicpm_test_vision.jpg"))
                            val tVis = SystemClock.elapsedRealtime()
                            var visTtft = -1L
                            runOnMainSync {
                                vm!!.send("这张图片里有什么文字和几何图形？请用一句中文回答。", imgFile.absolutePath)
                            }
                            while (vm!!.busy.value) {
                                if (visTtft < 0 && !vm!!.streamingFlow.value.isNullOrEmpty()) {
                                    visTtft = SystemClock.elapsedRealtime() - tVis
                                }
                                delay(30)
                            }
                            val visElapsedMs = SystemClock.elapsedRealtime() - tVis
                            val visReply = vm!!.messagesFlow.value.last().content
                            val visDetail = vm!!.messagesFlow.value.last().detail
                            output.putString("vision_reply", visReply)
                            output.putString("vision_detail", visDetail)
                            output.putLong("vision_total_ms", visElapsedMs)
                            output.putLong("vision_ttft_ms", visTtft)
                            check(visReply.isNotBlank() && !visReply.startsWith("未完成：")) { "Vision chat failed: $visReply" }

                            val visConvId = vm!!.conversationId.value
                            runOnMainSync { vm!!.clear() }
                            if (visConvId.isNotBlank()) vm!!.history.delete(visConvId)

                            // 4. Offline LocalPhonePlanner Operate Step (UI-tree fast mode + vision mode)
                            stage = "operate_planner_text"
                            val engine = LocalModelRuntime.acquire(localConfig)
                            val notesImg = createSyntheticNotesScreen(File(targetContext.cacheDir, "minicpm_test_notes.jpg"))
                            val screen = ScreenSnapshot(
                                id = "s1",
                                packageName = "com.miui.notes",
                                capturedAt = System.currentTimeMillis(),
                                fingerprint = "fp1",
                                nodes = listOf(
                                    ScreenNode(id = "n1", text = "笔记", bounds = "0,100,400,200"),
                                    ScreenNode(id = "n2", text = "新建笔记", description = "新建笔记", clickable = true, bounds = "900,2200,1100,2400"),
                                    ScreenNode(id = "n3", text = "搜索笔记", clickable = true, editable = true, bounds = "100,300,1000,420"),
                                ),
                                screenshotPath = notesImg.absolutePath,
                            )
                            val plannerInput = PlannerInput(
                                goal = "点击新建笔记",
                                allowedApps = mapOf("com.miui.notes" to "笔记"),
                                screen = screen,
                                steps = emptyList(),
                            )
                            val useEmptyThink = ChatMlFormat.modelUsesEmptyThink(localConfig.modelPath)
                            val textPlanner = LocalPhonePlanner(
                                complete = { prompt, images ->
                                    engine.streamVisionCompletion(
                                        prompt = prompt,
                                        imagePaths = images,
                                        options = GenOptions(temperature = 0.0f, topP = 0.9f, maxTokens = 160),
                                    )
                                },
                                useVision = false,
                                emptyThinkSuffix = useEmptyThink,
                            )
                            val tOpText = SystemClock.elapsedRealtime()
                            val textAction = textPlanner.next(plannerInput)
                            output.putString("operate_text_action", "${textAction.type}(node=${textAction.nodeId}, reason=${textAction.reason})")
                            output.putLong("operate_text_ms", SystemClock.elapsedRealtime() - tOpText)

                            stage = "operate_qq_prepare"
                            val qqInput = PlannerInput(
                                goal = "用QQ给Rytter发个你好",
                                allowedApps = mapOf("com.tencent.mobileqq" to "QQ", "com.miui.notes" to "笔记"),
                                screen = screen,
                                steps = emptyList(),
                            )
                            val tQq = SystemClock.elapsedRealtime()
                            val qqAction = textPlanner.next(qqInput)
                            output.putString("operate_qq_step1", "${qqAction.type}(pkg=${qqAction.packageName}, to=${qqAction.recipient}, body=${qqAction.text})")
                            output.putLong("operate_qq_ms", SystemClock.elapsedRealtime() - tQq)

                            notesImg.delete()
                            imgFile.delete()
                        }

                        val memInfo = Debug.MemoryInfo()
                        Debug.getMemoryInfo(memInfo)
                        output.putInt("pss_mb", memInfo.totalPss / 1024)
                        output.putString("backend", LocalModelRuntime.acquire(localConfig).activeBackend)
                    }
                }
                output.putString("result", "PASS")
                finish(0, output)
            } catch (t: Throwable) {
                output.putString("result", "FAIL at $stage: ${t.javaClass.simpleName}: ${t.message}")
                finish(1, output)
            }
        }.start()
    }

    private fun createSyntheticTestImage(outFile: File): File {
        val bmp = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)

        val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(220, 40, 40)
            style = Paint.Style.FILL
        }
        canvas.drawCircle(100f, 160f, 60f, circlePaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(20, 20, 20)
            textSize = 44f
            isFakeBoldText = true
        }
        canvas.drawText("HELLO 2026", 185f, 175f, textPaint)

        FileOutputStream(outFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        return outFile
    }

    private fun createSyntheticNotesScreen(outFile: File): File {
        val bmp = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(30, 30, 30)
            textSize = 36f
            isFakeBoldText = true
        }
        canvas.drawText("Notes", 32f, 70f, titlePaint)

        val searchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(240, 240, 240) }
        canvas.drawRoundRect(28f, 100f, 332f, 152f, 20f, 20f, searchPaint)

        val fabPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 160, 0) }
        canvas.drawCircle(295f, 565f, 40f, fabPaint)
        val plusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 48f
            isFakeBoldText = true
        }
        canvas.drawText("+", 281f, 581f, plusPaint)

        FileOutputStream(outFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        bmp.recycle()
        return outFile
    }
}
