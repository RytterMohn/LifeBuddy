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
        detectMissingMessageBody(input)?.let { ask ->
            lastMetrics = PhoneRequestMetrics(networkMs = 0, responseHeadersMs = 0, estimatedInputTokens = 0, toolCount = COMPACT_ACTIONS.size)
            return ask
        }
        if (input.messageRequest == null && !MessagePolicy.sendAttempted(input.steps)) {
            extractMessageFields(input)?.let { hint ->
                if (hint.packageName in input.allowedApps && hint.recipient.isNotBlank() && hint.body.isNotBlank()) {
                    val prep = PhoneAction(
                        snapshotId = input.screen.id,
                        type = PhoneActionType.PREPARE_MESSAGE,
                        reason = "整理收件人与消息原文",
                        channel = hint.channel,
                        packageName = hint.packageName,
                        recipient = hint.recipient,
                        text = hint.body,
                        draftOnly = hint.draftOnly,
                    )
                    if (PhonePolicy.validate(prep, input.screen, input.allowedApps.keys, null, input.steps) == null) {
                        lastMetrics = PhoneRequestMetrics(networkMs = 0, responseHeadersMs = 0, estimatedInputTokens = 0, toolCount = COMPACT_ACTIONS.size)
                        return prep
                    }
                }
            }
        }
        nextLiveStep(input)?.let { stepAction ->
            lastMetrics = PhoneRequestMetrics(networkMs = 0, responseHeadersMs = 0, estimatedInputTokens = 0, toolCount = COMPACT_ACTIONS.size)
            return stepAction
        }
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

        internal data class ExtractedMessageHint(
            val channel: String,
            val packageName: String,
            val recipient: String,
            val body: String,
            val draftOnly: Boolean,
        )

        private val messageIntentRegex = Regex(
            "(QQ|qq|微信|短信|消息|wechat|WeChat|sms|SMS).*(发|告诉|说|准备|send)|(发|告诉|准备|send).*(QQ|qq|微信|短信|消息|wechat|sms)|(?:给|向)\\s*[^\\s，,。：:]+\\s*(?:发|发送|说)",
        )
        private val missingBodyWithRecipientRegex = Regex(
            "^(?:请|帮我|帮忙)?(?:用|打开|在|通过)?\\s*(?:QQ|qq|微信|WeChat|wechat|短信|SMS|sms)?\\s*(?:给|向|对|找)\\s*([^\\s，,。：:“\"「『]+?)\\s*(?:用|在|通过)?\\s*(?:QQ|qq|微信|WeChat|wechat|短信|SMS|sms)?\\s*(?:发|发送)(?:一?[个条封段句])?(?:QQ|qq|微信|WeChat|wechat|短信|SMS|sms)?消息$",
        )
        private val missingRecipientAndBodyRegex = Regex(
            "^(?:请|帮我|帮忙)?(?:用|打开|在|通过)?\\s*(?:QQ|qq|微信|WeChat|wechat|短信|SMS|sms)\\s*(?:发|发送)(?:一?[个条封段句])?(?:QQ|qq|微信|WeChat|wechat|短信|SMS|sms)?消息$",
        )
        private val draftIntentRegex = Regex("草稿|不发送|不要发送|先别发|别发送|draft", RegexOption.IGNORE_CASE)
        private val quotedBodyRegex = Regex("[“\"「『]([^”\"」』]{1,400})[”\"」』]")
        private val recipientAndBodyRegex = Regex(
            "(?:给|向|对)\\s*([^\\s，,。：:“\"「『]+?)\\s*(?:用|在|通过)?\\s*(?:QQ|qq|微信|WeChat|wechat|短信|SMS|sms)?\\s*(?:(?:发(?:送)?)(?:一?[个条封句]\\s*(?=\\S))?(?:消息\\s*[：:]\\s*|消息\\s+说\\s*)?|说\\s*|留言\\s*[：:]?\\s*)(.+?)(?:[，,。；;]\\s*(?:先)?(?:不要|不|别)发送.*)?$",
        )
        private val tellRecipientBodyRegex = Regex(
            "(?:告诉|通知)\\s*([^\\s，,。：:“\"「『]+?)[\\s，,：:]+(.+?)(?:[，,。；;]\\s*(?:先)?(?:不要|不|别)发送.*)?$",
        )
        private val recipientOnlyRegex = Regex(
            "(?:给|向|对|找|告诉|通知)\\s*([^\\s，,。：:“\"「『]+?)\\s*(?:用|在|通过|发|发送|准备|说|留言)",
        )

        /** Short follow-ups like "再来一次" carry no intent; resolve them against previousTurns and followUps. */
        internal fun effectiveGoal(input: PlannerInput): String {
            val previous = input.previousTurns.lastOrNull()?.goal?.trim().orEmpty()
            val current = input.goal.trim()
            val base = if (previous.isNotBlank() && current.length <= 12 && previous != current) "$previous（用户补充：$current）" else current
            return if (input.followUps.isNotEmpty()) {
                "$base（用户回复：${input.followUps.joinToString("；") { it.text.trim() }}）"
            } else {
                base
            }
        }

        internal fun detectMissingMessageBody(input: PlannerInput): PhoneAction? {
            if (input.messageRequest != null || input.followUps.isNotEmpty()) return null
            val current = input.goal.trim()
            if (current.length <= 12 && input.previousTurns.any { it.messageRequest != null }) return null
            val cleaned = current.trimEnd('。', '！', '!', '？', '?', '~', '～', '.', '…', ' ')
            missingBodyWithRecipientRegex.matchEntire(cleaned)?.let { m ->
                val who = m.groupValues[1].trim()
                return PhoneAction(input.screen.id, PhoneActionType.ASK_USER, reason = "请告诉我要发送给 $who 的具体消息内容")
            }
            if (missingRecipientAndBodyRegex.matches(cleaned)) {
                return PhoneAction(input.screen.id, PhoneActionType.ASK_USER, reason = "请告诉我要发送给谁，以及具体的消息内容")
            }
            return null
        }

        internal fun resolveAppPackage(
            rawPkgOrName: String,
            rawChannel: String,
            goalText: String,
            allowedApps: Map<String, String>,
        ): String {
            val trimmed = rawPkgOrName.trim()
            if (trimmed.isNotBlank() && trimmed in allowedApps && !isSelfApp(allowedApps[trimmed].orEmpty())) {
                return trimmed
            }
            if (trimmed.isNotBlank()) {
                allowedApps.entries.firstOrNull { (pkg, label) ->
                    !isSelfApp(label) && (pkg.equals(trimmed, ignoreCase = true) || label.equals(trimmed, ignoreCase = true))
                }?.let { return it.key }
            }
            val combined = "$trimmed $rawChannel $goalText"
            val wantsQq = rawChannel.equals("qq", ignoreCase = true) ||
                trimmed.equals("qq", ignoreCase = true) ||
                Regex("(?i)(?:^|[^a-z0-9])qq(?:$|[^a-z0-9])").containsMatchIn(goalText)
            if (wantsQq) {
                if ("com.tencent.mobileqq" in allowedApps) return "com.tencent.mobileqq"
                allowedApps.entries.firstOrNull { (pkg, label) ->
                    !isSelfApp(label) && (pkg.contains("mobileqq", ignoreCase = true) || pkg.contains("tencent.tim", ignoreCase = true) || label.equals("QQ", ignoreCase = true))
                }?.let { return it.key }
                if (allowedApps.isEmpty()) return "com.tencent.mobileqq"
            }
            val wantsWeChat = rawChannel.equals("wechat", ignoreCase = true) ||
                combined.contains("微信") ||
                combined.contains("wechat", ignoreCase = true)
            if (wantsWeChat) {
                if ("com.tencent.mm" in allowedApps) return "com.tencent.mm"
                allowedApps.entries.firstOrNull { (pkg, label) ->
                    !isSelfApp(label) && (pkg.contains("tencent.mm", ignoreCase = true) || label.contains("微信") || label.equals("WeChat", ignoreCase = true))
                }?.let { return it.key }
                if (allowedApps.isEmpty()) return "com.tencent.mm"
            }
            val wantsSms = rawChannel.equals("sms", ignoreCase = true) ||
                combined.contains("短信") ||
                Regex("(?i)(?:^|[^a-z0-9])sms(?:$|[^a-z0-9])").containsMatchIn(combined)
            if (wantsSms) {
                allowedApps.entries.firstOrNull { (pkg, label) ->
                    !isSelfApp(label) && (pkg.contains("mms", ignoreCase = true) || pkg.contains("messaging", ignoreCase = true) || label.contains("短信") || label.equals("信息"))
                }?.let { return it.key }
            }
            return trimmed
        }

        internal fun extractMessageFields(input: PlannerInput): ExtractedMessageHint? {
            val current = input.goal.trim()
            if (current.length <= 12) {
                input.previousTurns.lastOrNull { it.messageRequest != null }?.messageRequest?.let { prev ->
                    return ExtractedMessageHint(prev.channel, prev.packageName, prev.recipient, prev.body, prev.draftOnly)
                }
            }
            val fullText = effectiveGoal(input)
            if (!messageIntentRegex.containsMatchIn(fullText)) return null
            val pkg = resolveAppPackage("", "", fullText, input.allowedApps)
            val channel = when {
                pkg == "com.tencent.mobileqq" -> "qq"
                pkg == "com.tencent.mm" -> "wechat"
                pkg.contains("mms", ignoreCase = true) || pkg.contains("messaging", ignoreCase = true) -> "sms"
                else -> "app"
            }
            val draftOnly = draftIntentRegex.containsMatchIn(fullText)
            val cleanedGoal = current.trimEnd('。', '！', '!', '？', '?', '~', '～', '.', '…', ' ')

            // Case 1: Original goal omitted body (e.g. "用qq给rytter发送消息") and user replied via followUps
            missingBodyWithRecipientRegex.matchEntire(cleanedGoal)?.let { m ->
                val who = m.groupValues[1].trim()
                val replyBody = input.followUps.lastOrNull()?.text?.trim().orEmpty()
                    .removePrefix("内容是").removePrefix("内容：").removePrefix("发送：").removePrefix("发：").trim()
                return ExtractedMessageHint(channel, pkg, who, replyBody, draftOnly)
            }

            // Case 2: Recipient + body present in goal
            var recipient = ""
            var body = ""
            recipientAndBodyRegex.find(cleanedGoal)?.let { m ->
                recipient = m.groupValues[1].trim()
                body = m.groupValues[2].trim()
            } ?: tellRecipientBodyRegex.find(cleanedGoal)?.let { m ->
                recipient = m.groupValues[1].trim()
                body = m.groupValues[2].trim()
            }
            if (recipient.isBlank()) {
                recipient = recipientOnlyRegex.find(cleanedGoal)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            }
            // Prefer explicit quoted text when goal says e.g. 准备一条“我会晚到十分钟”的消息
            quotedBodyRegex.find(current)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }?.let { quoted ->
                if (body.isBlank() || body.contains("的消息") || body.startsWith("一条") || body.startsWith("一个")) {
                    body = quoted
                }
            }
            body = body.trim().removeSurrounding("“", "”").removeSurrounding("\"", "\"").removeSurrounding("「", "」")
            if (body in setOf("消息", "个消息", "条消息", "一条消息", "QQ消息", "qq消息", "微信消息", "短信")) {
                body = input.followUps.lastOrNull()?.text?.trim().orEmpty()
            }
            return ExtractedMessageHint(channel, pkg, recipient, body, draftOnly)
        }

        private fun isSelfApp(name: String) = name.contains(SELF_APP_LABEL, ignoreCase = true)

        private fun isSearchField(node: ScreenNode): Boolean =
            Regex("search|搜索|查找", RegexOption.IGNORE_CASE).containsMatchIn("${node.hint} ${node.description} ${node.resourceId}")

        private fun findChatMessageInput(screen: ScreenSnapshot): ScreenNode? =
            screen.nodes.firstOrNull {
                it.editable && (it.resourceId.endsWith(":id/input") || (it.region != "top" && !isSearchField(it)))
            }

        private fun isOwnQqHeaderNode(node: ScreenNode): Boolean {
            val rid = node.resourceId
            return rid.endsWith(":id/w_i") || rid.endsWith(":id/3cr") || rid.endsWith(":id/ba1") || rid.endsWith(":id/wfk")
        }

        private fun wasDispatchedOnCurrentScreen(
            steps: List<PhoneStep>,
            screen: ScreenSnapshot,
            type: PhoneActionType,
            nodeId: String = "",
        ): Boolean = steps.any {
            it.dispatched &&
                it.action.type == type &&
                (nodeId.isBlank() || it.action.nodeId == nodeId) &&
                it.action.snapshotId == screen.id
        }

        /**
         * Reactive step-by-step check on the LIVE screen snapshot (`input.screen`).
         * Handles empty loading/app-locked screens safely and executes unambiguous single steps
         * for prepared messaging tasks without letting a small model open the wrong app or type into a group chat.
         * Falls back to `null` (delegating to MiniCPM-V) whenever search, scrolling, or disambiguation is needed.
         */
        internal fun nextLiveStep(input: PlannerInput): PhoneAction? {
            val screen = input.screen
            val allowedKeys = input.allowedApps.keys
            fun valid(action: PhoneAction): PhoneAction? =
                if (allowedKeys.isEmpty() || PhonePolicy.validate(action, screen, allowedKeys, input.messageRequest, input.steps) == null) action else null

            // Guard against external apps on splash screen or app-lock (nodes == 0)
            if (screen.nodes.isEmpty() &&
                screen.packageName.isNotBlank() &&
                screen.packageName != "dev.ondevice.gemma.app" &&
                !screen.notice.contains("Agent 控制页") &&
                !screen.notice.contains("未获授权")
            ) {
                val recentWaits = input.steps.takeLast(2).count { it.action.type == PhoneActionType.WAIT }
                return if (recentWaits < 2) {
                    PhoneAction(screen.id, PhoneActionType.WAIT, reason = "等待当前应用页面加载")
                } else {
                    PhoneAction(screen.id, PhoneActionType.ASK_USER, reason = "当前应用界面无法读取（可能处于应用锁、登录页或加载缓慢），请先手动解锁并进入应用界面后继续")
                }
            }

            val req = input.messageRequest ?: return null
            if (MessagePolicy.sendAttempted(input.steps)) {
                if (MessagePolicy.completed(screen, req, input.steps)) {
                    return valid(PhoneAction(screen.id, PhoneActionType.FINISH, reason = "已在聊天页核对新增消息", evidence = req.body))
                }
                return null
            }

            // Step 1: Not yet in the target messaging app -> open it directly
            if (req.packageName in input.allowedApps && screen.packageName != req.packageName) {
                val openAttempts = input.steps.count { it.dispatched && it.action.type == PhoneActionType.OPEN_APP && it.action.packageName == req.packageName }
                if (openAttempts < 2) {
                    return valid(PhoneAction(screen.id, PhoneActionType.OPEN_APP, reason = "打开目标消息应用", packageName = req.packageName))
                }
                return null
            }

            if (screen.packageName != req.packageName) return null

            val headerNode = screen.nodes.firstOrNull { MessagePolicy.recipientMatches(it, req) }
            val chatInput = findChatMessageInput(screen)

            // Step 2: Inside the target recipient's chat -> type body -> send / finish draft
            if (headerNode != null && chatInput != null) {
                if (chatInput.text != req.body) {
                    if (!wasDispatchedOnCurrentScreen(input.steps, screen, PhoneActionType.TYPE, chatInput.id)) {
                        return valid(
                            PhoneAction(
                                snapshotId = screen.id,
                                type = PhoneActionType.TYPE,
                                reason = "在聊天输入框填写消息正文",
                                nodeId = chatInput.id,
                                text = req.body,
                            ),
                        )
                    }
                    return null
                }
                if (req.draftOnly) {
                    return valid(PhoneAction(screen.id, PhoneActionType.FINISH, reason = "已在聊天框准备好消息草稿", evidence = req.body))
                }
                val sendBtn = screen.nodes.firstOrNull { it.clickable && !it.editable && MessagePolicy.isSendControl(it, screen) }
                if (sendBtn != null) {
                    return valid(
                        PhoneAction(
                            snapshotId = screen.id,
                            type = PhoneActionType.SEND_MESSAGE,
                            reason = "核对收件人与正文后发送消息",
                            nodeId = sendBtn.id,
                            recipientNodeId = headerNode.id,
                            inputNodeId = chatInput.id,
                        ),
                    )
                }
                return null
            }

            // Step 3: Inside a DIFFERENT chat room (e.g. QQ resumed into last group chat) -> back out to conversation list
            if (chatInput != null && headerNode == null) {
                val backBtn = screen.nodes.firstOrNull {
                    it.clickable && it.contextHeader && (it.description.contains("返回") || it.text.contains("返回") || it.resourceId.endsWith("ivTitleBtnLeft"))
                }
                if (backBtn != null) {
                    valid(PhoneAction(screen.id, PhoneActionType.TAP, reason = "当前不在目标联系人会话，返回消息列表", nodeId = backBtn.id))?.let { return it }
                }
                return valid(PhoneAction(screen.id, PhoneActionType.BACK, reason = "当前不在目标联系人会话，返回消息列表"))
            }

            // Step 4: On conversation list / search results -> tap contact row ONLY when unambiguously unique
            val navTabs = setOf("消息", "联系人", "动态", "通讯录", "发现", "我")
            val matchingRowIds = screen.nodes.filter { n ->
                !isOwnQqHeaderNode(n) &&
                    !n.editable &&
                    n.text.trim() !in navTabs &&
                    (n.clickable || n.clickTargetId.isNotBlank()) &&
                    (
                        (n.resourceId.endsWith(":id/aua") && (
                            n.description.startsWith("${req.recipient},", ignoreCase = true) ||
                                n.description.startsWith("${req.recipient}，", ignoreCase = true)
                            )) ||
                            (!n.contextHeader && n.text.trim().equals(req.recipient.trim(), ignoreCase = true))
                        )
            }.map { resolveClickableNodeId(it.id, screen) }
                .filter { id -> id.isNotBlank() && valid(PhoneAction(screen.id, PhoneActionType.TAP, reason = "进入会话", nodeId = id)) != null }
                .distinct()

            if (matchingRowIds.size == 1) {
                val rowId = matchingRowIds.single()
                val alreadyTappedSameRow = input.steps.lastOrNull()?.let {
                    it.dispatched && it.action.type == PhoneActionType.TAP && it.action.nodeId == rowId
                } == true
                if (!alreadyTappedSameRow) {
                    return valid(PhoneAction(screen.id, PhoneActionType.TAP, reason = "点击进入 ${req.recipient} 的聊天会话", nodeId = rowId))
                }
            }
            return null
        }

        /** Repairs common small-model omissions and converts policy errors into recoverable PhonePlanningExceptions. */
        internal fun guardAction(action: PhoneAction, input: PlannerInput): PhoneAction {
            val goal = effectiveGoal(input)
            var repaired = when (action.type) {
                PhoneActionType.OPEN_APP -> {
                    val resolvedPkg = if (input.messageRequest != null && input.messageRequest.packageName in input.allowedApps) {
                        input.messageRequest.packageName
                    } else if (action.packageName in input.allowedApps) {
                        action.packageName
                    } else {
                        resolveAppPackage(action.packageName, "", goal, input.allowedApps)
                    }
                    val name = input.allowedApps[resolvedPkg].orEmpty()
                    if ((resolvedPkg == "dev.ondevice.gemma.app" || isSelfApp(name)) && !goal.contains("练习")) {
                        throw PhonePlanningException("不要打开 LifeBuddy 自身，请从 AllowedApps 选择完成目标所需的应用（例如 QQ=com.tencent.mobileqq）")
                    }
                    action.copy(packageName = resolvedPkg)
                }
                PhoneActionType.PREPARE_MESSAGE -> {
                    val hint = extractMessageFields(input)
                    val resolvedPkg = resolveAppPackage(action.packageName, action.channel, goal, input.allowedApps)
                        .ifBlank { hint?.packageName.orEmpty() }
                    val resolvedChannel = when {
                        resolvedPkg == "com.tencent.mobileqq" -> "qq"
                        resolvedPkg == "com.tencent.mm" -> "wechat"
                        action.channel in setOf("qq", "wechat", "sms", "app") && action.channel != "app" -> action.channel
                        hint != null && hint.channel != "app" -> hint.channel
                        action.channel in setOf("qq", "wechat", "sms", "app") -> action.channel
                        else -> "app"
                    }
                    val resolvedRecipient = action.recipient.ifBlank { hint?.recipient.orEmpty() }
                    val resolvedBody = action.text.ifBlank { hint?.body.orEmpty() }
                    val resolvedDraft = action.draftOnly || (hint?.draftOnly == true)
                    action.copy(
                        channel = resolvedChannel,
                        packageName = resolvedPkg,
                        recipient = resolvedRecipient,
                        text = resolvedBody,
                        draftOnly = resolvedDraft,
                    )
                }
                PhoneActionType.TAP -> {
                    val targetNode = input.screen.nodes.find { it.id == action.nodeId }
                    if (input.messageRequest != null && input.screen.packageName == "com.tencent.mobileqq" && targetNode != null) {
                        val rid = targetNode.resourceId
                        if (rid.endsWith(":id/w_i") || rid.endsWith(":id/ba1") || rid.endsWith(":id/wfk") || rid.endsWith(":id/3cr")) {
                            throw PhonePlanningException(
                                "节点 ${action.nodeId} 是 QQ 左上角个人头像/在线状态栏（不是联系人聊天），请点击下方会话列表中的联系人行（rid 含 id/aua）或点击“搜索”（desc=\"搜索\"）查找 ${input.messageRequest.recipient}。",
                            )
                        }
                    }
                    if (input.messageRequest != null && !input.messageRequest.draftOnly &&
                        targetNode != null && MessagePolicy.isSendControl(targetNode, input.screen)
                    ) {
                        val req = input.messageRequest
                        val recipientId = input.screen.nodes.firstOrNull { MessagePolicy.recipientMatches(it, req) }?.id.orEmpty()
                        val inputId = input.screen.nodes.firstOrNull { it.editable && it.text == req.body }?.id.orEmpty()
                        action.copy(
                            type = PhoneActionType.SEND_MESSAGE,
                            recipientNodeId = recipientId,
                            inputNodeId = inputId,
                        )
                    } else {
                        action
                    }
                }
                else -> action
            }
            if (input.allowedApps.isNotEmpty() && repaired.type != PhoneActionType.ASK_USER) {
                PhonePolicy.validate(repaired, input.screen, input.allowedApps.keys, input.messageRequest, input.steps)?.let { err ->
                    throw PhonePlanningException("动作校验未通过（$err）。请根据当前 Screen 节点修正并重新输出单个 JSON 动作。")
                }
            }
            return repaired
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
                inlineMaxLines = 110,
                previewTopLines = 70,
                previewBottomLines = 20,
                includeSystemTargets = false,
            )
            val stepHint = computeStepHint(input, goal)
            val userContent = buildString {
                if (includeImageMarker) appendLine(MEDIA_MARKER)
                appendLine("Goal: $goal")
                input.previousTurns.lastOrNull()?.let { prev ->
                    appendLine("PreviousAttempt: ${prev.goal} -> ${prev.status} (${prev.message.take(80)})")
                }
                input.messageRequest?.let { req ->
                    appendLine("MessagePrepared: channel=${req.channel} app=${req.packageName} recipient=${req.recipient} body=${req.body} draftOnly=${req.draftOnly}")
                }
                if (stepHint.isNotBlank()) {
                    appendLine("Hint: $stepHint")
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

        private fun computeStepHint(input: PlannerInput, goal: String): String {
            val req = input.messageRequest
            if (req == null) {
                if (!messageIntentRegex.containsMatchIn(goal)) return ""
                val extracted = extractMessageFields(input)
                if (extracted != null && extracted.recipient.isNotBlank() && extracted.body.isBlank()) {
                    return "The user did not specify what message content to send. Output {\"action\":\"ASK_USER\",\"reason\":\"请告诉我要发送的具体消息内容\"}."
                }
                val pkg = extracted?.packageName?.ifBlank { "<pkg>" } ?: "<pkg>"
                val ch = extracted?.channel ?: "app"
                val who = extracted?.recipient?.ifBlank { "<recipient>" } ?: "<recipient>"
                val body = extracted?.body?.ifBlank { "<body text>" } ?: "<body text>"
                return "This goal sends a message. Your FIRST action must be PREPARE_MESSAGE: " +
                    "{\"action\":\"PREPARE_MESSAGE\",\"channel\":\"$ch\",\"packageName\":\"$pkg\",\"recipient\":${JsonPrimitive(who)},\"body\":${JsonPrimitive(body)},\"draftOnly\":${extracted?.draftOnly == true},\"reason\":\"准备消息\"}"
            }

            val screen = input.screen
            if (screen.packageName != req.packageName) {
                return "Target app is not in foreground yet. Output {\"action\":\"OPEN_APP\",\"packageName\":\"${req.packageName}\",\"reason\":\"打开目标应用\"}."
            }

            val headerNode = screen.nodes.firstOrNull { MessagePolicy.recipientMatches(it, req) }
            val chatInput = screen.nodes.firstOrNull {
                it.editable && (it.region == "bottom" || it.resourceId.endsWith(":id/input") || !Regex("search|搜索|查找", RegexOption.IGNORE_CASE).containsMatchIn("${it.hint} ${it.description} ${it.resourceId}"))
            }
            val inRecipientChat = headerNode != null && chatInput != null

            if (!inRecipientChat) {
                if (chatInput != null && headerNode == null) {
                    val backBtn = screen.nodes.firstOrNull {
                        it.clickable && it.contextHeader && (it.description.contains("返回") || it.text.contains("返回") || it.resourceId.endsWith("ivTitleBtnLeft"))
                    }
                    return if (backBtn != null) {
                        "Currently inside a different chat room (not \"${req.recipient}\"). TAP [${backBtn.id}] or output {\"action\":\"BACK\",\"reason\":\"返回消息列表\"} first."
                    } else {
                        "Currently inside a different chat room (not \"${req.recipient}\"). Output {\"action\":\"BACK\",\"reason\":\"返回消息列表\"} first."
                    }
                }
                val conversationRow = screen.nodes.firstOrNull { n ->
                    val isOwnQqHeader = n.resourceId.endsWith(":id/w_i") || n.resourceId.endsWith(":id/3cr") || n.resourceId.endsWith(":id/ba1") || n.resourceId.endsWith(":id/wfk")
                    !isOwnQqHeader && !n.editable &&
                        (n.clickable || n.clickTargetId.isNotBlank()) &&
                        (n.resourceId.endsWith(":id/aua") || n.region != "top" || !n.contextHeader) &&
                        (n.text.equals(req.recipient, ignoreCase = true) ||
                            n.description.startsWith("${req.recipient},", ignoreCase = true) ||
                            n.description.startsWith("${req.recipient} ", ignoreCase = true) ||
                            (n.resourceId.endsWith(":id/aua") && n.description.contains(req.recipient, ignoreCase = true)))
                }
                if (conversationRow != null) {
                    val clickId = resolveClickableNodeId(conversationRow.id, screen)
                    return "Conversation row for \"${req.recipient}\" is visible at [$clickId]. Output {\"action\":\"TAP\",\"nodeId\":\"$clickId\",\"reason\":\"进入联系人聊天\"} (never tap top-left own status bar)."
                }
                val searchInput = screen.nodes.firstOrNull { it.editable }
                if (searchInput != null && searchInput.text != req.recipient) {
                    return "Search input [${searchInput.id}] is open. Output {\"action\":\"TYPE\",\"nodeId\":\"${searchInput.id}\",\"text\":${JsonPrimitive(req.recipient)},\"reason\":\"搜索联系人\"}."
                }
                val searchEntry = screen.nodes.firstOrNull {
                    (it.clickable || it.clickTargetId.isNotBlank()) && (it.description == "搜索" || it.text == "搜索")
                }
                if (searchEntry != null) {
                    val clickId = resolveClickableNodeId(searchEntry.id, screen)
                    return "\"${req.recipient}\" is not yet open. Tap search [${clickId}] {\"action\":\"TAP\",\"nodeId\":\"$clickId\",\"reason\":\"点击搜索\"} or scroll the conversation list."
                }
                return "Navigate into the 1-on-1 chat with \"${req.recipient}\" (do NOT tap your own top-left profile header)."
            }

            if (MessagePolicy.completed(screen, req, input.steps)) {
                return "Message is sent and verified on screen. Output {\"action\":\"FINISH\",\"evidence\":${JsonPrimitive(req.body)},\"reason\":\"已核对新增消息\"}."
            }
            val inputNode = requireNotNull(chatInput)
            if (inputNode.text != req.body) {
                return "Inside \"${req.recipient}\" chat. Output {\"action\":\"TYPE\",\"nodeId\":\"${inputNode.id}\",\"text\":${JsonPrimitive(req.body)},\"reason\":\"输入消息正文\"}."
            }
            if (req.draftOnly) {
                return "Draft matches body in [${inputNode.id}]. Output {\"action\":\"FINISH\",\"evidence\":${JsonPrimitive(req.body)},\"reason\":\"草稿已准备\"}."
            }
            val sendBtn = screen.nodes.firstOrNull { it.clickable && !it.editable && MessagePolicy.isSendControl(it, screen) }
            return if (sendBtn != null) {
                "Draft is ready. Output {\"action\":\"SEND_MESSAGE\",\"nodeId\":\"${sendBtn.id}\",\"recipientNodeId\":\"${headerNode!!.id}\",\"inputNodeId\":\"${inputNode.id}\",\"reason\":\"发送消息\"}."
            } else {
                "Draft is entered in [${inputNode.id}]; locate the Send button and call SEND_MESSAGE."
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
                        pkg.contains("qq", ignoreCase = true) -> "qq"
                        pkg.contains("tencent.mm", ignoreCase = true) || pkg.contains("wechat", ignoreCase = true) -> "wechat"
                        pkg.contains("mms", ignoreCase = true) || pkg.contains("sms", ignoreCase = true) -> "sms"
                        else -> "app"
                    }
                    val draftOnly = (obj["draftOnly"] as? JsonPrimitive)?.booleanOrNull ?: false
                    val resolvedPkg = when {
                        pkg.equals("qq", ignoreCase = true) -> "com.tencent.mobileqq"
                        pkg.equals("微信", ignoreCase = true) || pkg.equals("wechat", ignoreCase = true) -> "com.tencent.mm"
                        pkg.isNotBlank() -> pkg
                        channel == "qq" -> "com.tencent.mobileqq"
                        channel == "wechat" -> "com.tencent.mm"
                        else -> ""
                    }
                    PhoneAction(
                        snapshotId = screen.id,
                        type = PhoneActionType.PREPARE_MESSAGE,
                        reason = reason,
                        channel = channel,
                        packageName = resolvedPkg,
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
                    evidence = str("evidence", "proof", "result"),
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
