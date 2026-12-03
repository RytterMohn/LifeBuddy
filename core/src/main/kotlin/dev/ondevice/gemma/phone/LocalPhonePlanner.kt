package dev.ondevice.gemma.phone

import kotlinx.serialization.json.*

/**
 * Compact on-device planner designed for small multimodal models such as MiniCPM-V 4.x (1B–4B).
 * Uses a minimal 8-action JSON space + ChatML prompt + optional `<__media__>` screenshot marker
 * while still delegating every action to LifeBuddy's local PhonePolicy & PhoneRunner safety layer.
 */
class LocalPhonePlanner(
    private val complete: suspend (prompt: String, imagePaths: List<String>) -> String,
    private val knowledge: PhoneKnowledge = PhoneKnowledge(),
    private val useVision: Boolean = true,
    private val emptyThinkSuffix: Boolean = true,
) : PhonePlanner {
    override var lastMetrics: PhoneRequestMetrics? = null
        private set

    override suspend fun next(input: PlannerInput): PhoneAction {
        val started = System.nanoTime()
        val hasImage = useVision && input.screen.screenshotPath.isNotBlank()
        val prompt = buildPrompt(input, includeImageMarker = hasImage, knowledge = knowledge, emptyThinkSuffix = emptyThinkSuffix)
        val images = if (hasImage) listOf(input.screen.screenshotPath) else emptyList()
        val raw = complete(prompt, images)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        lastMetrics = PhoneRequestMetrics(
            networkMs = elapsedMs,
            responseHeadersMs = elapsedMs,
            estimatedInputTokens = prompt.length / 2,
            toolCount = COMPACT_ACTIONS.size,
        )
        return guardAction(parseAction(raw, input.screen, input.messageRequest), input)
    }

    companion object {
        const val MEDIA_MARKER = "<__media__>"
        private const val SELF_APP_LABEL = "LifeBuddy"

        private val messageIntentRegex = Regex("(QQ|qq|微信|短信|消息|wechat|WeChat|sms|SMS).*(发|告诉|说|send)|(发|告诉|send).*(QQ|qq|微信|短信|消息|wechat|sms)")

        /** Short follow-ups like "再来一次" carry no intent; resolve them against the previous turn. */
        internal fun effectiveGoal(input: PlannerInput): String {
            val previous = input.previousTurns.lastOrNull()?.goal?.trim().orEmpty()
            val current = input.goal.trim()
            return if (previous.isNotBlank() && current.length <= 12 && previous != current) "$previous（用户补充：$current）" else current
        }

        private fun isSelfApp(name: String) = name.contains(SELF_APP_LABEL, ignoreCase = true)

        /** Small models sometimes "open" the assistant itself; reject that unless the user asked for the practice page. */
        internal fun guardAction(action: PhoneAction, input: PlannerInput): PhoneAction {
            if (action.type == PhoneActionType.OPEN_APP) {
                val name = input.allowedApps[action.packageName].orEmpty()
                if (isSelfApp(name) && !effectiveGoal(input).contains("练习")) {
                    throw PhonePlanningException("不要打开 LifeBuddy 自身，请从 AllowedApps 选择完成目标所需的应用（例如 QQ=com.tencent.mobileqq）")
                }
            }
            return action
        }

        val COMPACT_ACTIONS = setOf(
            "OPEN_APP", "TAP", "TYPE", "SCROLL", "BACK", "WAIT",
            "READ_SCREEN", "FIND_NODES", "PREPARE_MESSAGE", "SEND_MESSAGE", "FINISH", "ASK_USER",
        )

        private val thinkBlockRegex = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
        private val codeFenceRegex = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)

        private val compactSystemPrompt = """
You are an on-device Android assistant. Output ONLY ONE valid JSON object for the next single step. No markdown, no extra text.

Allowed JSON actions:
- {"action":"OPEN_APP","packageName":"<pkg>","reason":"<short>"}
- {"action":"TAP","nodeId":"<nX>","reason":"<short>"}
- {"action":"TYPE","nodeId":"<nX>","text":"<text>","reason":"<short>"}
- {"action":"SCROLL","nodeId":"<nX>","direction":"forward|backward","reason":"<short>"}
- {"action":"BACK","reason":"<short>"}
- {"action":"WAIT","reason":"<short>"}
- {"action":"READ_SCREEN","startLine":"<num>","lineCount":"60","reason":"<short>"}
- {"action":"FIND_NODES","query":"<keyword>","reason":"<short>"}
- {"action":"PREPARE_MESSAGE","channel":"qq|wechat|sms|app","packageName":"<pkg>","recipient":"<name>","body":"<text>","draftOnly":false,"reason":"<short>"}
- {"action":"SEND_MESSAGE","nodeId":"<sendBtnId>","recipientNodeId":"<headerId>","inputNodeId":"<inputId>","reason":"<short>"}
- {"action":"FINISH","evidence":"<exact visible text from one node>","reason":"<short>"}
- {"action":"ASK_USER","reason":"<what the user must do>"}

Rules:
1. Only use packageName from AllowedApps and nodeId from Screen.
2. If a text node has ->nY, tap nY (its clickable parent).
3. TYPE replaces all text in an editable node directly.
4. For sending QQ/WeChat/SMS messages: FIRST call PREPARE_MESSAGE, then open the app, enter the chat, TYPE the exact body, and use SEND_MESSAGE (never TAP on Send).
5. Never enter passwords, OTPs, or confirm payments—use ASK_USER.
6. FINISH only when the goal is verified on the current screen; evidence must be copied verbatim from one visible node.
7. If the screen has omitted lines, use FIND_NODES or READ_SCREEN to inspect them.

Example output:
{"action":"TAP","nodeId":"n2","reason":"Click New Note"}
        """.trimIndent()

        fun buildPrompt(
            input: PlannerInput,
            includeImageMarker: Boolean = false,
            knowledge: PhoneKnowledge = PhoneKnowledge(),
            emptyThinkSuffix: Boolean = true,
        ): String {
            val goal = effectiveGoal(input)
            val candidateApps = input.allowedApps.filterValues { !isSelfApp(it) || goal.contains("练习") }
            val rankedApps = knowledge.rankedApps(goal, candidateApps).take(8)
            val appList = if (rankedApps.isNotEmpty()) {
                rankedApps.joinToString(", ") { (pkg, name) -> "$name=$pkg" }
            } else {
                candidateApps.entries.take(8).joinToString(", ") { (pkg, name) -> "$name=$pkg" }
            }
            val recentSteps = input.steps.takeLast(4).joinToString("\n") { step ->
                val target = step.action.packageName.ifBlank { step.action.nodeId }.ifBlank { step.action.query }
                "#${step.number} ${step.action.type.name}${if (target.isNotBlank()) "($target)" else ""}: ${step.observation.take(120)}"
            }
            val screenText = ScreenDocument.promptSection(
                input.screen,
                inlineMaxLines = 55,
                previewTopLines = 28,
                previewBottomLines = 8,
            )
            val userContent = buildString {
                if (includeImageMarker) appendLine(MEDIA_MARKER)
                appendLine("Goal: $goal")
                input.previousTurns.lastOrNull()?.let { prev ->
                    appendLine("PreviousAttempt: ${prev.goal} -> ${prev.status} (${prev.message.take(80)})")
                }
                input.messageRequest?.let { req ->
                    appendLine("MessagePrepared: channel=${req.channel} app=${req.packageName} recipient=${req.recipient} body=${req.body} draftOnly=${req.draftOnly}")
                } ?: run {
                    if (messageIntentRegex.containsMatchIn(goal)) {
                        appendLine("Hint: This goal sends a message. Your FIRST action must be PREPARE_MESSAGE with recipient and body copied from the goal.")
                    }
                }
                if (input.followUps.isNotEmpty()) {
                    appendLine("UserFollowUp: ${input.followUps.last().text}")
                }
                appendLine("AllowedApps: $appList")
                if (recentSteps.isNotBlank()) {
                    appendLine("RecentSteps:")
                    appendLine(recentSteps)
                }
                if (input.feedback.isNotBlank()) {
                    appendLine("Feedback: ${input.feedback}")
                }
                appendLine("Screen:")
                append(screenText)
            }
            return buildString {
                append("<|im_start|>system\n")
                append(compactSystemPrompt)
                append("\n<|im_end|>\n<|im_start|>user\n")
                append(userContent)
                append("\n<|im_end|>\n<|im_start|>assistant\n")
                if (emptyThinkSuffix) append("<think>\n\n</think>\n\n")
            }
        }

        fun parseAction(
            raw: String,
            screen: ScreenSnapshot,
            messageRequest: MessageRequest? = null,
        ): PhoneAction {
            val cleaned = thinkBlockRegex.replace(raw, "").trim()
            val fenced = codeFenceRegex.find(cleaned)?.groupValues?.getOrNull(1)?.trim() ?: cleaned
            val jsonSlice = extractFirstJsonObject(fenced)
                ?: throw PhonePlanningException("本地模型未返回 JSON 动作，请只输出一个 JSON 对象，例如 {\"action\":\"TAP\",\"nodeId\":\"n0\",\"reason\":\"点击\"}")
            val rootObj = runCatching { Json.parseToJsonElement(jsonSlice).jsonObject }.getOrElse {
                throw PhonePlanningException("本地模型 JSON 格式无效，请输出完整单步 JSON 动作")
            }
            val obj = (rootObj["action"] as? JsonObject)
                ?: (rootObj["arguments"] as? JsonObject)?.let { args ->
                    buildJsonObject {
                        rootObj.forEach { (k, v) -> if (k != "arguments") put(k, v) }
                        args.forEach { (k, v) -> if (k !in rootObj) put(k, v) }
                    }
                }
                ?: rootObj
            val rawType = listOf("action", "type", "name", "tool", "op", "command")
                .firstNotNullOfOrNull { k -> (obj[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } }
                .orEmpty()
                .uppercase()
                .removePrefix("PHONE_")
            val reason = (obj["reason"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                .ifBlank { "执行 $rawType" }

            fun str(vararg keys: String): String =
                keys.firstNotNullOfOrNull { k -> (obj[k] as? JsonPrimitive)?.contentOrNull?.trim() }.orEmpty()

            return when (rawType) {
                "OPEN_APP" -> PhoneAction(
                    snapshotId = screen.id,
                    type = PhoneActionType.OPEN_APP,
                    reason = reason,
                    packageName = str("packageName", "package", "app"),
                )
                "TAP", "CLICK" -> {
                    val requestedId = str("nodeId", "node", "id")
                    val resolvedId = resolveClickableNodeId(requestedId, screen)
                    PhoneAction(
                        snapshotId = screen.id,
                        type = PhoneActionType.TAP,
                        reason = reason,
                        nodeId = resolvedId,
                    )
                }
                "TYPE", "INPUT" -> PhoneAction(
                    snapshotId = screen.id,
                    type = PhoneActionType.TYPE,
                    reason = reason,
                    nodeId = str("nodeId", "node", "id"),
                    text = str("text", "value"),
                )
                "SCROLL" -> {
                    val dir = str("direction", "dir").lowercase().let {
                        if (it in setOf("backward", "up", "prev")) "backward" else "forward"
                    }
                    val requestedId = str("nodeId", "node", "id").ifBlank {
                        screen.nodes.firstOrNull { it.scrollable }?.id.orEmpty()
                    }
                    PhoneAction(
                        snapshotId = screen.id,
                        type = PhoneActionType.SCROLL,
                        reason = reason,
                        nodeId = requestedId,
                        direction = dir,
                    )
                }
                "BACK" -> PhoneAction(snapshotId = screen.id, type = PhoneActionType.BACK, reason = reason)
                "WAIT" -> PhoneAction(snapshotId = screen.id, type = PhoneActionType.WAIT, reason = reason)
                "READ_SCREEN" -> PhoneAction(
                    snapshotId = screen.id,
                    type = PhoneActionType.READ_SCREEN,
                    reason = reason,
                    startLine = str("startLine", "offset"),
                    lineCount = str("lineCount", "limit"),
                )
                "FIND_NODES", "GREP" -> PhoneAction(
                    snapshotId = screen.id,
                    type = PhoneActionType.FIND_NODES,
                    reason = reason,
                    query = str("query", "pattern"),
                )
                "PREPARE_MESSAGE" -> {
                    val pkg = str("packageName", "package", "app")
                    val rawChannel = str("channel").lowercase()
                    val channel = when {
                        rawChannel in setOf("qq", "wechat", "sms", "app") -> rawChannel
                        pkg.contains("qq", ignoreCase = true) -> "qq"
                        pkg.contains("tencent.mm", ignoreCase = true) || pkg.contains("wechat", ignoreCase = true) -> "wechat"
                        pkg.contains("mms", ignoreCase = true) || pkg.contains("sms", ignoreCase = true) -> "sms"
                        else -> "app"
                    }
                    val draftOnly = (obj["draftOnly"] as? JsonPrimitive)?.booleanOrNull ?: false
                    val resolvedPkg = pkg.ifBlank {
                        when (channel) {
                            "qq" -> "com.tencent.mobileqq"
                            "wechat" -> "com.tencent.mm"
                            else -> ""
                        }
                    }
                    PhoneAction(
                        snapshotId = screen.id,
                        type = PhoneActionType.PREPARE_MESSAGE,
                        reason = reason,
                        channel = channel,
                        packageName = resolvedPkg,
                        recipient = str("recipient", "to", "contact"),
                        text = str("body", "text", "message"),
                        draftOnly = draftOnly,
                    )
                }
                "SEND_MESSAGE" -> {
                    val requestedSend = str("nodeId", "sendNodeId", "node", "id")
                    val sendId = resolveClickableNodeId(requestedSend, screen).ifBlank {
                        screen.nodes.firstOrNull { it.clickable && !it.editable && MessagePolicy.isSendControl(it, screen) }?.id.orEmpty()
                    }
                    val recipientId = str("recipientNodeId", "headerNodeId").ifBlank {
                        (messageRequest?.let { req -> screen.nodes.firstOrNull { MessagePolicy.recipientMatches(it, req) } }
                            ?: screen.nodes.firstOrNull { it.contextHeader && !it.editable })?.id.orEmpty()
                    }
                    val inputId = str("inputNodeId", "editNodeId").ifBlank {
                        (messageRequest?.let { req -> screen.nodes.firstOrNull { it.editable && it.text == req.body } }
                            ?: screen.nodes.firstOrNull { it.editable && it.text.isNotBlank() })?.id.orEmpty()
                    }
                    PhoneAction(
                        snapshotId = screen.id,
                        type = PhoneActionType.SEND_MESSAGE,
                        reason = reason,
                        nodeId = sendId,
                        recipientNodeId = recipientId,
                        inputNodeId = inputId,
                    )
                }
                "FINISH", "DONE" -> PhoneAction(
                    snapshotId = screen.id,
                    type = PhoneActionType.FINISH,
                    reason = reason,
                    evidence = str("evidence"),
                )
                "ASK_USER" -> PhoneAction(
                    snapshotId = screen.id,
                    type = PhoneActionType.ASK_USER,
                    reason = reason,
                )
                else -> throw PhonePlanningException("不支持的本地动作 \"$rawType\"（原始输出：${cleaned.take(120)}），请仅使用 OPEN_APP/TAP/TYPE/SCROLL/BACK/WAIT/READ_SCREEN/FIND_NODES/PREPARE_MESSAGE/SEND_MESSAGE/FINISH/ASK_USER")
            }
        }

        private fun resolveClickableNodeId(nodeId: String, screen: ScreenSnapshot): String {
            if (nodeId.isBlank()) return ""
            val node = screen.nodes.find { it.id == nodeId } ?: return nodeId
            return if (!node.clickable && node.clickTargetId.isNotBlank()) node.clickTargetId else nodeId
        }

        internal fun extractFirstJsonObject(text: String): String? {
            val start = text.indexOf('{')
            if (start < 0) return null
            var depth = 0
            var inString = false
            var escaped = false
            for (i in start until text.length) {
                val c = text[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (c == '\\') {
                        escaped = true
                    } else if (c == '"') {
                        inString = false
                    }
                } else {
                    when (c) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) return text.substring(start, i + 1)
                        }
                    }
                }
            }
            return null
        }
    }
}
