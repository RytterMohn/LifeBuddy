package dev.ondevice.gemma.app.ui

import dev.ondevice.gemma.app.i18n.tr
import dev.ondevice.gemma.app.i18n.systemText
import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.ondevice.gemma.agent.Agent
import dev.ondevice.gemma.agent.AgentLoop
import dev.ondevice.gemma.config.AgentConfig
import dev.ondevice.gemma.llm.GenOptions
import dev.ondevice.gemma.llm.NativeLlama
import dev.ondevice.gemma.prompts.ChatMlFormat
import dev.ondevice.gemma.app.data.*
import dev.ondevice.gemma.app.model.CloudApiClient
import dev.ondevice.gemma.app.runtime.LocalModelRuntime
import dev.ondevice.gemma.cloud.CloudChatAgent
import dev.ondevice.gemma.app.i18n.AppLanguage
import dev.ondevice.gemma.llm.ChatMessage
import dev.ondevice.gemma.llm.Role
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.*
import java.io.File

typealias UiMessage = HistoryMessage

class ChatViewModel(private val app: Application) : AndroidViewModel(app) {
    val history = HistoryStore.get(app)
    val conversationId = MutableStateFlow("")
    val historyNotice = MutableStateFlow("")
    val modelStatus = MutableStateFlow(tr("未加载"))
    val harnessPhase = MutableStateFlow(tr("正在思考…"))
    private var activeJob: Job? = null
    private val mockAgent: Agent by lazy { AgentLoop.mock(AgentConfig(contextWindow = 4096)) }
    private var cloudAgent: CloudChatAgent? = null
    private var cloudConfig: CloudConfig? = null
    private var localConfig: LocalModelConfig = LocalModelConfig()
    private var cloudMode = true
    private var savedContext = "[]"
    private val localHistory = mutableListOf<ChatMessage>()
    private var localStatus = tr("本地模型尚未加载")
    val cloudReady = MutableStateFlow(false)
    val cloudDestination = MutableStateFlow("")
    val localReady = MutableStateFlow(false)
    val localVisionReady = MutableStateFlow(false)
    val localModelName = MutableStateFlow("")
    private val messages = MutableStateFlow<List<UiMessage>>(emptyList())
    private val streaming = MutableStateFlow<String?>(null)
    val messagesFlow: StateFlow<List<UiMessage>> = messages
    val streamingFlow: StateFlow<String?> = streaming
    val busy = MutableStateFlow(false)

    init {
        refreshCloudConfig()
        refreshLocalConfig()
        history.load(history.selectedId)?.takeIf { ConversationKind.isChat(it.summary.kind) }?.let { openConversation(it.summary.id) }
    }

    fun refreshCloudConfig() {
        if (busy.value) return
        val config = AgentSettings(app).read()
        if (config != cloudConfig) {
            cloudConfig = config
            cloudAgent = if (runCatching { CloudApiClient.validate(config) }.isSuccess)
                CloudChatAgent(config.model.trim(), CloudApiClient(config), ConversationMemory(AgentMemoryStore.get(app), history,
                    { conversationId.value }, { if (AgentSettings(app).learningEnabled()) LearningStore.get(app).confirmedHabits() else "" }),
                    extensions = ExtensionStore.get(app).session(allowTools = false), responseLanguage = { AppLanguage.modelLanguage }) else null
            if (cloudMode) restoreContext()
        }
        cloudReady.value = cloudAgent != null
        cloudDestination.value = android.net.Uri.parse(config.baseUrl).host.orEmpty()
        if (cloudMode) modelStatus.value = if (cloudReady.value) tr("${config.model} · 聊天模式", "${config.model} · Chat") else tr("配置模型后，就可以开始对话")
    }

    fun refreshLocalConfig() {
        if (busy.value) return
        val discovered = AgentSettings(app).discoverLocalModel()
        localConfig = discovered
        val nativeOk = NativeLlama.isAvailable()
        val modelFile = discovered.modelPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
        val mmprojFile = discovered.mmprojPath.takeIf { discovered.useVision && it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
        localReady.value = nativeOk && modelFile != null
        localVisionReady.value = nativeOk && modelFile != null && mmprojFile != null
        localModelName.value = modelFile?.name.orEmpty()
        localStatus = when {
            localVisionReady.value -> tr("本地离线 · ${modelFile!!.name}（支持相册识图）", "Offline · ${modelFile!!.name} (Vision ready)")
            localReady.value -> tr("本地离线 · ${modelFile!!.name}（纯文本）", "Offline · ${modelFile!!.name} (Text only)")
            !nativeOk -> tr("演示模式 · 未打包 libllama.so", "Demo · libllama.so missing")
            else -> tr("本地离线 · 请在设置中放入 MiniCPM GGUF 模型", "Offline · Add MiniCPM GGUF in Settings")
        }
        if (!cloudMode) modelStatus.value = localStatus
    }

    fun selectCloud(value: Boolean) {
        if (busy.value) return
        if (value != cloudMode) {
            cloudMode = value
            clear()
        }
        history.selectedId = conversationId.value
        if (value) refreshCloudConfig() else refreshLocalConfig()
    }

    fun refreshActiveModel() {
        if (busy.value) return
        refreshCloudConfig()
        refreshLocalConfig()
    }

    fun openConversation(id: String) {
        if (busy.value) return
        val record = history.load(id) ?: return
        if (!ConversationKind.isChat(record.summary.kind)) return
        cloudMode = record.summary.kind == ConversationKind.CLOUD
        conversationId.value = id
        history.selectedId = id
        messages.value = record.messages
        streaming.value = null
        savedContext = record.context
        historyNotice.value = ""
        restoreContext()
        if (cloudMode) refreshCloudConfig() else refreshLocalConfig()
    }

    private fun restoreContext() {
        runCatching {
            val state = Json.parseToJsonElement(savedContext)
            if (cloudMode) {
                cloudAgent?.restoreState(state)
            } else {
                val restored = state.jsonArray.map { element ->
                    val message = element.jsonObject
                    ChatMessage(
                        Role.valueOf(message.getValue("role").jsonPrimitive.content),
                        message.getValue("content").jsonPrimitive.content,
                        message["toolCallId"]?.jsonPrimitive?.contentOrNull,
                    )
                }
                localHistory.clear()
                localHistory.addAll(restored)
                mockAgent.restoreMemory(restored)
            }
        }.onFailure {
            if (cloudMode) cloudAgent?.clear() else {
                localHistory.clear()
                mockAgent.clearMemory()
            }
            historyNotice.value = tr("这条对话的模型上下文无法恢复，历史消息仍保留。下一次回复将从当前问题开始。")
        }
    }

    private fun contextSnapshot(): String = if (cloudMode) cloudAgent!!.snapshotState().toString() else JsonArray(
        localHistory.map { message -> buildJsonObject {
            put("role", message.role.name); put("content", message.content)
            message.toolCallId?.let { put("toolCallId", it) }
        } }
    ).toString()

    fun send(text: String, imagePath: String = "") {
        val trimmed = text.trim()
        val validImage = imagePath.trim().takeIf { it.isNotEmpty() && File(it).isFile }.orEmpty()
        val input = when {
            trimmed.isNotEmpty() -> trimmed
            validImage.isNotEmpty() -> tr("请描述这张图片的内容。", "Please describe this image.")
            else -> ""
        }
        if (input.isEmpty() || input.length > 4000 || busy.value) return
        if (cloudMode) {
            refreshCloudConfig()
            if (cloudAgent == null) return
        } else {
            refreshLocalConfig()
        }
        busy.value = true
        activeJob = viewModelScope.launch {
            var draft: UiMessage? = null
            val partial = StringBuilder()
            var lastDisplay = 0L
            var lastSave = 0L
            fun ensureDraft(): UiMessage = draft ?: history.append(conversationId.value, Role.MODEL, "", state = "streaming").also { draft = it }
            fun append(role: Role, content: String, isTool: Boolean = false, detail: String = "") {
                messages.value += history.append(conversationId.value, role, content, isTool, detail = detail)
            }
            fun flushPartial(state: String = "complete") {
                val pending = draft ?: if (partial.isNotEmpty()) ensureDraft() else null
                if (pending != null) {
                    if (partial.isNotEmpty()) {
                        history.updateMessage(pending.id, partial.toString(), state)
                        messages.value += pending.copy(content = partial.toString(), state = state)
                    } else history.removeEmptyDraft(pending.id)
                }
                draft = null
                partial.clear()
                streaming.value = ""
            }
            fun token(piece: String) {
                partial.append(piece)
                val now = SystemClock.elapsedRealtime()
                if (now - lastDisplay >= 40) { streaming.value = partial.toString(); lastDisplay = now }
            }
            fun tool(name: String, arguments: JsonObject, result: String) {
                flushPartial()
                val title = when (name) { "calculator" -> tr("计算器"); "get_time" -> tr("当前时间"); "memory_update" -> tr("维护长期记忆"); "session_search" -> tr("查找历史记录"); "extension_search" -> tr("搜索扩展"); "extension_read" -> tr("读取扩展"); else -> tr("设备信息") }
                append(Role.MODEL, title, isTool = true, detail = buildJsonObject {
                    put("name", name); put("arguments", arguments); put("result", result)
                }.toString())
            }
            try {
                historyNotice.value = ""
                if (conversationId.value.isEmpty()) conversationId.value = history.createChat(
                    if (cloudMode) ConversationKind.CLOUD else ConversationKind.LOCAL, input)
                val userDetail = if (!cloudMode && validImage.isNotEmpty()) {
                    buildJsonObject { put("imagePath", validImage) }.toString()
                } else ""
                append(Role.USER, input, detail = userDetail)
                val activeDraft = ensureDraft()
                streaming.value = ""
                harnessPhase.value = tr("正在思考…")

                var localMetaDetail = ""
                val answer = if (cloudMode) {
                    cloudAgent!!.chat(input, onText = { piece ->
                        token(piece)
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastSave >= 400) {
                            val pending = ensureDraft()
                            val content = partial.toString()
                            withContext(Dispatchers.IO) { history.updateMessage(pending.id, content, "streaming") }
                            lastSave = now
                        }
                    }, onPhase = { harnessPhase.value = it }) { event -> tool(event.name, event.arguments, event.result) }
                } else if (localReady.value) {
                    val engine = LocalModelRuntime.acquire(localConfig)
                    val useImage = validImage.isNotEmpty() && localVisionReady.value && engine.visionConfigured
                    harnessPhase.value = if (useImage) {
                        tr("本地 MiniCPM-V 正在看图并推理…", "Local MiniCPM-V analyzing image…")
                    } else {
                        tr("本地 MiniCPM 正在离线推理…", "Local MiniCPM thinking offline…")
                    }
                    val prompt = ChatMlFormat.buildPrompt(
                        history = localHistory + ChatMessage(Role.USER, input),
                        hasCurrentImage = useImage,
                        disableThinking = ChatMlFormat.modelUsesEmptyThink(localConfig.modelPath),
                    )
                    val startedAt = SystemClock.elapsedRealtime()
                    var firstTokenAt = 0L
                    var chunks = 0
                    val raw = engine.streamVisionCompletion(
                        prompt = prompt,
                        imagePaths = if (useImage) listOf(validImage) else emptyList(),
                        options = GenOptions(temperature = 0.35f, topP = 0.9f, maxTokens = 512),
                    ) { piece ->
                        if (firstTokenAt == 0L) firstTokenAt = SystemClock.elapsedRealtime()
                        chunks += 1
                        token(piece)
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastSave >= 400) {
                            history.updateMessage(activeDraft.id, partial.toString(), "streaming")
                            lastSave = now
                        }
                    }
                    val finishedAt = SystemClock.elapsedRealtime()
                    val cleaned = ChatMlFormat.cleanOutput(raw)
                    val elapsedMs = (finishedAt - startedAt).coerceAtLeast(1L)
                    val ttftMs = if (firstTokenAt > 0L) (firstTokenAt - startedAt).coerceAtLeast(1L) else elapsedMs
                    val decodeMs = if (firstTokenAt > 0L && finishedAt > firstTokenAt) finishedAt - firstTokenAt else elapsedMs
                    val tps = if (chunks > 0 && decodeMs > 0L) (chunks * 1000.0 / decodeMs) else 0.0
                    localHistory.add(ChatMessage(Role.USER, if (useImage) "[图片] $input" else input))
                    localHistory.add(ChatMessage(Role.MODEL, cleaned))
                    localMetaDetail = buildJsonObject {
                        put("local", buildJsonObject {
                            put("model", localModelName.value)
                            put("backend", engine.activeBackend)
                            put("elapsedMs", elapsedMs)
                            put("ttftMs", ttftMs)
                            put("tps", ((tps * 10).toInt() / 10.0))
                            put("vision", useImage)
                            put("chunks", chunks)
                        })
                    }.toString()
                    cleaned
                } else {
                    val fallback = mockAgent.chat(input, onToken = { piece ->
                        token(piece)
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastSave >= 400) {
                            history.updateMessage(activeDraft.id, partial.toString(), "streaming"); lastSave = now
                        }
                    }, onTool = { call, result -> tool(call.name, call.arguments, result) }).answer
                    localHistory.clear()
                    localHistory.addAll(mockAgent.snapshotMemory())
                    fallback
                }

                val detail = if (cloudMode) {
                    buildJsonObject { put("harness", Json.encodeToJsonElement(cloudAgent!!.lastStats)) }.toString()
                } else localMetaDetail
                val completed = ensureDraft().copy(content = answer, state = "complete", detail = detail)
                val nextContext = contextSnapshot()
                // Final answer and protocol context commit together, so restored tools stay paired.
                history.updateMessage(completed.id, answer, "complete", nextContext, detail)
                savedContext = nextContext
                messages.value += completed
                draft = null
            } catch (e: CancellationException) {
                runCatching {
                    if (partial.isEmpty()) partial.append(tr("已停止生成。"))
                    ensureDraft(); flushPartial("stopped")
                }.onFailure { historyNotice.value = tr("保存失败，请检查手机存储空间。") }
                restoreContext()
                throw e
            } catch (e: Throwable) {
                if (e !is Exception && e !is LinkageError) throw e
                runCatching {
                    flushPartial("interrupted")
                    append(Role.MODEL, if (e is LinkageError) tr("本地推理库未安装或版本不兼容，请切换云端对话。") else tr("未完成：${e.message ?: "请重试"}", "Could not complete: ${systemText(e.message ?: "Please try again")}"))
                }.onFailure { historyNotice.value = tr("保存失败，请检查手机存储空间后重试。") }
                restoreContext()
            } finally {
                streaming.value = null
                busy.value = false
            }
        }
    }

    fun stop() { LocalModelRuntime.cancel(); activeJob?.cancel() }
    override fun onCleared() { stop(); super.onCleared() }

    /** New conversation: old messages remain in history. The empty draft is not listed. */
    fun clear() {
        if (busy.value) return
        conversationId.value = ""
        history.selectedId = ""
        savedContext = "[]"
        if (cloudMode) cloudAgent?.clear() else {
            localHistory.clear()
            mockAgent.clearMemory()
        }
        messages.value = emptyList()
        streaming.value = null
        historyNotice.value = ""
    }
}
