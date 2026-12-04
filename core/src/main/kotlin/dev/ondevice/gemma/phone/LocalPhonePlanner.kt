package dev.ondevice.gemma.phone

import kotlinx.serialization.json.*

/**
 * General-purpose on-device ReAct planner for local multimodal models (e.g. MiniCPM-V 4.x 1B–8B).
 *
 * Every single step is reasoned by the local model on the live distilled accessibility tree
 * (+ optional screenshot), paired with:
 *  - KV-cache-friendly prompt layout (static System/Goal/AllowedApps prefix, dynamic Screen tail)
 *  - App-agnostic accessibility tree distillation (prunes unlabeled wrappers & duplicated child labels)
 *  - Bundled & auto-learned skill RAG via [PhoneKnowledge]
 *  - Streaming balanced-JSON early-stop detection ([hasCompleteJsonAction])
 *  - Local [PhonePolicy] validation converted into self-correcting ReAct feedback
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
        val prompt = buildPrompt(
            input = input,
            includeImageMarker = hasImage,
            knowledge = knowledge,
            emptyThinkSuffix = emptyThinkSuffix,
        )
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
        private const val MAX_DISTILLED_NODES = 32
        private const val MAX_SKILL_CHARS = 240

        val COMPACT_ACTIONS = setOf(
            "OPEN_APP", "TAP", "TYPE", "SCROLL", "BACK", "WAIT",
            "READ_SCREEN", "FIND_NODES", "PREPARE_MESSAGE", "SEND_MESSAGE", "FINISH", "ASK_USER",
        )

        private val thinkBlockRegex = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
        private val codeFenceRegex = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        private val semanticIdRegex = Regex("^[a-zA-Z][a-zA-Z0-9_]{3,28}$")
        private val newlineRegex = Regex("\\r\\n|\\r|\\n")
        private val cloudToolNameRegex = Regex("phone_([a-z_]+)")

        private val compactSystemPrompt = """
你是手机本地 Android 助手，走一步看一步操作。每次仅输出【下一步唯一一个 JSON 对象】，不要 Markdown 或解释。

动作格式：
{"action":"OPEN_APP","packageName":"<包名>","reason":"<原因>"}
{"action":"TAP","nodeId":"<nX>","reason":"<原因>"}
{"action":"TYPE","nodeId":"<nX>","text":"<文本>","reason":"<原因>"}
{"action":"SCROLL","nodeId":"<nX>","direction":"forward|backward","reason":"<原因>"}
{"action":"BACK","reason":"<原因>"}
{"action":"WAIT","reason":"<原因>"}
{"action":"READ_SCREEN","startLine":"1","lineCount":"60","reason":"<原因>"}
{"action":"FIND_NODES","query":"<词>","reason":"<原因>"}
{"action":"PREPARE_MESSAGE","channel":"app","packageName":"<包名>","recipient":"<收件人>","body":"<正文>","draftOnly":false,"reason":"<原因>"}
{"action":"SEND_MESSAGE","nodeId":"<发送按钮id>","recipientNodeId":"<标题id>","inputNodeId":"<输入框id>","reason":"<原因>"}
{"action":"FINISH","evidence":"<Screen可见文字>","reason":"<原因>"}
{"action":"ASK_USER","reason":"<追问或接管原因>"}

规则：
1. packageName 取自 AllowedApps，nodeId 取自 Screen；带 ->nY 时点 nY。
2. 缺关键内容（如只说发消息未给正文且无 UserFollowUp）严禁编造，必须输出 ASK_USER。
3. 发消息：无 MessagePrepared 时第一步先 PREPARE_MESSAGE；已有后若未在目标应用先 OPEN_APP；停在他人聊天先 BACK 退回列表；区分顶栏个人状态与下方联系人会话行；进目标聊天后 TYPE 正文，再用 SEND_MESSAGE 发送（禁用 TAP 点发送）。
4. 外部应用 nodes=0 可 WAIT；遇应用锁、密码、支付或重名用 ASK_USER；亲眼见到结果才 FINISH。
        """.trimIndent()

        /** Short follow-ups like "再来一次" inherit the prior turn; clarification replies come from followUps. */
        internal fun effectiveGoal(input: PlannerInput): String {
            val previous = input.previousTurns.lastOrNull()?.goal?.trim().orEmpty()
            val current = input.goal.trim()
            val base = if (previous.isNotBlank() && current.length <= 12 && previous != current) "$previous（用户补充：$current）" else current
            return if (input.followUps.isNotEmpty()) {
                "$base（用户补充回复：${input.followUps.joinToString("；") { it.text.trim() }}）"
            } else {
                base
            }
        }

        private fun isSelfApp(name: String) = name.contains(SELF_APP_LABEL, ignoreCase = true)

        /**
         * Streaming early-stop check: returns true as soon as one complete top-level JSON object `{...}`
         * appears outside any `<think>...</think>` block, allowing the native decoder to halt immediately
         * instead of generating redundant trailing commentary tokens.
         */
        fun hasCompleteJsonAction(streamed: String): Boolean {
            val openThink = streamed.lastIndexOf("<think>", ignoreCase = true)
            val closeThink = streamed.lastIndexOf("</think>", ignoreCase = true)
            if (openThink >= 0 && closeThink < openThink) return false
            val cleaned = thinkBlockRegex.replace(streamed, "")
            return extractFirstJsonObject(cleaned) != null
        }

        /**
         * App-agnostic Accessibility tree distiller for compact on-device context windows.
         * Prunes unlabeled empty layout wrappers, raw pixel bounds, obfuscated ProGuard IDs,
         * and non-clickable child text already contained inside its clickable parent's description.
         */
        internal fun distillScreen(screen: ScreenSnapshot): String = buildString {
            append("snapshotId=").append(screen.id)
                .append(" | packageName=").append(screen.packageName)
                .append(" | nodes=").append(screen.nodes.size)
            if (screen.truncated) append(" | truncated=true")
            if (screen.nodes.isEmpty() && screen.notice.isNotBlank()) {
                val cleanNotice = if (screen.notice.contains("Agent 控制页")) {
                    "当前在助手主页，请直接开始任务第一步。"
                } else {
                    screen.notice
                }
                append("\nnotice=").append(cleanNotice)
            }
            if (screen.nodes.isEmpty()) return@buildString

            val nodeById = screen.nodes.associateBy { it.id }
            val childrenByTarget = screen.nodes
                .filter { !it.clickable && it.clickTargetId.isNotBlank() && it.clickTargetId != it.id }
                .groupBy { it.clickTargetId }
            val denseScreen = screen.nodes.size > 20

            var emitted = 0
            var omitted = 0
            for (node in screen.nodes) {
                val ownText = sanitize(node.text)
                val ownDesc = sanitize(node.description)
                val ownHint = sanitize(node.hint)
                val ownState = sanitize(node.stateDescription)
                val hasOwnLabel = ownText.isNotEmpty() || ownDesc.isNotEmpty() || ownHint.isNotEmpty() || ownState.isNotEmpty()
                val directChildren = if (node.clickable) childrenByTarget[node.id].orEmpty() else emptyList()
                val childLabels = directChildren
                    .flatMap { listOf(sanitize(it.text), sanitize(it.description), sanitize(it.hint)) }
                    .filter { it.isNotEmpty() }
                    .distinct()

                // 1. Prune empty, un-actionable layout containers
                val isInteractiveWithoutLabel = node.editable || node.scrollable || node.checkable || node.rangeValue != null
                if (!isInteractiveWithoutLabel && !hasOwnLabel && childLabels.isEmpty()) continue

                // 2. Prune non-clickable children whose label is already present on their clickable parent
                if (!node.clickable && !isInteractiveWithoutLabel && node.clickTargetId.isNotBlank()) {
                    val parent = nodeById[node.clickTargetId]
                    if (parent != null && parent.clickable) {
                        val parentCombined = "${parent.text} ${parent.description}"
                        val alreadyInParent = hasOwnLabel &&
                            (ownText.isEmpty() || parentCombined.contains(ownText)) &&
                            (ownDesc.isEmpty() || parentCombined.contains(ownDesc))
                        if (alreadyInParent) continue
                        if (denseScreen && !node.contextHeader) continue
                    }
                }

                if (emitted >= MAX_DISTILLED_NODES) {
                    omitted++
                    continue
                }
                emitted++
                append('\n')
                append('[').append(node.id).append(']')
                if (node.clickable) append(" click")
                else if (node.clickTargetId.isNotBlank()) append(" ->").append(node.clickTargetId)
                if (node.editable) append(" edit")
                if (node.canSubmitSearch) append(" search")
                if (node.scrollable) append(" scroll")
                if (node.checkable) append(if (node.checked) " check=on" else " check=off")
                if (node.selected) append(" sel")
                if (node.contextHeader) append(" hdr")
                if (node.region.isNotBlank()) append(' ').append(node.region)
                val ridSuffix = node.resourceId.substringAfterLast('/', "")
                if (ridSuffix.isNotBlank() && semanticIdRegex.matches(ridSuffix)) {
                    append(" id=").append(ridSuffix)
                }
                if (ownText.isNotEmpty()) append(" text=\"").append(ownText.take(60)).append('"')
                if (ownDesc.isNotEmpty() && ownDesc != ownText) append(" desc=\"").append(ownDesc.take(60)).append('"')
                if (ownHint.isNotEmpty()) append(" hint=\"").append(ownHint.take(40)).append('"')
                if (ownState.isNotEmpty()) append(" state=\"").append(ownState.take(40)).append('"')
                // On dense screens, surface absorbed child labels directly on unlabeled clickable parents
                if (node.clickable && !hasOwnLabel && denseScreen && childLabels.isNotEmpty()) {
                    val merged = childLabels.joinToString(" | ").take(60)
                    append(" label=\"").append(merged).append('"')
                }
            }
            if (omitted > 0) {
                append("\n... (另有 ").append(omitted).append(" 个节点未展开，可用 FIND_NODES 或 READ_SCREEN 检索完整页面)")
            }
        }

        private fun sanitize(value: String): String =
            newlineRegex.replace(value.trim(), " ")

        /**
         * Builds a ChatML prompt ordered for maximum C++ KV-cache prefix reuse:
         *  - Static prefix: System prompt + Goal + AllowedApps + PreviousAttempt (reused verbatim across steps 2..N)
         *  - Dynamic tail: AppSkill + MessagePrepared + UserFollowUp + RecentSteps + Feedback + Screen
         */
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
            val knowledgeCtx = if (input.screen.nodes.isNotEmpty()) knowledge.context(input) else PhoneKnowledgeContext(emptyMap(), "", emptyList())
            val skillGuide = cloudToolNameRegex.replace(knowledgeCtx.text.trim()) { m -> m.groupValues[1].uppercase() }
                .take(MAX_SKILL_CHARS)
            val recentSteps = input.steps.takeLast(5).joinToString("\n") { step ->
                val target = step.action.packageName.ifBlank { step.action.nodeId }.ifBlank { step.action.query }
                "#${step.number} ${step.action.type.name}${if (target.isNotBlank()) "($target)" else ""}: ${step.observation.take(120)}"
            }
            val screenText = distillScreen(input.screen)

            val userContent = buildString {
                // --- Static prefix (maximizes llama.cpp KV prefix cache hits across steps) ---
                appendLine("Goal: $goal")
                appendLine("AllowedApps: $appList")
                input.previousTurns.lastOrNull()?.let { prev ->
                    appendLine("PreviousAttempt: ${prev.goal} -> ${prev.status} (${prev.message.take(80)})")
                }
                // --- Dynamic per-step state ---
                if (skillGuide.isNotBlank()) {
                    appendLine("AppSkill:")
                    appendLine(skillGuide)
                }
                input.messageRequest?.let { req ->
                    appendLine("MessagePrepared: channel=${req.channel} packageName=${req.packageName} recipient=${req.recipient} body=${req.body} draftOnly=${req.draftOnly}")
                }
                if (input.followUps.isNotEmpty()) {
                    appendLine("UserFollowUp: ${input.followUps.last().text}")
                }
                if (recentSteps.isNotBlank()) {
                    appendLine("RecentSteps:")
                    appendLine(recentSteps)
                }
                if (input.feedback.isNotBlank()) {
                    appendLine("Feedback: ${input.feedback}")
                }
                if (includeImageMarker) appendLine(MEDIA_MARKER)
                appendLine("Screen:")
                appendLine(screenText)
                append("请只输出下一步唯一 JSON（含 \"action\" 字段，例如 {\"action\":\"TAP\",\"nodeId\":\"nX\",\"reason\":\"...\"}）：")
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

        /**
         * Generic schema normalization + policy validation.
         * Never hardcodes app flows; converts policy errors into [PhonePlanningException]
         * so the local model self-corrects on the next ReAct replan turn.
         */
        internal fun guardAction(action: PhoneAction, input: PlannerInput): PhoneAction {
            val goal = effectiveGoal(input)
            val normalized = when (action.type) {
                PhoneActionType.OPEN_APP -> {
                    val resolvedPkg = resolvePackageByAllowedApps(action.packageName, input.allowedApps)
                    val appLabel = input.allowedApps[resolvedPkg].orEmpty()
                    if ((resolvedPkg == "dev.ondevice.gemma.app" || isSelfApp(appLabel)) && !goal.contains("练习")) {
                        throw PhonePlanningException("不要打开 LifeBuddy 自身，请从 AllowedApps 选择完成目标所需的应用包名。")
                    }
                    if (input.messageRequest != null &&
                        input.messageRequest.packageName in input.allowedApps &&
                        resolvedPkg != input.messageRequest.packageName
                    ) {
                        throw PhonePlanningException(
                            "已准备的消息目标应用是 ${input.messageRequest.packageName}，请调用 OPEN_APP 打开 ${input.messageRequest.packageName}，不要打开 $resolvedPkg。",
                        )
                    }
                    action.copy(packageName = resolvedPkg)
                }
                PhoneActionType.PREPARE_MESSAGE -> {
                    val resolvedPkg = resolvePackageByAllowedApps(action.packageName, input.allowedApps)
                    val resolvedChannel = when {
                        action.channel in setOf("qq", "wechat", "sms", "app") -> action.channel
                        else -> "app"
                    }
                    action.copy(channel = resolvedChannel, packageName = resolvedPkg)
                }
                else -> action
            }

            if (input.allowedApps.isNotEmpty() && normalized.type != PhoneActionType.ASK_USER) {
                PhonePolicy.validate(normalized, input.screen, input.allowedApps.keys, input.messageRequest, input.steps)?.let { err ->
                    val hint = when {
                        normalized.type == PhoneActionType.PREPARE_MESSAGE && normalized.text.isBlank() ->
                            "若用户未指定发送正文，请直接输出 ASK_USER 询问具体内容；否则补全 packageName、recipient 与 body。"
                        normalized.type == PhoneActionType.PREPARE_MESSAGE ->
                            "请从 AllowedApps 中选择准确的 packageName，并填写 recipient 和 body。"
                        normalized.type == PhoneActionType.TAP && err.contains("phone_send_message") ->
                            "发送按钮不能用 TAP，请输出 SEND_MESSAGE 并填写 nodeId、recipientNodeId、inputNodeId。"
                        else -> "请严格依据当前 Screen 的真实 nodeId 与 AllowedApps 修正后重新输出单个 JSON 动作。"
                    }
                    throw PhonePlanningException("动作校验未通过（$err）。$hint")
                }
            }
            return normalized
        }

        private fun resolvePackageByAllowedApps(rawPkgOrLabel: String, allowedApps: Map<String, String>): String {
            val trimmed = rawPkgOrLabel.trim()
            if (trimmed.isBlank()) return ""
            if (trimmed in allowedApps) return trimmed
            // Match exact package (case-insensitive) or exact display name in allowedApps (works for all installed apps)
            allowedApps.entries.firstOrNull { (pkg, label) ->
                !isSelfApp(label) && (pkg.equals(trimmed, ignoreCase = true) || label.equals(trimmed, ignoreCase = true))
            }?.let { return it.key }
            // Substring match against display name when unambiguous (e.g. "微信" matching "微信" or "设置" matching "系统设置")
            val partial = allowedApps.entries.filter { (_, label) ->
                !isSelfApp(label) && label.contains(trimmed, ignoreCase = true)
            }
            if (partial.size == 1) return partial.single().key
            return trimmed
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
            val obj = unwrapActionObject(rootObj)
            val rawType = listOf("action", "type", "name", "tool", "function", "op", "command")
                .firstNotNullOfOrNull { k -> (obj[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } }
                .orEmpty()
                .uppercase()
                .removePrefix("PHONE_")
                .replace('-', '_')
                .replace(' ', '_')
            // Native OpenBMB MiniCPM-V / AgentCPM-GUI fallback: {"POINT": "x y"} / {"POINT": [x, y]} / {"PRESS": "BACK"}
            if (rawType.isEmpty() || rawType == "POINT") {
                val pointEl = obj["POINT"] ?: obj["point"]
                if (pointEl != null) {
                    val grounded = groundPointToClickableNode(pointEl, screen)
                        ?: throw PhonePlanningException("坐标未能映射到当前页面的可点击控件，请直接输出 {\"action\":\"TAP\",\"nodeId\":\"nX\",\"reason\":\"...\"} 并使用 Screen 中的真实 nodeId。")
                    return PhoneAction(
                        snapshotId = screen.id,
                        type = PhoneActionType.TAP,
                        reason = (obj["reason"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { "按模型定位点击 ${grounded.id}" },
                        nodeId = grounded.id,
                    )
                }
                val pressVal = ((obj["PRESS"] ?: obj["press"]) as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase()
                if (pressVal == "BACK") {
                    return PhoneAction(snapshotId = screen.id, type = PhoneActionType.BACK, reason = "返回上一页")
                }
            }
            val reason = (obj["reason"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                .ifBlank { "执行 $rawType" }

            fun str(vararg keys: String): String =
                keys.firstNotNullOfOrNull { k -> (obj[k] as? JsonPrimitive)?.contentOrNull?.trim() }.orEmpty()

            return when (rawType) {
                "OPEN_APP" -> PhoneAction(
                    snapshotId = screen.id,
                    type = PhoneActionType.OPEN_APP,
                    reason = reason,
                    packageName = str("packageName", "package", "pkg", "app", "appName"),
                )
                "TAP", "CLICK" -> {
                    val requestedId = str("nodeId", "node", "id", "target")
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
                    nodeId = str("nodeId", "node", "id", "inputNodeId"),
                    text = str("text", "value", "body", "content"),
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
                    query = str("query", "pattern", "keyword"),
                )
                "PREPARE_MESSAGE" -> {
                    val pkg = str("packageName", "package", "pkg", "app", "appName", "platform")
                    val rawChannel = str("channel").lowercase()
                    val channel = when {
                        rawChannel in setOf("qq", "wechat", "sms", "app") -> rawChannel
                        pkg.contains("mms", ignoreCase = true) || pkg.contains("sms", ignoreCase = true) -> "sms"
                        else -> "app"
                    }
                    val draftOnly = (obj["draftOnly"] as? JsonPrimitive)?.booleanOrNull ?: false
                    PhoneAction(
                        snapshotId = screen.id,
                        type = PhoneActionType.PREPARE_MESSAGE,
                        reason = reason,
                        channel = channel,
                        packageName = pkg,
                        recipient = str("recipient", "to", "contact", "receiver", "target", "user", "name", "person"),
                        text = str("body", "text", "message", "content", "msg"),
                        draftOnly = draftOnly,
                    )
                }
                "SEND_MESSAGE" -> {
                    val requestedSend = str("nodeId", "sendNodeId", "node", "id")
                    val sendId = resolveClickableNodeId(requestedSend, screen).ifBlank {
                        screen.nodes.firstOrNull { it.clickable && !it.editable && MessagePolicy.isSendControl(it, screen) }?.id.orEmpty()
                    }
                    val requestedRecipient = str("recipientNodeId", "headerNodeId")
                    val recipientId = requestedRecipient.takeIf { id ->
                        id.isNotBlank() && (messageRequest == null || screen.nodes.find { it.id == id }?.let { MessagePolicy.recipientMatches(it, messageRequest) } == true)
                    } ?: (messageRequest?.let { req -> screen.nodes.firstOrNull { MessagePolicy.recipientMatches(it, req) } }
                        ?: screen.nodes.firstOrNull { it.contextHeader && !it.editable })?.id.orEmpty()
                    val requestedInput = str("inputNodeId", "editNodeId")
                    val inputId = requestedInput.takeIf { id ->
                        id.isNotBlank() && screen.nodes.find { it.id == id }?.editable == true
                    } ?: (messageRequest?.let { req -> screen.nodes.firstOrNull { it.editable && it.text == req.body } }
                        ?: screen.nodes.firstOrNull { it.editable && it.text.isNotBlank() })?.id.orEmpty()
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
                    evidence = str("evidence", "proof", "result"),
                )
                "ASK_USER" -> PhoneAction(
                    snapshotId = screen.id,
                    type = PhoneActionType.ASK_USER,
                    reason = reason,
                )
                else -> throw PhonePlanningException(
                    "不支持的本地动作 \"$rawType\"（原始输出：${cleaned.take(120)}），请仅使用 OPEN_APP/TAP/TYPE/SCROLL/BACK/WAIT/READ_SCREEN/FIND_NODES/PREPARE_MESSAGE/SEND_MESSAGE/FINISH/ASK_USER",
                )
            }
        }

        private fun unwrapActionObject(rootObj: JsonObject): JsonObject {
            // Single-key wrapper like {"PREPARE_MESSAGE": {"packageName": ...}}
            if (rootObj.size == 1) {
                val (singleKey, singleVal) = rootObj.entries.single()
                if (singleVal is JsonObject) {
                    val normalizedKey = singleKey.trim().uppercase().removePrefix("PHONE_")
                    if (normalizedKey in COMPACT_ACTIONS) {
                        return buildJsonObject {
                            put("action", JsonPrimitive(normalizedKey))
                            singleVal.forEach { (k, v) -> if (k != "action") put(k, v) }
                        }
                    }
                    if (singleKey in setOf("action", "function", "tool_call", "call")) {
                        return unwrapActionObject(singleVal)
                    }
                }
            }
            val nestedKey = listOf("arguments", "parameters", "params", "args", "payload", "input")
                .firstOrNull { rootObj[it] is JsonObject }
            if (nestedKey != null) {
                val nested = rootObj[nestedKey] as JsonObject
                return buildJsonObject {
                    rootObj.forEach { (k, v) -> if (k != nestedKey) put(k, v) }
                    nested.forEach { (k, v) -> if (k !in rootObj) put(k, v) }
                }
            }
            return (rootObj["action"] as? JsonObject) ?: (rootObj["function"] as? JsonObject) ?: rootObj
        }

        private val boundsRegex = Regex("\\[\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*]")
        private val numberRegex = Regex("\\d+(?:\\.\\d+)?")

        private fun parseBounds(bounds: String): IntArray? {
            val m = boundsRegex.find(bounds) ?: return null
            val l = m.groupValues[1].toIntOrNull() ?: return null
            val t = m.groupValues[2].toIntOrNull() ?: return null
            val r = m.groupValues[3].toIntOrNull() ?: return null
            val b = m.groupValues[4].toIntOrNull() ?: return null
            return if (r > l && b > t) intArrayOf(l, t, r, b) else null
        }

        /** Grounds OpenBMB MiniCPM-V normalized [0..1000] POINT coordinates onto the smallest matching clickable node. */
        internal fun groundPointToClickableNode(pointEl: JsonElement, screen: ScreenSnapshot): ScreenNode? {
            val nums = when (pointEl) {
                is JsonArray -> pointEl.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() }
                is JsonPrimitive -> numberRegex.findAll(pointEl.contentOrNull.orEmpty()).mapNotNull { it.value.toDoubleOrNull() }.toList()
                else -> emptyList()
            }
            if (nums.size < 2) return null
            val parsedAll = screen.nodes.mapNotNull { n -> parseBounds(n.bounds)?.let { n to it } }
            if (parsedAll.isEmpty()) return null
            val screenW = parsedAll.maxOf { it.second[2] }.coerceAtLeast(1)
            val screenH = parsedAll.maxOf { it.second[3] }.coerceAtLeast(1)
            val rawX = nums[0]
            val rawY = nums[1]
            val px = if (rawX <= 1000.0 && rawY <= 1000.0) (rawX / 1000.0 * screenW).toInt() else rawX.toInt()
            val py = if (rawX <= 1000.0 && rawY <= 1000.0) (rawY / 1000.0 * screenH).toInt() else rawY.toInt()

            val clickableLabeled = parsedAll.filter { (n, _) -> n.clickable && MessagePolicy.hasVisibleLabel(n, screen) }
            val containing = clickableLabeled.filter { (_, b) -> px in b[0]..b[2] && py in b[1]..b[3] }
            if (containing.isNotEmpty()) {
                return containing.minByOrNull { (_, b) -> (b[2] - b[0]).toLong() * (b[3] - b[1]).toLong() }?.first
            }
            val maxDistSq = (maxOf(screenW, screenH) * 0.12).let { it * it }
            return clickableLabeled
                .map { (n, b) ->
                    val cx = (b[0] + b[2]) / 2.0
                    val cy = (b[1] + b[3]) / 2.0
                    val dx = px - cx
                    val dy = py - cy
                    n to (dx * dx + dy * dy)
                }
                .filter { it.second <= maxDistSq }
                .minByOrNull { it.second }
                ?.first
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
