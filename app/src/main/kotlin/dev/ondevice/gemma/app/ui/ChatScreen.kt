package dev.ondevice.gemma.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import dev.ondevice.gemma.app.i18n.tr
import dev.ondevice.gemma.app.i18n.systemText
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ondevice.gemma.llm.Role
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.File
import java.io.FileOutputStream

@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    useCloud: Boolean = true,
    modelLabel: String = "",
    onPickModel: () -> Unit = {},
    onSelectMode: (String) -> Unit = {},
    onSettings: () -> Unit = {},
) {
    LaunchedEffect(useCloud) { viewModel.selectCloud(useCloud) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cloudReady by viewModel.cloudReady.collectAsState()
    val destination by viewModel.cloudDestination.collectAsState()
    val localReady by viewModel.localReady.collectAsState()
    val localVisionReady by viewModel.localVisionReady.collectAsState()
    val messages by viewModel.messagesFlow.collectAsState()
    val streaming by viewModel.streamingFlow.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val modelStatus by viewModel.modelStatus.collectAsState()
    val conversationId by viewModel.conversationId.collectAsState()
    val notice by viewModel.historyNotice.collectAsState()
    val phase by viewModel.harnessPhase.collectAsState()
    var input by rememberSaveable(useCloud, conversationId) { mutableStateOf("") }
    var attachedImagePath by rememberSaveable(useCloud, conversationId) { mutableStateOf("") }
    val listState = key(conversationId) { rememberLazyListState() }
    var followBottom by remember(conversationId) { mutableStateOf(true) }
    var replyHeight by remember { mutableIntStateOf(0) }
    val dragging by listState.interactionSource.collectIsDraggedAsState()

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = saveDownscaledChatImage(context, uri)
            if (saved != null) {
                attachedImagePath = saved
            } else {
                Toast.makeText(context, tr("读取图片失败，请重试", "Failed to read image"), Toast.LENGTH_SHORT).show()
            }
        }
    }

    LaunchedEffect(dragging, listState.canScrollForward) {
        if (dragging) followBottom = !listState.canScrollForward
    }
    LaunchedEffect(conversationId, messages.size, streaming, replyHeight) {
        val total = messages.size + if (streaming != null) 1 else 0
        if (total > 0 && followBottom) listState.scrollToItem(total - 1, Int.MAX_VALUE)
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.align(Alignment.CenterHorizontally)
                .clip(CircleShape)
                .clickable(enabled = !busy, onClick = onPickModel)
                .padding(horizontal = 14.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(6.dp).background(if ((useCloud && cloudReady) || (!useCloud && localReady)) Green else Muted, CircleShape))
            Text(
                systemText(modelStatus),
                fontSize = 11.sp,
                color = Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (notice.isNotBlank()) Text(systemText(notice), Modifier.padding(horizontal = 24.dp, vertical = 8.dp), fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
        if (messages.isEmpty() && !busy) {
            Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                AgentMark(52)
                Spacer(Modifier.height(20.dp))
                Text(if (useCloud) tr("从一句话开始") else tr("本地离线 · MiniCPM", "Offline · MiniCPM"), fontSize = 26.sp)
                Text(
                    when {
                        useCloud -> tr("聊一聊，也能帮你计算和查询时间")
                        localVisionReady -> tr("100% 手机本地运行，支持离线文字聊天与相册图片问答", "100% on-device offline chat & gallery image Q&A")
                        localReady -> tr("100% 手机本地运行；放入 mmproj 后可解锁相册识图", "100% on-device offline chat; add mmproj to unlock vision")
                        else -> tr("在设置中放入 MiniCPM GGUF 模型后，即可完全离线聊天与识图", "Add a MiniCPM GGUF model in Settings to chat & analyze photos offline")
                    },
                    Modifier.padding(12.dp),
                    fontSize = 13.sp,
                    color = Muted,
                )
                if (useCloud && !cloudReady) Button(onClick = onPickModel) { Text(tr("选择或配置模型", "Select or Add Model")) }
                if (!useCloud && !localReady) Button(onClick = onPickModel) { Text(tr("选择或导入本地模型", "Select or Import Local Model")) }
                if (useCloud && cloudReady) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SuggestionChip(onClick = { input = tr("请调用计算器，计算 128*37。") }, label = { Text(tr("帮我算一算")) })
                    SuggestionChip(onClick = { input = tr("请调用时间工具，告诉我现在几点。") }, label = { Text(tr("现在几点？")) })
                }
                if (!useCloud && localReady) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SuggestionChip(onClick = { input = tr("用一句话介绍你能离线帮我做什么。") }, label = { Text(tr("离线能做什么？", "What can you do?")) })
                    if (localVisionReady) {
                        SuggestionChip(onClick = { imagePicker.launch("image/*") }, label = { Text(tr("选图提问", "Ask about a photo")) })
                    }
                }
            }
        } else LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            itemsIndexed(messages, key = { _, message -> message.id }) { index, msg ->
                if (msg.role == Role.USER) {
                    val userImagePath = remember(msg.detail) {
                        if (msg.detail.isBlank()) "" else runCatching {
                            Json.parseToJsonElement(msg.detail).jsonObject["imagePath"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        }.getOrDefault("")
                    }
                    UserMessage(msg.content, userImagePath)
                } else if (msg.isTool) {
                    ToolMessage(msg)
                } else {
                    Column(if (index == messages.lastIndex) Modifier.onSizeChanged { replyHeight = it.height } else Modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        MarkdownMessage(msg.content)
                        val cloudMetrics = if (useCloud && msg.detail.isNotBlank()) remember(msg.detail) {
                            runCatching { Json.parseToJsonElement(msg.detail).jsonObject["harness"]?.jsonObject }.getOrNull()
                        } else null
                        val localMetrics = if (!useCloud && msg.detail.isNotBlank()) remember(msg.detail) {
                            runCatching { Json.parseToJsonElement(msg.detail).jsonObject["local"]?.jsonObject }.getOrNull()
                        } else null
                        var showMetrics by remember(msg.id) { mutableStateOf(false) }
                        if (msg.content.isNotBlank() || cloudMetrics != null || localMetrics != null) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                CopyActionButton(msg.content)
                                if (cloudMetrics != null) {
                                    TextButton(onClick = { showMetrics = !showMetrics }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                                        Text(tr("本次执行信息"), fontSize = 11.sp, color = Muted)
                                    }
                                }
                                if (localMetrics != null) {
                                    val tps = localMetrics["tps"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                                    val elapsedSec = String.format(java.util.Locale.US, "%.1f", (localMetrics["elapsedMs"]?.jsonPrimitive?.longOrNull ?: 0L) / 1000.0)
                                    val backendShort = if ((localMetrics["backend"]?.jsonPrimitive?.contentOrNull ?: "").contains("Vulkan", true)) "GPU" else tr("离线", "Local")
                                    val badge = if (tps > 0.0) {
                                        "$backendShort · ${String.format(java.util.Locale.US, "%.1f", tps)} tok/s · ${elapsedSec}s"
                                    } else {
                                        "$backendShort · ${elapsedSec}s"
                                    }
                                    TextButton(onClick = { showMetrics = !showMetrics }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                                        Text(badge, fontSize = 11.sp, color = Green)
                                    }
                                }
                            }
                        }
                        if (cloudMetrics != null && showMetrics) SelectionContainer {
                            Text(
                                tr(
                                    "${cloudMetrics["requests"] ?: 0} 次模型请求 · ${cloudMetrics["tools"] ?: 0} 次工具调用 · ${cloudMetrics["compactions"] ?: 0} 次历史整理\n耗时 ${cloudMetrics["elapsedMs"]?.jsonPrimitive?.long?.div(1000.0)} 秒 · 最大输入约 ${cloudMetrics["peakEstimatedInputTokens"]} Token（估算）",
                                    "${cloudMetrics["requests"] ?: 0} requests · ${cloudMetrics["tools"] ?: 0} tool calls · ${cloudMetrics["compactions"] ?: 0} summaries\n${cloudMetrics["elapsedMs"]?.jsonPrimitive?.long?.div(1000.0)} s · Peak input ~${cloudMetrics["peakEstimatedInputTokens"]} tokens",
                                ),
                                fontSize = 11.sp, lineHeight = 18.sp, color = Muted,
                            )
                        }
                        if (localMetrics != null && showMetrics) SelectionContainer {
                            val elapsedSec = String.format(java.util.Locale.US, "%.2f", (localMetrics["elapsedMs"]?.jsonPrimitive?.longOrNull ?: 0L) / 1000.0)
                            val ttftSec = String.format(java.util.Locale.US, "%.2f", (localMetrics["ttftMs"]?.jsonPrimitive?.longOrNull ?: 0L) / 1000.0)
                            val tpsStr = String.format(java.util.Locale.US, "%.1f", localMetrics["tps"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
                            val modelName = localMetrics["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val backend = localMetrics["backend"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "CPU" }
                            val usedVision = localMetrics["vision"]?.jsonPrimitive?.booleanOrNull == true
                            val chunks = localMetrics["chunks"]?.jsonPrimitive?.intOrNull ?: 0
                            Text(
                                tr(
                                    "100% 端侧离线 · 后端：$backend\n模型：$modelName（${if (usedVision) "多模态识图" else "纯文本"}）\n首字延迟 $ttftSec 秒 · 总耗时 $elapsedSec 秒 · 速度 $tpsStr tok/s（$chunks 分片）",
                                    "100% On-Device Offline · Backend: $backend\nModel: $modelName (${if (usedVision) "Multimodal Vision" else "Text"})\nTTFT ${ttftSec}s · Total ${elapsedSec}s · Speed $tpsStr tok/s ($chunks chunks)",
                                ),
                                fontSize = 11.sp, lineHeight = 18.sp, color = Muted,
                            )
                        }
                        if (msg.state in setOf("stopped", "interrupted")) {
                            Text(if (msg.state == "stopped") tr("已停止生成") else tr("生成中断 · 已保留内容"), fontSize = 11.sp, color = Muted)
                        }
                    }
                }
            }
            streaming?.let {
                item {
                    Column(Modifier.onSizeChanged { replyHeight = it.height }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (it.isEmpty()) Text(systemText(phase), fontSize = 16.sp, color = Muted) else MarkdownMessage(it)
                        if (it.isNotEmpty()) Text(tr("正在生成…"), fontSize = 11.sp, color = Muted)
                    }
                }
            }
        }
        Composer(
            value = input,
            onChange = { input = it.take(4000) },
            placeholder = if (!useCloud && attachedImagePath.isNotBlank()) tr("问点关于这张图的问题…", "Ask about this photo…") else tr("问问 LifeBuddy…", "Ask LifeBuddy…"),
            modelLabel = modelLabel.ifBlank { if (useCloud) tr("云端模型", "Cloud") else tr("本地模型", "Local") },
            isLocalModel = !useCloud,
            onPickModel = onPickModel,
            activeMode = "chat",
            onSelectMode = onSelectMode,
            onSend = {
                val img = if (useCloud) "" else attachedImagePath
                followBottom = true
                viewModel.send(input, img)
                input = ""
                attachedImagePath = ""
            },
            enabled = (input.isNotBlank() || (!useCloud && attachedImagePath.isNotBlank())) && (!useCloud || cloudReady),
            busy = busy,
            onStop = viewModel::stop,
            attachedImagePath = if (useCloud) "" else attachedImagePath,
            onPickImage = if (!useCloud) {
                {
                    if (localVisionReady) {
                        imagePicker.launch("image/*")
                    } else {
                        Toast.makeText(
                            context,
                            tr("请先在设置中放入 mmproj 视觉文件并启用本地视觉", "Add an mmproj file and enable local vision in Settings first"),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            } else null,
            onClearImage = { attachedImagePath = "" },
        )
        Text(
            when {
                !useCloud -> tr("完全离线运行：对话与相册图片仅在手机本地由 MiniCPM 处理，不上传云端。", "100% offline: messages and photos stay on this device with MiniCPM.")
                cloudReady -> tr("消息与工具结果将发送至 $destination", "Messages and tool results go to $destination")
                else -> tr("当前模型状态见顶部提示")
            },
            Modifier.align(Alignment.CenterHorizontally).padding(horizontal = 20.dp).padding(bottom = 8.dp),
            fontSize = 10.sp,
            color = Muted,
        )
    }
}

private suspend fun saveDownscaledChatImage(context: Context, uri: Uri, maxDim: Int = 672): String? = withContext(Dispatchers.IO) {
    runCatching {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

        var sample = 1
        val largest = maxOf(bounds.outWidth, bounds.outHeight)
        while (largest / (sample * 2) >= maxDim) sample *= 2

        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return@runCatching null

        val longest = maxOf(decoded.width, decoded.height)
        val finalBitmap = if (longest > maxDim) {
            val scale = maxDim.toFloat() / longest.toFloat()
            Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * scale).toInt().coerceAtLeast(1),
                (decoded.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else decoded

        val dir = File(context.cacheDir, "chat_images").apply { mkdirs() }
        val outFile = File(dir, "img_${System.currentTimeMillis()}.jpg")
        FileOutputStream(outFile).use { out ->
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
        }
        if (finalBitmap !== decoded) finalBitmap.recycle()
        decoded.recycle()
        outFile.absolutePath
    }.getOrNull()
}
